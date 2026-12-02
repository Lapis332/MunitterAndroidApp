package com.munitter.android.web

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceScreenGeometryBridgeContractTest {
    @Test
    fun `delivery is limited to the exact internal https origin`() {
        val policy = DeviceScreenGeometryOriginPolicy("dev.munitter.com")

        assertTrue(policy.isAllowedDocument("https://dev.munitter.com/home"))
        assertTrue(policy.isAllowedDocument("https://dev.munitter.com:443/home"))
        assertFalse(policy.isAllowedDocument("http://dev.munitter.com/home"))
        assertFalse(policy.isAllowedDocument("https://sub.dev.munitter.com/home"))
        assertFalse(policy.isAllowedDocument("https://user@dev.munitter.com/home"))
        assertFalse(policy.isAllowedDocument("https://dev.munitter.com:444/home"))
    }

    @Test
    fun `script uses the native setter and quotes payload as data`() {
        val script = DeviceScreenGeometryDeliveryScriptBuilder(
            "https://dev.munitter.com",
        ).build("""{"source":"value'\\\"</script>"}""")

        assertTrue(script.contains("window.location.origin !== \"https://dev.munitter.com\""))
        assertTrue(script.contains("receiver.setNativeGeometry(payload) === true"))
        assertTrue(script.contains("window.__munitterPendingDeviceScreenGeometry = payload"))
        assertTrue(script.contains("if (!accepted)"))
        assertTrue(script.contains("JSON.parse("))
        assertFalse(script.contains("const payload = {\"source\""))
    }

    @Test
    fun `closing the keyboard restores a previously accepted window after a rejected partial surface`() {
        val state = DeviceScreenGeometryDeliveryState()
        state.finish(checkNotNull(state.begin("full-window", force = false)), delivered = true)
        state.finish(checkNotNull(state.begin("partial-surface", force = false)), delivered = false)
        assertNotNull(state.begin("full-window", force = false))
    }

    @Test
    fun `late callbacks cannot acknowledge another attempt for the same geometry`() {
        val state = DeviceScreenGeometryDeliveryState()
        val older = checkNotNull(state.begin("full-window", force = false))
        val partial = checkNotNull(state.begin("partial-surface", force = false))
        val latest = checkNotNull(state.begin("full-window", force = false))
        state.finish(older, delivered = true)
        state.finish(partial, delivered = false)
        state.finish(latest, delivered = false)
        assertNotNull(state.begin("full-window", force = false))
    }

    @Test
    fun `delivery state deduplicates a document but permits a forced new document`() {
        val state = DeviceScreenGeometryDeliveryState()

        val first = checkNotNull(state.begin("document-a", force = false))
        assertNull(state.begin("document-a", force = false))
        state.finish(first, delivered = true)
        assertNull(state.begin("document-a", force = false))
        val forced = checkNotNull(state.begin("document-a", force = true))
        state.finish(forced, delivered = true)
        state.resetDocument()
        assertNotNull(state.begin("document-a", force = false))
    }
}
