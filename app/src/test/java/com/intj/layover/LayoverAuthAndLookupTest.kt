package com.intj.layover

import com.intj.layover.calling.LayoverApiClient
import com.intj.layover.calling.LayoverApiException
import com.intj.layover.calling.OnlineIdVisibilityPolicy
import com.intj.layover.calling.OnlineIdentityRules
import com.intj.layover.calling.signalingUrlToHttpBaseUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LayoverAuthAndLookupTest {

    @Test
    fun signalingUrlToHttpBaseUrl_convertsWssAndWsAndTrimsTrailingSlash() {
        assertEquals(
            "https://providers-carbon-crimes-operation.trycloudflare.com",
            signalingUrlToHttpBaseUrl("wss://providers-carbon-crimes-operation.trycloudflare.com")
        )
        assertEquals(
            "https://providers-carbon-crimes-operation.trycloudflare.com",
            signalingUrlToHttpBaseUrl("  WSS://providers-carbon-crimes-operation.trycloudflare.com///  ")
        )
        assertEquals(
            "http://192.168.1.10:8095",
            signalingUrlToHttpBaseUrl("ws://192.168.1.10:8095/")
        )
        assertEquals(
            "https://custom.layover.app/api",
            OnlineIdentityRules.signalingUrlToHttpBaseUrl("wss://custom.layover.app/api/")
        )
    }

    @Test
    fun isValidOnlineKey_acceptsLegacyAndServerIssuedIdsAndRejectsMalformed() {
        // Legacy format: <normalized_username>_<6_digits>
        assertTrue(OnlineIdentityRules.isValidOnlineKey("balaji_123456"))
        assertTrue(OnlineIdentityRules.isValidOnlineKey("alex_rivera_000042"))
        assertTrue(OnlineIdentityRules.isLegacyOnlineKey("balaji_123456"))

        // Server-issued & user-chosen IDs: [A-Za-z0-9_-]{4,32}
        assertTrue(OnlineIdentityRules.isValidOnlineKey("ab12"))
        assertTrue(OnlineIdentityRules.isValidOnlineKey("abc12"))
        assertTrue(OnlineIdentityRules.isValidOnlineKey("A1B2C3D4E5F6"))
        assertTrue(OnlineIdentityRules.isValidOnlineKey("a1b2c3d4e5f6"))
        assertTrue(OnlineIdentityRules.isValidOnlineKey("9F0E1D2C3B4A"))
        assertTrue(OnlineIdentityRules.isValidOnlineKey("user-1234_AB"))
        assertTrue(OnlineIdentityRules.isValidOnlineKey("A".repeat(32)))
        assertFalse(OnlineIdentityRules.isLegacyOnlineKey("A1B2C3D4E5F6"))
        assertNull(OnlineIdentityRules.extractPrefixFromOnlineKey("A1B2C3D4E5F6"))

        // Preserves uppercase for server-issued IDs on Profile / Peer Profile
        assertEquals("A1B2C3D4E5F6", OnlineIdVisibilityPolicy.formatOwnOnlineId("A1B2C3D4E5F6"))
        assertEquals("A1B2C3D4E5F6", OnlineIdVisibilityPolicy.formatPeerOnlineId("  A1B2C3D4E5F6 "))
        assertEquals("balaji_123456", OnlineIdVisibilityPolicy.formatOwnOnlineId("BALAJI_123456"))

        // Rejects malformed values
        assertFalse(OnlineIdentityRules.isValidOnlineKey(""))
        assertFalse(OnlineIdentityRules.isValidOnlineKey("abc")) // 3 chars (< 4)
        assertFalse(OnlineIdentityRules.isValidOnlineKey("A1B2 C3D4E5F6")) // whitespace
        assertFalse(OnlineIdentityRules.isValidOnlineKey("A1B2C3!@#456")) // invalid punctuation
        assertFalse(OnlineIdentityRules.isValidOnlineKey("A".repeat(33))) // > 32 chars
    }

    @Test
    fun apiClient_parsesGenerateOnlineIdResponse() {
        val id = LayoverApiClient.parseGenerateOnlineIdResponse("""{"onlineId":"A1B2C3D4E5F6"}""")
        assertEquals("A1B2C3D4E5F6", id)
    }

    @Test(expected = IllegalArgumentException::class)
    fun apiClient_rejectsGenerateOnlineIdResponseMissingField() {
        LayoverApiClient.parseGenerateOnlineIdResponse("""{"status":"ok"}""")
    }

    @Test
    fun apiClient_parsesCheckOnlineIdAvailabilityResponse() {
        assertTrue(
            LayoverApiClient.parseCheckOnlineIdAvailabilityResponse(
                """{"onlineId":"Balaji_07","available":true}"""
            )
        )
        assertFalse(
            LayoverApiClient.parseCheckOnlineIdAvailabilityResponse(
                """{"onlineId":"Balaji_07","available":false}"""
            )
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun apiClient_rejectsCheckOnlineIdAvailabilityResponseMissingField() {
        LayoverApiClient.parseCheckOnlineIdAvailabilityResponse("""{"onlineId":"Balaji_07"}""")
    }

    @Test
    fun apiClient_parsesLoginOtpRequestAndOtpAuthResponse() {
        val masked = LayoverApiClient.parseLoginOtpRequestResponse(
            """{"ok":true,"maskedEmail":"ba***i@example.com"}"""
        )
        assertEquals("ba***i@example.com", masked)

        val body = """
            {
              "token": "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.test.sig",
              "user": {
                "onlineId": "A1B2C3D4E5F6",
                "username": "Balaji",
                "email": "balaji@example.com",
                "age": 27,
                "gender": "MALE",
                "onlinePublicKey": "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEtest==",
                "backupKeyB64": "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
              }
            }
        """.trimIndent()

        val result = LayoverApiClient.parseAuthResponse(body)
        assertEquals("eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.test.sig", result.token)
        assertEquals("A1B2C3D4E5F6", result.user.onlineId)
        assertEquals("Balaji", result.user.username)
        assertEquals("balaji@example.com", result.user.email)
        assertEquals(27, result.user.age)
        assertEquals("MALE", result.user.gender)
        assertEquals("MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEtest==", result.user.onlinePublicKey)
        assertEquals("MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=", result.user.backupKeyB64)
    }

    @Test(expected = IllegalArgumentException::class)
    fun apiClient_rejectsLoginOtpRequestResponseMissingMaskedEmail() {
        LayoverApiClient.parseLoginOtpRequestResponse("""{"ok":true}""")
    }

    @Test
    fun apiClient_parsesAuthResponseWithNullOptionalFields() {
        val body = """
            {
              "token": "jwt_token_123",
              "user": {
                "onlineId": "99AA88BB77CC",
                "username": "Maya",
                "age": null,
                "gender": null,
                "onlinePublicKey": null
              }
            }
        """.trimIndent()

        val result = LayoverApiClient.parseAuthResponse(body)
        assertEquals("jwt_token_123", result.token)
        assertEquals("99AA88BB77CC", result.user.onlineId)
        assertEquals("Maya", result.user.username)
        assertNull(result.user.age)
        assertNull(result.user.gender)
        assertNull(result.user.onlinePublicKey)
    }

    @Test
    fun apiClient_parsesUserLookupResponse() {
        val onlineBody = """
            {
              "onlineId": "F0E1D2C3B4A5",
              "username": "Alex",
              "age": 24,
              "gender": "FEMALE",
              "onlinePublicKey": "PUB_KEY_B64",
              "isOnline": true
            }
        """.trimIndent()
        val onlineUser = LayoverApiClient.parseUserLookupResponse(onlineBody)
        assertEquals("F0E1D2C3B4A5", onlineUser.onlineId)
        assertEquals("Alex", onlineUser.username)
        assertEquals(24, onlineUser.age)
        assertEquals("FEMALE", onlineUser.gender)
        assertEquals("PUB_KEY_B64", onlineUser.onlinePublicKey)
        assertTrue(onlineUser.isOnline)

        val offlineBody = """
            {
              "onlineId": "112233445566",
              "username": "Sam",
              "age": null,
              "gender": null,
              "onlinePublicKey": null,
              "isOnline": false
            }
        """.trimIndent()
        val offlineUser = LayoverApiClient.parseUserLookupResponse(offlineBody)
        assertEquals("112233445566", offlineUser.onlineId)
        assertEquals("Sam", offlineUser.username)
        assertNull(offlineUser.age)
        assertNull(offlineUser.gender)
        assertNull(offlineUser.onlinePublicKey)
        assertFalse(offlineUser.isOnline)
    }

    @Test
    fun apiClient_mapsServerErrorCodesToFriendlyMessages() {
        val (code1, msg1) = LayoverApiClient.parseErrorCodeAndMessage(401, """{"error":"INVALID_CREDENTIALS"}""")
        assertEquals("INVALID_CREDENTIALS", code1)
        assertTrue(msg1.contains("Invalid", ignoreCase = true))

        val (code2, msg2) = LayoverApiClient.parseErrorCodeAndMessage(409, """{"error":"ONLINE_ID_TAKEN"}""")
        assertEquals("ONLINE_ID_TAKEN", code2)
        assertTrue(msg2.contains("already taken", ignoreCase = true))

        val (codeEmail, msgEmail) = LayoverApiClient.parseErrorCodeAndMessage(409, """{"error":"EMAIL_ALREADY_IN_USE"}""")
        assertEquals("EMAIL_ALREADY_IN_USE", codeEmail)
        assertTrue(msgEmail.contains("email", ignoreCase = true))

        val (codeDevice, msgDevice) = LayoverApiClient.parseErrorCodeAndMessage(
            409,
            """{"error":"ALREADY_LOGGED_IN_ON_ANOTHER_DEVICE"}"""
        )
        assertEquals("ALREADY_LOGGED_IN_ON_ANOTHER_DEVICE", codeDevice)
        assertTrue(msgDevice.contains("another device", ignoreCase = true))

        val (codeOtp, msgOtp) = LayoverApiClient.parseErrorCodeAndMessage(400, """{"error":"INVALID_OR_EXPIRED_OTP"}""")
        assertEquals("INVALID_OR_EXPIRED_OTP", codeOtp)
        assertTrue(msgOtp.contains("verification code", ignoreCase = true))

        val (codeSession, msgSession) = LayoverApiClient.parseErrorCodeAndMessage(401, """{"error":"SESSION_EXPIRED"}""")
        assertEquals("SESSION_EXPIRED", codeSession)
        assertTrue(msgSession.contains("session", ignoreCase = true))

        val (code3, msg3) = LayoverApiClient.parseErrorCodeAndMessage(503, """{"error":"DATABASE_UNAVAILABLE"}""")
        assertEquals("DATABASE_UNAVAILABLE", code3)
        assertTrue(msg3.contains("unavailable", ignoreCase = true))

        val diag401 = LayoverApiClient.formatThrowableForDiagnostics(
            LayoverApiException(401, "INVALID_CREDENTIALS", msg1)
        )
        assertTrue(diag401.startsWith("HTTP 401 INVALID_CREDENTIALS"))

        val diag409 = LayoverApiClient.formatThrowableForDiagnostics(
            LayoverApiException(409, "ALREADY_LOGGED_IN_ON_ANOTHER_DEVICE", msgDevice)
        )
        assertTrue(diag409.startsWith("HTTP 409 ALREADY_LOGGED_IN_ON_ANOTHER_DEVICE"))

        val diag502 = LayoverApiClient.formatThrowableForDiagnostics(
            LayoverApiException(502, null, "Server error (HTTP 502). Please try again.")
        )
        assertTrue(diag502.startsWith("HTTP 502 ("))

        val diagIo = LayoverApiClient.formatThrowableForDiagnostics(
            java.io.IOException("Failed to connect")
        )
        assertEquals("IOException: Failed to connect", diagIo)
    }
}
