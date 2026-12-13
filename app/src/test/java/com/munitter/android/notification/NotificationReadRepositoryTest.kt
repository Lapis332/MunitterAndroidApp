package com.munitter.android.notification

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import org.junit.Assert.*
import org.junit.Test

/** Synthetic URLConnection only: these tests never contact a provider/server. */
class NotificationReadRepositoryTest {
    private class Stub(url: URL, private val status: Int, body: String,
        private val cookies: List<String> = emptyList(), private val onResponse: () -> Unit = {}) : HttpURLConnection(url) {
        val written = ByteArrayOutputStream()
        private val response = body.toByteArray(Charsets.UTF_8)
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getResponseCode(): Int { onResponse(); return status }
        override fun getInputStream() = ByteArrayInputStream(response)
        override fun getOutputStream() = written
        override fun getHeaderFields(): Map<String, List<String>> = mapOf("Set-Cookie" to cookies)

        fun formFields(): Map<String, List<String>> = written.toString(Charsets.UTF_8.name())
            .split('&').filter(String::isNotEmpty)
            .groupBy({ it.substringBefore('=') }, { it.substringAfter('=') })
    }

    @Test
    fun `dm retraction posts active current-account IDs and only their displayed previews with csrf`() {
        val cookie = "Session=fixture-account-a"
        val opened = mutableListOf<Stub>()
        val repository = MunitterNotificationRepository({ cookie }) { url ->
            val stub = if (opened.isEmpty()) Stub(url, 200, """{"requestToken":"fixture-csrf"}""",
                listOf("__Host-Munitter.Antiforgery=fixture-cookie; Secure", "Session=wrong-account; Secure"))
            else Stub(url, 200, """{"accountUserId":"7","retractedNotificationIds":["dm:19:7","dm:19:8"],"retractedPreviewNotificationIds":[]}""")
            opened += stub
            stub
        }
        val active = setOf("dm:19:7", "dm:20:7", "dm:19:8", "dm:23:8", "dm:0:7", "user-42")
        val previews = setOf("dm:19:7", "dm:20:8", "dm:23:8", "dm:24:7")

        val retracted = repository.fetchDmRetractions(active, previews, 7L, repository.captureSession())

        assertEquals(NotificationDmRetractions(deletedIds = setOf("dm:19:7")), retracted)
        assertEquals(2, opened.size)
        assertEquals("/api/security/antiforgery", opened.first().url.path)
        val post = opened[1]
        assertEquals("/Notifications", post.url.path)
        assertEquals("handler=NativeDmRetractions", post.url.query)
        assertEquals("POST", post.requestMethod)
        assertEquals("application/x-www-form-urlencoded", post.getRequestProperty("Content-Type"))
        assertEquals("fixture-csrf", post.getRequestProperty("X-CSRF-TOKEN"))
        assertEquals("Session=fixture-account-a; __Host-Munitter.Antiforgery=fixture-cookie", post.getRequestProperty("Cookie"))
        val fields = post.formFields()
        assertEquals(setOf("messageIds", "previewMessageIds"), fields.keys)
        assertEquals(setOf("19", "20"), fields.getValue("messageIds").toSet())
        assertEquals(listOf("19"), fields.getValue("previewMessageIds"))
        assertFalse(post.instanceFollowRedirects)
        assertEquals(cookie, repository.captureSession().cookie)
    }

    @Test
    fun `unknown account retains legacy retractions without preview fields or read acknowledgments`() {
        val opened = mutableListOf<Stub>()
        val repository = MunitterNotificationRepository({ "Session=fixture-account" }) { url ->
            val stub = if (opened.isEmpty()) Stub(url, 200, """{"requestToken":"fixture-csrf"}""")
            else Stub(url, 200, """{"accountUserId":"8","retractedNotificationIds":["dm:19:7","dm:42:8"],
                "acknowledgedNotificationIds":["dm:19:8"]}""")
            opened += stub
            stub
        }
        val active = setOf("dm:19:7", "dm:19:8", "dm:42:8")

        val retracted = repository.fetchDmRetractions(active, setOf("dm:19:7"), null, repository.captureSession())

        assertEquals(NotificationDmRetractions(deletedIds = setOf("dm:42:8")), retracted)
        assertEquals(2, opened.size)
        val fields = opened[1].formFields()
        assertEquals(setOf("messageIds"), fields.keys)
        assertEquals(2, fields.getValue("messageIds").size)
        assertEquals(setOf("19", "42"), fields.getValue("messageIds").toSet())
    }

    @Test
    fun `dm retraction batches requests within the bounds and ignores results from another batch`() {
        val opened = mutableListOf<Stub>()
        val repository = MunitterNotificationRepository({ "Session=fixture-account" }) { url ->
            val body = when (opened.size) {
                0 -> """{"requestToken":"fixture-csrf"}"""
                1 -> """{"accountUserId":"7","retractedNotificationIds":["dm:64:7","dm:65:7"],
                    "retractedPreviewNotificationIds":["dm:1:7","dm:65:7"]}"""
                else -> """{"accountUserId":"7","retractedNotificationIds":["dm:66:7"],
                    "retractedPreviewNotificationIds":["dm:65:7","dm:2:7"]}"""
            }
            Stub(url, 200, body).also { opened += it }
        }
        val active = (1..66).map { "dm:$it:7" }.toSet()
        val previews = setOf("dm:1:7", "dm:2:7", "dm:64:7", "dm:65:7", "dm:999:7")

        val retracted = repository.fetchDmRetractions(active, previews, 7L, repository.captureSession())

        assertEquals(
            NotificationDmRetractions(
                deletedIds = setOf("dm:64:7", "dm:66:7"),
                previewIds = setOf("dm:1:7", "dm:65:7"),
            ),
            retracted,
        )
        assertEquals(3, opened.size)
        val first = opened[1].formFields()
        val second = opened[2].formFields()
        assertEquals(64, first.getValue("messageIds").size)
        assertEquals((1..64).map { it.toString() }.toSet(), first.getValue("messageIds").toSet())
        assertEquals(setOf("1", "2", "64"), first.getValue("previewMessageIds").toSet())
        assertEquals(setOf("65", "66"), second.getValue("messageIds").toSet())
        assertEquals(listOf("65"), second.getValue("previewMessageIds"))
    }

    @Test
    fun `read acknowledgments retain only requested canonical IDs for the same account`() {
        val repository = MunitterNotificationRepository({ "Session=fixture-account" }) { url ->
            val body = if (url.path == "/api/security/antiforgery") """{"requestToken":"fixture-csrf"}""" else """
                {"accountUserId":"7","retractedNotificationIds":["dm:21:7"],
                 "retractedPreviewNotificationIds":["dm:22:7"],
                 "acknowledgedNotificationIds":["dm:19:7","dm:019:7","dm:19:8","dm:111:7","dm:21:7"]}
            """.trimIndent()
            Stub(url, 200, body)
        }
        val active = (19..24).map { "dm:$it:7" }.toSet() + "dm:19:8"

        val retractions = repository.fetchDmRetractions(active, setOf("dm:22:7"), 7L, repository.captureSession())

        assertEquals(NotificationDmRetractions(
            deletedIds = setOf("dm:21:7"),
            previewIds = setOf("dm:22:7"),
            acknowledgedIds = setOf("dm:19:7"),
        ), retractions)
    }

    @Test
    fun `optional acknowledgment field that is absent malformed or oversized preserves other reasons`() {
        for (field in listOf("", ""","acknowledgedNotificationIds":"dm:19:7"""",
            ""","acknowledgedNotificationIds":["dm:19:7","dm:20:7","dm:21:7"]""")) {
            val repository = MunitterNotificationRepository({ "Session=fixture-account" }) { url ->
                val body = if (url.path == "/api/security/antiforgery") """{"requestToken":"fixture-csrf"}"""
                    else """{"accountUserId":"7","retractedNotificationIds":["dm:20:7"],"retractedPreviewNotificationIds":[]$field}"""
                Stub(url, 200, body)
            }

            val retractions = repository.fetchDmRetractions(
                setOf("dm:19:7", "dm:20:7"), emptySet(), 7L, repository.captureSession(),
            )

            assertEquals(NotificationDmRetractions(deletedIds = setOf("dm:20:7")), retractions)
        }
    }

    @Test
    fun `dm retraction requires a canonical declaration of the selected response account`() {
        for (body in listOf(
            """{"accountUserId":"8","retractedNotificationIds":["dm:19:7"]}""",
            """{"accountUserId":7,"retractedNotificationIds":["dm:19:7"]}""",
            """{"accountUserId":"07","retractedNotificationIds":["dm:19:7"]}""",
            """{"retractedNotificationIds":["dm:19:7"]}""",
        )) {
            var opened = 0
            val repository = MunitterNotificationRepository({ "Session=fixture-account" }) { url ->
                opened += 1
                Stub(url, 200, if (opened == 1) """{"requestToken":"fixture-csrf"}""" else body)
            }

            val retracted = repository.fetchDmRetractions(setOf("dm:19:7"), emptySet(), 7L, repository.captureSession())

            assertEquals(NotificationDmRetractions(), retracted)
            assertEquals(2, opened)
        }
    }

    @Test
    fun `dm retraction discards earlier batch results when the session switches during a later response`() {
        var cookie = "Session=fixture-account-a"
        var opened = 0
        val repository = MunitterNotificationRepository({ cookie }) { url ->
            opened += 1
            when (opened) {
                1 -> Stub(url, 200, """{"requestToken":"fixture-csrf"}""")
                2 -> Stub(url, 200, """{"accountUserId":"7","retractedNotificationIds":["dm:2:7"],
                    "retractedPreviewNotificationIds":["dm:1:7"],"acknowledgedNotificationIds":["dm:3:7"]}""")
                else -> Stub(url, 200, """{"accountUserId":"7","retractedNotificationIds":["dm:65:7"],
                    "retractedPreviewNotificationIds":[]}""",
                    onResponse = { cookie = "Session=fixture-account-b" })
            }
        }
        val active = (1..65).map { "dm:$it:7" }.toSet()

        val retracted = repository.fetchDmRetractions(active, setOf("dm:1:7"), 7L, repository.captureSession())

        assertEquals(NotificationDmRetractions(), retracted)
        assertEquals(3, opened)
    }

    @Test
    fun `preview reasons require exact displayed current-account IDs and terminal reasons win`() {
        var opened = 0
        val repository = MunitterNotificationRepository({ "Session=fixture-account" }) { url ->
            opened += 1
            val body = if (opened == 1) """{"requestToken":"fixture-csrf"}""" else """
                {"accountUserId":"7","retractedNotificationIds":["dm:21:7","dm:111:7","dm:19:8"],
                 "retractedPreviewNotificationIds":["dm:19:7","dm:20:7","dm:21:7","dm:19:8","dm:019:7","dm:111:7",null]}
            """.trimIndent()
            Stub(url, 200, body)
        }
        val active = (19..30).map { "dm:$it:7" }.toSet() + "dm:19:8"
        val previews = setOf("dm:19:7", "dm:21:7", "dm:19:8", "dm:111:7")

        val retracted = repository.fetchDmRetractions(active, previews, 7L, repository.captureSession())

        assertEquals(
            NotificationDmRetractions(deletedIds = setOf("dm:21:7"), previewIds = setOf("dm:19:7")),
            retracted,
        )
        assertEquals(2, opened)
    }

    @Test
    fun `malformed preview reason field cannot remove a delivered preview`() {
        var opened = 0
        val repository = MunitterNotificationRepository({ "Session=fixture-account" }) { url ->
            opened += 1
            val body = if (opened == 1) """{"requestToken":"fixture-csrf"}""" else
                """{"accountUserId":"7","retractedNotificationIds":[],"retractedPreviewNotificationIds":"dm:19:7"}"""
            Stub(url, 200, body)
        }
        val id = setOf("dm:19:7")

        val retracted = repository.fetchDmRetractions(id, id, 7L, repository.captureSession())

        assertEquals(NotificationDmRetractions(), retracted)
    }

    @Test
    fun `old combined response rechecks marked hits for definitive removal without preview fields`() {
        val opened = mutableListOf<Stub>()
        val repository = MunitterNotificationRepository({ "Session=fixture-account" }) { url ->
            val body = when (opened.size) {
                0 -> """{"requestToken":"fixture-csrf"}"""
                1 -> """{"accountUserId":"7","retractedNotificationIds":["dm:19:7","dm:20:7","dm:21:7"]}"""
                else -> """{"accountUserId":"7","retractedNotificationIds":["dm:19:7","dm:22:7"]}"""
            }
            Stub(url, 200, body).also { opened += it }
        }
        val active = setOf("dm:19:7", "dm:20:7", "dm:21:7", "dm:22:7")
        val previews = setOf("dm:19:7", "dm:20:7", "dm:22:7")

        val retracted = repository.fetchDmRetractions(active, previews, 7L, repository.captureSession())

        assertEquals(NotificationDmRetractions(deletedIds = setOf("dm:19:7", "dm:21:7")), retracted)
        assertEquals(3, opened.size)
        val original = opened[1]
        val recheck = opened[2]
        assertEquals(setOf("19", "20", "22"), original.formFields().getValue("previewMessageIds").toSet())
        assertEquals(setOf("messageIds"), recheck.formFields().keys)
        assertEquals(setOf("19", "20"), recheck.formFields().getValue("messageIds").toSet())
        assertEquals(original.getRequestProperty("Cookie"), recheck.getRequestProperty("Cookie"))
        assertEquals(original.getRequestProperty("X-CSRF-TOKEN"), recheck.getRequestProperty("X-CSRF-TOKEN"))
    }

    @Test
    fun `old combined response recheck discards all results if the account session switches`() {
        var cookie = "Session=fixture-account-a"
        var opened = 0
        val repository = MunitterNotificationRepository({ cookie }) { url ->
            opened += 1
            when (opened) {
                1 -> Stub(url, 200, """{"requestToken":"fixture-csrf"}""")
                2 -> Stub(url, 200, """{"accountUserId":"7","retractedNotificationIds":["dm:19:7","dm:20:7"]}""")
                else -> Stub(url, 200, """{"accountUserId":"7","retractedNotificationIds":["dm:19:7"]}""",
                    onResponse = { cookie = "Session=fixture-account-b" })
            }
        }
        val active = setOf("dm:19:7", "dm:20:7")

        val retracted = repository.fetchDmRetractions(active, setOf("dm:19:7"), 7L, repository.captureSession())

        assertEquals(NotificationDmRetractions(), retracted)
        assertEquals(3, opened)
    }

    @Test
    fun `dm ack uses existing form handler with bound message recipient peer and csrf`() {
        val cookie = "Session=fixture-account-a"
        val opened = mutableListOf<Stub>()
        val repository = MunitterNotificationRepository({ cookie }) { url ->
            val stub = if (opened.isEmpty()) Stub(url, 200, """{"requestToken":"fixture-csrf"}""",
                listOf("__Host-Munitter.Antiforgery=fixture-cookie; Secure"))
            else Stub(url, 200, """{"success":true,"acknowledgedNotificationIds":["dm:19:7"],"deviceTotalUnreadCount":2}""")
            opened += stub
            stub
        }
        val result = repository.acknowledgeRead(NotificationTapRequest("dm:19:7", 9), repository.captureSession())
            as NotificationReadResult.Acknowledged
        assertEquals(setOf("dm:19:7"), result.value.acknowledgedIds)
        assertEquals(2, result.value.unreadCount)
        assertEquals(2, opened.size)
        val post = opened[1]
        assertEquals("/dm/9", post.url.path)
        assertEquals("handler=MarkRead", post.url.query)
        assertEquals("POST", post.requestMethod)
        assertEquals("application/x-www-form-urlencoded", post.getRequestProperty("Content-Type"))
        assertEquals("fixture-csrf", post.getRequestProperty("X-CSRF-TOKEN"))
        assertEquals("Session=fixture-account-a; __Host-Munitter.Antiforgery=fixture-cookie", post.getRequestProperty("Cookie"))
        assertEquals("latestMessageId=19&notificationId=dm%3A19%3A7", post.written.toString(Charsets.UTF_8.name()))
        assertFalse(post.instanceFollowRedirects)
        assertEquals(cookie, repository.captureSession().cookie)
    }

    @Test
    fun `dm switched recipient response cannot cancel or apply its count`() {
        var opened = 0
        val repository = MunitterNotificationRepository({ "Session=fixture-account" }) { url ->
            opened += 1
            if (opened == 1) Stub(url, 200, """{"requestToken":"fixture-csrf"}""")
            else Stub(url, 200, """{"success":true,"acknowledgedNotificationIds":["dm:19:8"],"deviceTotalUnreadCount":0}""")
        }
        assertEquals(NotificationReadResult.RetryableFailure,
            repository.acknowledgeRead(NotificationTapRequest("dm:19:7", 9), repository.captureSession()))
    }

    @Test
    fun `dm session switch during request rejects old success and count`() {
        var cookie = "Session=fixture-account-a"
        var opened = 0
        val repository = MunitterNotificationRepository({ cookie }) { url ->
            opened += 1
            if (opened == 1) Stub(url, 200, """{"requestToken":"fixture-csrf"}""")
            else Stub(url, 200, """{"success":true,"acknowledgedNotificationIds":["dm:19:7"],"deviceTotalUnreadCount":0}""",
                onResponse = { cookie = "Session=fixture-account-b" })
        }
        assertEquals(NotificationReadResult.RetryableFailure,
            repository.acknowledgeRead(NotificationTapRequest("dm:19:7", 9), repository.captureSession()))
    }

    @Test
    fun `dm identity without verified peer context never opens a connection`() {
        var opened = 0
        val repository = MunitterNotificationRepository({ "Session=fixture-account" }) { url ->
            opened += 1
            Stub(url, 200, "{}")
        }
        for (tap in listOf(NotificationTapRequest("dm:19:7"), NotificationTapRequest("dm:19:7", -1),
            NotificationTapRequest("dm:0:7", 9), NotificationTapRequest("user:19", 9))) {
            assertEquals(NotificationReadResult.RetryableFailure, repository.acknowledgeRead(tap, repository.captureSession()))
        }
        assertEquals(NotificationReadResult.RetryableFailure, repository.acknowledgeRead("dm:19:7", repository.captureSession()))
        assertEquals(0, opened)
    }

    @Test
    fun `legacy dm boundary-only success is not an owned notification acknowledgment`() {
        var opened = 0
        val repository = MunitterNotificationRepository({ "Session=fixture-account" }) { url ->
            opened += 1
            if (opened == 1) Stub(url, 200, """{"requestToken":"fixture-csrf"}""")
            else Stub(url, 200, """{"success":true,"currentUserLastReadMessageId":19,"deviceTotalUnreadCount":0}""")
        }
        assertEquals(NotificationReadResult.RetryableFailure,
            repository.acknowledgeRead(NotificationTapRequest("dm:19:7", 9), repository.captureSession()))
    }

    @Test
    fun `wrong-owner or invisible dm denial unblocks next tap without canceling denied card`() {
        for (denial in listOf(400, 404)) {
            val queue = NotificationTapQueue()
            queue.offer(NotificationTapRequest("dm:19:7", 9))
            queue.offer("user:42")
            var state = NotificationState(mapOf("dm:19:7" to setOf("dm:19:7"), "user-42" to setOf("user-42")), 2)
            val coordinator = NotificationStateCoordinator({ state }, { state = it })
            val canceled = mutableSetOf<String>()
            var opened = 0
            val repository = MunitterNotificationRepository({ "Session=fixture-current-account" }) { url ->
                opened += 1
                when (opened) {
                    1, 3 -> Stub(url, 200, """{"requestToken":"fixture-csrf"}""")
                    2 -> Stub(url, denial, """{"success":true,"acknowledgedNotificationIds":["dm:19:7"],"deviceTotalUnreadCount":0}""")
                    else -> Stub(url, 200, """{"success":true,"acknowledgedNotificationIds":["user:42"],"deviceTotalUnreadCount":1}""")
                }
            }
            val denied = queue.firstRequest()!!
            assertEquals(NotificationReadResult.NotAcknowledged,
                repository.acknowledgeRead(denied, repository.captureSession()))
            assertEquals(setOf("dm:19:7", "user-42"), state.sourcesById.keys)
            assertEquals(2, state.unreadCount)
            assertTrue(canceled.isEmpty())
            // The Activity discards this attempt, not the notification/proof.
            queue.discard(denied.id)
            val next = queue.firstRequest()!!
            assertEquals("user-42", next.id)
            val accepted = repository.acknowledgeRead(next, repository.captureSession()) as NotificationReadResult.Acknowledged
            assertNotNull(coordinator.applyReadAcknowledgment(coordinator.beginSync(), accepted.value.acknowledgedIds,
                accepted.value.unreadCount, { canceled += it.canceledIds }))
            queue.complete(next.id)
            assertEquals(setOf("dm:19:7"), state.sourcesById.keys)
            assertEquals(setOf("user-42"), canceled)
            assertEquals(1, state.unreadCount)
            assertEquals(4, opened)
            queue.offer(denied)
            assertEquals(denied, queue.firstRequest())
        }
    }

    @Test
    fun `rate limiting and server failures keep dm request retryable`() {
        for (status in listOf(429, 500, 503)) {
            var opened = 0
            val repository = MunitterNotificationRepository({ "Session=fixture-account" }) { url ->
                opened += 1
                if (opened == 1) Stub(url, 200, """{"requestToken":"fixture-csrf"}""")
                else Stub(url, status, "")
            }
            assertEquals(NotificationReadResult.RetryableFailure,
                repository.acknowledgeRead(NotificationTapRequest("dm:19:7", 9), repository.captureSession()))
        }
    }

    @Test
    fun `authentication rejection stays unauthorized rather than a definitive read denial`() {
        for (status in listOf(401, 403)) {
            var opened = 0
            val repository = MunitterNotificationRepository({ "Session=fixture-account" }) { url ->
                opened += 1
                if (opened == 1) Stub(url, 200, """{"requestToken":"fixture-csrf"}""")
                else Stub(url, status, "")
            }
            assertEquals(NotificationReadResult.Unauthorized,
                repository.acknowledgeRead(NotificationTapRequest("dm:19:7", 9), repository.captureSession()))
        }
    }

    @Test
    fun `ack posts csrf protected one-id request without persisting cookies`() {
        val cookie = "Session=fixture-account-a"
        val opened = mutableListOf<Stub>()
        val repository = MunitterNotificationRepository({ cookie }) { url ->
            val stub = if (opened.isEmpty()) {
                Stub(url, 200, """{"requestToken":"fixture-csrf"}""",
                    listOf("__Host-Munitter.Antiforgery=fixture-cookie; Secure", "Session=wrong-account; Secure"))
            } else {
                Stub(url, 200, """{"success":true,"markedCount":1,"acknowledgedNotificationIds":["user:42"],"deviceTotalUnreadCount":2}""")
            }
            opened += stub
            stub
        }
        val result = repository.acknowledgeRead("user:42", repository.captureSession()) as NotificationReadResult.Acknowledged
        assertEquals(setOf("user-42"), result.value.acknowledgedIds)
        assertEquals(2, result.value.unreadCount)
        assertEquals(2, opened.size)
        val post = opened[1]
        assertEquals("/Notifications", post.url.path)
        assertEquals("handler=MarkItemRead", post.url.query)
        assertEquals("POST", post.requestMethod)
        assertEquals("fixture-csrf", post.getRequestProperty("X-CSRF-TOKEN"))
        assertEquals("Session=fixture-account-a; __Host-Munitter.Antiforgery=fixture-cookie", post.getRequestProperty("Cookie"))
        assertEquals("""{"notificationIds":["user-42"]}""", post.written.toString(Charsets.UTF_8.name()))
        assertFalse(post.instanceFollowRedirects)
        assertEquals(cookie, repository.captureSession().cookie)
    }

    @Test
    fun `switch during csrf fetch prevents posting under a different account`() {
        var cookie = "Session=fixture-account-a"
        var opened = 0
        val repository = MunitterNotificationRepository({ cookie }) { url ->
            opened += 1
            Stub(url, 200, """{"requestToken":"fixture-csrf"}""", onResponse = { cookie = "Session=fixture-account-b" })
        }
        assertEquals(NotificationReadResult.RetryableFailure,
            repository.acknowledgeRead("user:42", repository.captureSession()))
        assertEquals(1, opened)
    }

    @Test
    fun `switch during post rejects even a successful old-account response`() {
        var cookie = "Session=fixture-account-a"
        var opened = 0
        val repository = MunitterNotificationRepository({ cookie }) { url ->
            opened += 1
            if (opened == 1) Stub(url, 200, """{"requestToken":"fixture-csrf"}""")
            else Stub(url, 200, """{"success":true,"acknowledgedNotificationIds":["user:42"],"deviceTotalUnreadCount":0}""",
                onResponse = { cookie = "Session=fixture-account-b" })
        }
        assertEquals(NotificationReadResult.RetryableFailure,
            repository.acknowledgeRead("user:42", repository.captureSession()))
        assertEquals(2, opened)
    }

    @Test
    fun `unauthorized csrf response does not post or fabricate acknowledgment`() {
        var opened = 0
        val repository = MunitterNotificationRepository({ "Session=fixture-account" }) { url ->
            opened += 1
            Stub(url, 401, "")
        }
        assertEquals(NotificationReadResult.Unauthorized,
            repository.acknowledgeRead("user:42", repository.captureSession()))
        assertEquals(1, opened)
    }

    @Test
    fun `device count comes from existing device ui state not active account fallback`() {
        var path = ""
        val repository = MunitterNotificationRepository({ "Session=fixture-account" }) { url ->
            path = url.path
            Stub(url, 200, """{"deviceTotalUnreadCount":4,"unreadCount":0}""")
        }
        val result = repository.fetchDeviceUnreadCount(repository.captureSession()) as NotificationCountResult.Count
        assertEquals("/api/realtime/ui-state", path)
        assertEquals(4, result.value)
        assertNull(result.currentAccountUserId)
    }

    @Test
    fun `device ui state identifies the current account separately from the linked badge count`() {
        val repository = MunitterNotificationRepository({ "Session=fixture-account" }) { url ->
            Stub(url, 200, """{"deviceTotalUnreadCount":4,"currentAccountUserId":7}""")
        }
        assertEquals(NotificationCountResult.Count(4, 7), repository.fetchDeviceUnreadCount(repository.captureSession()))
    }
}
