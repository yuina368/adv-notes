package com.advnotes.app

import com.advnotes.app.ai.ChatGptAuth
import com.advnotes.app.ai.ChatGptCodexClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** ChatGPT device-code sign-in parsing and the Codex model catalog. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChatGptAuthTest {

    @Test fun deviceCodeResponseParses() {
        val d = ChatGptAuth.parseDeviceCode(
            """{"device_auth_id":"deviceauth_abc","user_code":"ABCD-EFGH","interval":"5"}"""
        )
        assertEquals("deviceauth_abc", d?.deviceAuthId)
        assertEquals("ABCD-EFGH", d?.userCode)
        assertEquals(5L, d?.intervalSec)
    }

    @Test fun pendingPollKeepsWaiting() {
        val p = ChatGptAuth.parseDevicePoll(
            403,
            """{"error":{"message":"Device authorization is pending. Please try again.","code":"deviceauth_authorization_pending"}}"""
        )
        assertEquals(ChatGptAuth.Companion.DevicePoll.Pending, p)
    }

    @Test fun approvedPollReturnsCodeAndVerifier() {
        val p = ChatGptAuth.parseDevicePoll(
            200,
            """{"authorization_code":"code123","code_challenge":"chal","code_verifier":"verifier123"}"""
        )
        assertEquals(ChatGptAuth.Companion.DevicePoll.Done("code123", "verifier123"), p)
    }

    @Test fun expiredPollFails() {
        val p = ChatGptAuth.parseDevicePoll(403, """{"error":{"code":"deviceauth_authorization_expired"}}""")
        assertTrue(p is ChatGptAuth.Companion.DevicePoll.Failed && p.code == "expired")
    }

    @Test fun retiredModelsMigrateAndAreNotOffered() {
        assertEquals("gpt-6.2-sol", ChatGptCodexClient.effectiveModel("gpt-5.5"))
        assertEquals("gpt-6.2-sol", ChatGptCodexClient.effectiveModel("gpt-5.6-sol"))
        assertEquals("gpt-6.1-terra", ChatGptCodexClient.effectiveModel("gpt-5.6-terra"))
        assertEquals(ChatGptCodexClient.DEFAULT_MODEL, ChatGptCodexClient.effectiveModel(""))
        assertEquals("gpt-6.1-sol", ChatGptCodexClient.effectiveModel("gpt-6.1-sol"))
        assertFalse(ChatGptCodexClient.KNOWN_MODELS.any { it in setOf("gpt-5.5", "gpt-5.6-sol", "gpt-5.6-terra") })
        assertEquals("gpt-6.3-astra", ChatGptCodexClient.KNOWN_MODELS.first())
    }
}
