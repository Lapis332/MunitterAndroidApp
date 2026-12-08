package com.munitter.android.notification

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import androidx.work.ExistingWorkPolicy

class NotificationStateCoordinatorTest {
    private class Fixture(initial: NotificationState = NotificationState()) {
        var state = initial
        val nativeIds = initial.sourcesById.keys.toMutableSet()
        var badge = 0
        var alerts = 0
        var avatarUpdates = 0
        val coordinator = NotificationStateCoordinator({ state }, { state = it })
        fun publish(mutation: NotificationMutation) {
            if (mutation.clearAll) nativeIds.clear()
            nativeIds.removeAll(mutation.canceledIds)
            nativeIds.addAll(mutation.shown.map { it.id })
            badge = mutation.unreadCount
            alerts += mutation.alertIds.size
        }
        fun push(id: String, count: Int? = 1) = coordinator.applyPush(row(id), count, ::publish)
        fun pushPreview(id: String, count: Int = 1) =
            coordinator.applyPush(row(id).copy(dmTextPreview = true), count, ::publish)
        fun refresh(vararg items: MunitterNotification, count: Int? = 1) =
            coordinator.applyRefresh(coordinator.beginSync(), items.toList(), count, ::publish)
    }

    @Test
    fun `exact dm read proof removes only opened message keeping other account and newer dm unread`() {
        val fixture = Fixture()
        fixture.push("dm:19:7", 3)
        fixture.push("dm:20:7", 3)
        fixture.push("user:42", 3)
        val ack = NotificationReadResponseParser.parse(
            """{"success":true,"acknowledgedNotificationIds":["dm:19:7"],"deviceTotalUnreadCount":2}""", "dm:19:7")!!
        assertNotNull(fixture.coordinator.applyReadAcknowledgment(fixture.coordinator.beginSync(),
            ack.acknowledgedIds, ack.unreadCount, fixture::publish))
        assertEquals(setOf("dm:20:7", "user-42"), fixture.nativeIds)
        assertEquals(2, fixture.badge)
        assertTrue("dm:19:7" in fixture.state.readSources)
    }

    @Test
    fun `reconciliation removes only the exact retracted dm and suppresses delayed delivery`() {
        val fixture = Fixture()
        fixture.push("dm:19:7", 4)
        fixture.push("dm:19:8", 4)
        fixture.push("dm:20:7", 4)
        fixture.push("user:42", 4)

        assertNotNull(fixture.coordinator.applyRefresh(fixture.coordinator.beginSync(), emptyList(), 3,
            fixture::publish, retractions = NotificationDmRetractions(deletedIds = setOf("dm:19:7", "user-42"))))
        assertEquals(setOf("dm:19:8", "dm:20:7", "user-42"), fixture.nativeIds)
        assertEquals(3, fixture.badge)
        assertNull(fixture.push("dm:19:7", 3))
    }

    @Test
    fun `refresh removes only still delivered acknowledged dm and fences replay`() {
        val fixture = Fixture()
        val read = "dm:19:7"
        val replaced = "dm:20:7"
        val missing = "dm:21:7"
        val otherAccount = "dm:19:8"
        for (id in listOf(read, replaced, missing, otherAccount, "user:42")) fixture.push(id, 5)
        val original = DeliveredDmNotification("native-key", 10, false)
        val observed = mapOf(read to original, replaced to original, missing to original)
        val current = mapOf(read to original, replaced to original.copy(postedAt = 11), otherAccount to original)
        val acknowledged = stillDeliveredDmAcknowledgments(observed.keys + otherAccount, observed, current)

        val result = fixture.coordinator.applyRefresh(
            fixture.coordinator.beginSync(), emptyList(), 4, fixture::publish,
            NotificationDmRetractions(acknowledgedIds = acknowledged),
        )!!

        assertEquals(setOf(read), result.canceledIds)
        assertEquals(setOf(replaced, missing, otherAccount, "user-42"), fixture.nativeIds)
        assertEquals(4, fixture.badge)
        assertEquals(setOf(read), fixture.state.readSources)
        assertNull(fixture.push(read))
    }

    @Test
    fun `a later replacement of the same dm invalidates the retraction response`() {
        val fixture = Fixture()
        val dmId = "dm:19:7"
        fixture.pushPreview(dmId, 2)
        fixture.push("user:42", 2)
        val ticket = fixture.coordinator.beginSync()
        assertEquals(setOf(dmId), fixture.coordinator.activeDmIds(ticket))

        fixture.push(dmId, 2)

        assertNull(fixture.coordinator.activeDmIds(ticket))
        assertNull(fixture.coordinator.applyRefresh(ticket, emptyList(), 2,
            fixture::publish, retractions = NotificationDmRetractions(previewIds = setOf(dmId))))
        assertEquals(setOf(dmId, "user-42"), fixture.nativeIds)
        assertEquals(2, fixture.badge)
    }

    @Test
    fun `preview retraction keeps a current generic card and allows a later generic for the same dm`() {
        val fixture = Fixture()
        val previewId = "dm:19:7"
        val genericId = "dm:20:7"
        val deletedId = "dm:21:7"
        fixture.pushPreview(previewId, 4)
        fixture.push(genericId, 4)
        fixture.push(deletedId, 4)
        fixture.pushPreview("dm:19:8", 4)

        val result = fixture.coordinator.applyRefresh(fixture.coordinator.beginSync(), emptyList(), 3,
            fixture::publish, NotificationDmRetractions(setOf(deletedId), setOf(previewId, genericId)),
            deliveredPreviewIds = setOf(previewId, "dm:19:8"))!!

        assertEquals(setOf(previewId, deletedId), result.canceledIds)
        assertEquals(setOf(genericId, "dm:19:8"), fixture.nativeIds)
        assertEquals(setOf(deletedId), fixture.state.readSources)
        assertEquals(3, fixture.badge)
        assertNull(fixture.pushPreview(previewId, 3))
        assertNotNull(fixture.push(previewId, 3))
        assertNull(fixture.pushPreview(previewId, 3))
        assertNull(fixture.push(deletedId, 3))
    }

    @Test
    fun `a visible marked preview can be canceled even after losing its persisted active record`() {
        val fixture = Fixture()
        val id = "dm:19:7"
        fixture.nativeIds += id
        val result = fixture.coordinator.applyRefresh(fixture.coordinator.beginSync(), emptyList(), 1,
            fixture::publish, NotificationDmRetractions(previewIds = setOf(id)), deliveredPreviewIds = setOf(id))!!
        assertEquals(setOf(id), result.canceledIds)
        assertTrue(fixture.nativeIds.isEmpty())
        assertNull(fixture.pushPreview(id))
        assertNotNull(fixture.push(id))
    }

    @Test
    fun `confirmed deletion removes a delivered dm after losing its persisted active record`() {
        val fixture = Fixture()
        val deletedId = "dm:19:7"
        val remainingIds = setOf("dm:20:7", "dm:19:8", "user-42")
        fixture.nativeIds += remainingIds + deletedId

        val result = fixture.coordinator.applyRefresh(
            fixture.coordinator.beginSync(), emptyList(), 3, fixture::publish,
            NotificationDmRetractions(deletedIds = setOf(deletedId, "user-42")),
        )!!

        assertEquals(setOf(deletedId), result.canceledIds)
        assertEquals(remainingIds, fixture.nativeIds)
        assertEquals(setOf(deletedId), fixture.state.readSources)
        assertEquals(3, fixture.badge)
        assertNull(fixture.pushPreview(deletedId, 3))
        assertNull(fixture.push(deletedId, 3))
    }

    @Test
    fun `confirmed dm read suppresses delayed same push and avatar but allows next message`() {
        val fixture = Fixture()
        val prior = fixture.push("dm:19:7", 2)!!
        fixture.push("user:42", 2)
        fixture.coordinator.applyReadAcknowledgment(fixture.coordinator.beginSync(), setOf("dm:19:7"), 1, fixture::publish)
        assertNull(fixture.push("dm:19:7", 2))
        assertFalse(fixture.coordinator.updateAvatar(prior, "dm:19:7") { fixture.avatarUpdates += 1 })
        assertNotNull(fixture.push("dm:20:7", 2))
        assertEquals(setOf("user-42", "dm:20:7"), fixture.nativeIds)
    }

    @Test
    fun `new dm push prevents an older read response zero from clearing newer cards`() {
        val fixture = Fixture()
        fixture.push("dm:19:7", 1)
        val old = fixture.coordinator.beginSync()
        fixture.push("dm:20:7", 2)
        assertNull(fixture.coordinator.applyReadAcknowledgment(old, setOf("dm:19:7"), 0, fixture::publish))
        assertEquals(setOf("dm:19:7", "dm:20:7"), fixture.nativeIds)
        assertEquals(2, fixture.badge)
    }

    @Test
    fun `unacknowledged dm with other unread is retained despite successful refresh`() {
        val fixture = Fixture()
        fixture.push("dm:19:7", 2)
        fixture.push("group:9", 2)
        fixture.coordinator.applyReadAcknowledgment(fixture.coordinator.beginSync(), emptySet(), 2, fixture::publish)
        fixture.refresh(count = 1)
        assertEquals(setOf("dm:19:7", "group-9"), fixture.nativeIds)
        assertEquals(1, fixture.badge)
    }

    @Test
    fun `empty owner ack cannot clear dm cards using its response zero`() {
        val fixture = Fixture()
        fixture.push("dm:19:7", 2)
        fixture.push("user:42", 2)
        assertNull(fixture.coordinator.applyReadAcknowledgment(fixture.coordinator.beginSync(), emptySet(), 0, fixture::publish))
        assertEquals(setOf("dm:19:7", "user-42"), fixture.nativeIds)
        assertEquals(2, fixture.badge)
        fixture.refresh(count = 0)
        assertTrue(fixture.nativeIds.isEmpty())
        assertEquals(0, fixture.badge)
    }

    @Test
    fun `badge hint invalidates old http before replacement starts and latest fresh count wins`() {
        val fixture = Fixture()
        fixture.push("user:42", 1)
        val old = fixture.coordinator.beginSync()
        fixture.coordinator.invalidateForRefreshHint()
        assertEquals(ExistingWorkPolicy.REPLACE, NotificationSyncScheduler.badgeHintWorkPolicy)
        assertNull(fixture.coordinator.applyRefresh(old, listOf(row("user-42")), 1, fixture::publish))
        assertNull(fixture.coordinator.applyReadAcknowledgment(old, setOf("user-42"), 0, fixture::publish))
        fixture.refresh(count = 0)
        assertTrue(fixture.nativeIds.isEmpty())
        assertEquals(0, fixture.badge)
    }

    @Test
    fun `coalesced hints and simultaneous foreground worker cannot restore an older count`() {
        val fixture = Fixture()
        fixture.push("user:42", 1)
        val oldWorker = fixture.coordinator.beginSync()
        fixture.coordinator.invalidateForRefreshHint()
        val foreground = fixture.coordinator.beginSync()
        fixture.coordinator.invalidateForRefreshHint()
        val replacement = fixture.coordinator.beginSync()
        assertNull(fixture.coordinator.applyRefresh(oldWorker, emptyList(), 1, fixture::publish))
        assertNull(fixture.coordinator.applyRefresh(foreground, emptyList(), 1, fixture::publish))
        assertNotNull(fixture.coordinator.applyRefresh(replacement, emptyList(), 0, fixture::publish))
        assertEquals(0, fixture.badge)
    }

    @Test
    fun `owned read proof immediately removes matching aliases and keeps unrelated unread`() {
        val fixture = Fixture()
        val received = FcmPayloadParser.parse(mapOf("notification_id" to "user:42", "unread_count" to "2"))!!
        fixture.push(received.notificationId, 2)
        fixture.push("group:9", 2)
        val acknowledged = NotificationReadResponseParser.parse(
            """{"success":true,"markedCount":0,"acknowledgedNotificationIds":["user:42"],"deviceTotalUnreadCount":1}""", "user-42")!!
        val mutation = fixture.coordinator.applyReadAcknowledgment(fixture.coordinator.beginSync(),
            acknowledged.acknowledgedIds, acknowledged.unreadCount, fixture::publish)
        assertNotNull(mutation)
        assertEquals(setOf("group-9"), fixture.nativeIds)
        assertEquals(1, fixture.badge)
        assertTrue("user-42" in fixture.state.readSources)
    }

    @Test
    fun `empty owner acknowledgment cannot remove a card based on marked count`() {
        val fixture = Fixture()
        fixture.push("user:42", 2)
        fixture.coordinator.applyReadAcknowledgment(fixture.coordinator.beginSync(), emptySet(), 2, fixture::publish)
        assertEquals(setOf("user-42"), fixture.nativeIds)
        assertEquals(2, fixture.badge)
    }

    @Test
    fun `partial grouped proof retains unread sources and global device count`() {
        val fixture = Fixture(NotificationState(mapOf("aggregate" to setOf("user-1", "user-2")), 3))
        fixture.coordinator.applyReadAcknowledgment(fixture.coordinator.beginSync(), setOf("user:1"), 2, fixture::publish)
        assertEquals(setOf("aggregate"), fixture.nativeIds)
        assertEquals(setOf("user-2"), fixture.state.sourcesById["aggregate"])
        assertEquals(2, fixture.badge)
    }

    @Test
    fun `newer push invalidates old read response and zero cannot erase the new event`() {
        val fixture = Fixture()
        fixture.push("user:1")
        val old = fixture.coordinator.beginSync()
        fixture.push("user:2", 2)
        assertNull(fixture.coordinator.applyReadAcknowledgment(old, setOf("user:1"), 0, fixture::publish))
        assertEquals(setOf("user-1", "user-2"), fixture.nativeIds)
        assertEquals(2, fixture.badge)
    }

    @Test
    fun `confirmed device zero cancels every card and rejects a late avatar`() {
        val fixture = Fixture()
        val pushed = fixture.push("user:1")!!
        fixture.coordinator.applyReadAcknowledgment(fixture.coordinator.beginSync(), setOf("user:1"), 0, fixture::publish)
        assertTrue(fixture.nativeIds.isEmpty())
        assertEquals(0, fixture.badge)
        assertFalse(fixture.coordinator.updateAvatar(pushed, "user-1") { fixture.avatarUpdates += 1 })
    }

    @Test
    fun `FCM then HTTP for the same event renders one native child and one unread`() {
        val fixture = Fixture()
        fixture.push("user:42")
        fixture.refresh(row("user-42"))

        assertEquals(setOf("user-42"), fixture.nativeIds)
        assertEquals(1, fixture.badge)
        assertEquals(1, fixture.alerts)
    }

    @Test
    fun `HTTP then delayed FCM uses the same identity without a second alert`() {
        val fixture = Fixture()
        fixture.refresh(row("group-17"))
        fixture.push("group:17")

        assertEquals(setOf("group-17"), fixture.nativeIds)
        assertEquals(1, fixture.alerts)
    }

    @Test
    fun `upgrade removes legacy zero and colon aliases when the canonical row is observed`() {
        val fixture = Fixture(NotificationState(mapOf(
            "user:0" to setOf("user-0"),
            "user:1" to setOf("user-1"),
            "user-1" to setOf("user-1"),
        )))
        val update = fixture.refresh(row("user-1"))!!

        assertEquals(setOf("user:0", "user:1"), update.canceledIds)
        assertEquals(setOf("user-1"), fixture.nativeIds)
        assertEquals(1, fixture.badge)
    }

    @Test
    fun `valid push immediately removes impossible legacy zero cards before polling`() {
        val fixture = Fixture(NotificationState(mapOf("user:0" to setOf("user-0"))))
        fixture.push("user:1", 1)

        assertEquals(setOf("user-1"), fixture.nativeIds)
        assertEquals(1, fixture.badge)
    }

    @Test
    fun `synthetic concrete-source aggregate coalesces cards and retains delayed push mapping`() {
        val fixture = Fixture()
        fixture.push("user:1", 2)
        fixture.push("user:2", 2)
        fixture.refresh(row("muni-article-day", sources = setOf("user-1", "user-2")), count = 2)
        fixture.push("user:1", 2)

        assertEquals(setOf("muni-article-day"), fixture.nativeIds)
        assertEquals(setOf("user-1", "user-2"), fixture.state.sourcesById["muni-article-day"])
        assertEquals(2, fixture.badge)
        assertEquals(2, fixture.alerts)
    }

    @Test
    fun `read row cancels both source aliases while unrelated DM keeps server count`() {
        val fixture = Fixture()
        fixture.push("user:1", 2)
        fixture.push("dm:19:7", 2)
        fixture.refresh(row("user-1", read = true), count = 1)

        assertEquals(setOf("dm:19:7"), fixture.nativeIds)
        assertEquals(1, fixture.badge)
    }

    @Test
    fun `synthetic concrete-source read aggregate removes its card by source identity`() {
        val fixture = Fixture()
        fixture.push("user:1")
        fixture.refresh(row("muni-old", sources = setOf("user-1")))
        fixture.refresh(row("muni-new", read = true, sources = setOf("user-1")), count = 1)

        assertTrue(fixture.nativeIds.isEmpty())
        assertEquals(1, fixture.badge)
    }

    @Test
    fun `current server snapshot-only group updates summary without adding an uncorrelated child`() {
        val fixture = Fixture()
        fixture.push("user:12", 4)
        fixture.push("dm:19:7", 4)
        val page = NotificationPageParser.parse(
            javaClass.getResourceAsStream("/native-modern-grouped-notification.json")!!
                .bufferedReader().use { it.readText() },
        )
        fixture.coordinator.applyRefresh(fixture.coordinator.beginSync(), page.items, page.unreadCount, fixture::publish)

        assertEquals(setOf("user-12", "dm:19:7"), fixture.nativeIds)
        assertEquals(4, fixture.badge)
        assertEquals(2, fixture.alerts)
    }

    @Test
    fun `snapshot-only read with unrelated unread cannot infer source or DM read state`() {
        val fixture = Fixture()
        fixture.push("user:12", 3)
        fixture.push("dm:19:7", 3)
        val snapshot = "grouped-muni-17-20261122-12-639046000000000000"
        fixture.refresh(row(snapshot, read = true), count = 1)

        assertEquals(setOf("user-12", "dm:19:7"), fixture.nativeIds)
        assertEquals(1, fixture.badge)
        fixture.refresh(count = 0)
        assertTrue(fixture.nativeIds.isEmpty())
    }

    @Test
    fun `legacy unmapped snapshot cards are retired while summary and DM remain`() {
        val snapshot = "grouped-muni-17-20261122-12-639046000000000000"
        val fixture = Fixture(NotificationState(mapOf(
            snapshot to setOf(snapshot),
            "dm:19:7" to setOf("dm:19:7"),
        )))
        fixture.refresh(row(snapshot), count = 3)

        assertEquals(setOf("dm:19:7"), fixture.nativeIds)
        assertEquals(3, fixture.badge)
    }

    @Test
    fun `valid push retires obsolete snapshot-only presentation before its first render`() {
        val snapshot = "grouped-muni-17-20261122-12-639046000000000000"
        val fixture = Fixture(NotificationState(mapOf(snapshot to setOf(snapshot))))
        fixture.push("user:12", 1)

        assertEquals(setOf("user-12"), fixture.nativeIds)
        assertEquals(1, fixture.badge)
    }

    @Test
    fun `filtered empty page never treats missing DM or ordinary IDs as read`() {
        val fixture = Fixture()
        fixture.push("user:1", 4)
        fixture.push("dm:19:7", 4)
        fixture.refresh(count = 1)

        assertEquals(setOf("user-1", "dm:19:7"), fixture.nativeIds)
        assertEquals(1, fixture.badge)
    }

    @Test
    fun `authoritative HTTP zero clears every local card even omitted DMs`() {
        val fixture = Fixture()
        fixture.push("dm:19:7")
        fixture.refresh(count = 0)

        assertTrue(fixture.nativeIds.isEmpty())
        assertTrue(fixture.state.sourcesById.isEmpty())
        assertEquals(0, fixture.badge)
    }

    @Test
    fun `missing legacy count does not replace the last server total with local cardinality`() {
        val fixture = Fixture()
        fixture.refresh(count = 5)
        fixture.push("user:1", null)
        fixture.refresh(row("user-1"), count = null)

        assertEquals(5, fixture.badge)
    }

    @Test
    fun `zero or unpersisted push only requests refresh and cannot mutate current state`() {
        val fixture = Fixture()
        fixture.push("dm:newer", 1)
        assertNull(fixture.push("dm:older", 0))
        assertNull(fixture.push("user:0", 1))

        assertEquals(setOf("dm:newer"), fixture.nativeIds)
        assertEquals(1, fixture.badge)
    }

    @Test
    fun `older HTTP response cannot resurrect rows after a newer read reconciliation`() {
        val fixture = Fixture()
        fixture.push("user:1")
        val oldRequest = fixture.coordinator.beginSync()
        fixture.refresh(count = 0)
        val oldResponse = fixture.coordinator.applyRefresh(oldRequest, listOf(row("user-1")), 1, fixture::publish)

        assertNull(oldResponse)
        assertTrue(fixture.nativeIds.isEmpty())
        assertEquals(0, fixture.badge)
    }

    @Test
    fun `FCM arriving while HTTP is in flight invalidates its stale clear and unauthorized response`() {
        val fixture = Fixture()
        val oldRequest = fixture.coordinator.beginSync()
        fixture.push("user:2")

        assertNull(fixture.coordinator.applyRefresh(oldRequest, emptyList(), 0, fixture::publish))
        assertFalse(fixture.coordinator.clear(oldRequest, fixture::publish))
        assertEquals(setOf("user-2"), fixture.nativeIds)
    }

    @Test
    fun `late avatar cannot recreate notification or summary after it was read`() {
        val fixture = Fixture()
        val push = fixture.push("user:1")!!
        fixture.refresh(count = 0)
        val updated = fixture.coordinator.updateAvatar(push, "user-1") { fixture.avatarUpdates++ }

        assertFalse(updated)
        assertEquals(0, fixture.avatarUpdates)
        assertTrue(fixture.nativeIds.isEmpty())
    }

    @Test
    fun `late nonzero push for a source already read by HTTP cannot resurrect it`() {
        val fixture = Fixture()
        fixture.push("user:1")
        fixture.refresh(count = 0)

        assertNull(fixture.push("user:1", 1))
        assertTrue(fixture.nativeIds.isEmpty())
        assertEquals(0, fixture.badge)
        fixture.refresh(row("user-1"), count = 1)
        assertEquals(setOf("user-1"), fixture.nativeIds)
    }

    @Test
    fun `late avatar cannot restore old badge after another push changes the total`() {
        val fixture = Fixture()
        val first = fixture.push("user:1")!!
        fixture.push("user:2", 2)

        assertFalse(fixture.coordinator.updateAvatar(first, "user-1") { fixture.badge = it })
        assertEquals(2, fixture.badge)
    }

    @Test
    fun `simultaneous FCM transitions never lose an ID or render outside the transaction`() {
        val fixture = Fixture()
        val executor = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        try {
            val jobs = listOf("user:1", "user:2").map { id ->
                executor.submit { start.await(); fixture.push(id, 2) }
            }
            start.countDown()
            jobs.forEach { it.get(5, TimeUnit.SECONDS) }
            assertEquals(setOf("user-1", "user-2"), fixture.nativeIds)
            assertEquals(fixture.state.sourcesById.keys, fixture.nativeIds)
            assertEquals(2, fixture.badge)
        } finally {
            executor.shutdownNow()
        }
    }

    private companion object {
        fun row(id: String, read: Boolean = false, sources: Set<String> = setOf(NotificationIdentity.canonical(id))) =
            MunitterNotification(id, "title", "body", "/notifications", read, sourceNotificationIds = sources)
    }
}
