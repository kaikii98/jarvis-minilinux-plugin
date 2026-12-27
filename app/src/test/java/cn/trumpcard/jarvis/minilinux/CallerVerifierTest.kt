package cn.trumpcard.jarvis.minilinux

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallerVerifierTest {

    @Test
    fun `allows same uid and com_jarvisai_app when cert allowlist is empty`() {
        assertTrue(
            CallerVerifier.isCallerAllowed(
                callingUid = 10001,
                myUid = 10001,
                callerPackages = null,
                callerCertSha256s = emptySet(),
                allowedCertSha256s = emptySet()
            )
        )
        assertTrue(
            CallerVerifier.isCallerAllowed(
                callingUid = 10002,
                myUid = 10001,
                callerPackages = arrayOf("com.jarvisai.app"),
                callerCertSha256s = emptySet(),
                allowedCertSha256s = emptySet()
            )
        )
    }

    @Test
    fun `rejects third-party packages`() {
        assertFalse(
            CallerVerifier.isCallerAllowed(
                callingUid = 10003,
                myUid = 10001,
                callerPackages = arrayOf("com.evil.app"),
                callerCertSha256s = emptySet(),
                allowedCertSha256s = emptySet()
            )
        )
        assertFalse(
            CallerVerifier.isCallerAllowed(
                callingUid = 10004,
                myUid = 10001,
                callerPackages = null,
                callerCertSha256s = emptySet(),
                allowedCertSha256s = emptySet()
            )
        )
    }

    @Test
    fun `enforces sha256 certificate allowlist when configured`() {
        val allowlist = setOf("AA:BB:CC:DD")
        assertTrue(
            CallerVerifier.isCallerAllowed(
                callingUid = 10002,
                myUid = 10001,
                callerPackages = arrayOf("com.jarvisai.app"),
                callerCertSha256s = setOf("aabbccdd"),
                allowedCertSha256s = allowlist
            )
        )
        assertFalse(
            CallerVerifier.isCallerAllowed(
                callingUid = 10002,
                myUid = 10001,
                callerPackages = arrayOf("com.jarvisai.app"),
                callerCertSha256s = setOf("11223344"),
                allowedCertSha256s = allowlist
            )
        )
    }
}
