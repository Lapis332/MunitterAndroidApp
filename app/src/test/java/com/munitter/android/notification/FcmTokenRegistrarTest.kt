package com.munitter.android.notification

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class FcmTokenRegistrarTest {
    @Test
    fun `registration sends boolean dm preview capability alongside existing fields`() {
        val payload = JSONObject(fcmRegistrationPayload("fixture-token", "Development", "test.application"))

        assertEquals(true, payload.get("supportsDmTextPreview"))
        assertEquals("fixture-token", payload.getString("token"))
        assertEquals("Android", payload.getString("platform"))
        assertEquals("Development", payload.getString("environment"))
        assertEquals("test.application", payload.getString("applicationId"))
    }
}
