package cn.trumpcard.jarvis.minilinux

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.Process
import java.security.MessageDigest
import java.util.Locale

/**
 * Enforces caller package and optional signing certificate SHA-256 allowlist on Binder IPC.
 */
object CallerVerifier {

    const val ALLOWED_CALLER_PACKAGE = "com.jarvisai.app"

    /**
     * Optional SHA-256 signing certificate allowlist (uppercase hex without colons).
     * Populate with the release signing certificate fingerprint of `com.jarvisai.app`
     * to enforce strict certificate pinning in production builds.
     */
    val ALLOWED_SIGNING_CERT_SHA256: Set<String> = emptySet()

    fun enforceCaller(context: Context) {
        val callingUid = Binder.getCallingUid()
        val myUid = Process.myUid()
        if (callingUid == myUid) {
            return
        }

        val pm = context.packageManager
        val callerPackages = pm.getPackagesForUid(callingUid)
        val callerCerts = if (!callerPackages.isNullOrEmpty() && callerPackages.contains(ALLOWED_CALLER_PACKAGE)) {
            readSigningCertSha256s(pm, ALLOWED_CALLER_PACKAGE)
        } else {
            emptySet()
        }

        if (!isCallerAllowed(callingUid, myUid, callerPackages, callerCerts)) {
            val pkgList = callerPackages?.joinToString(",") ?: "unknown"
            throw SecurityException(
                "Unauthorized caller uid=$callingUid packages=[$pkgList]; expected $ALLOWED_CALLER_PACKAGE"
            )
        }
    }

    internal fun isCallerAllowed(
        callingUid: Int,
        myUid: Int,
        callerPackages: Array<String>?,
        callerCertSha256s: Set<String>,
        allowedCertSha256s: Set<String> = ALLOWED_SIGNING_CERT_SHA256
    ): Boolean {
        if (callingUid == myUid) {
            return true
        }
        if (callerPackages == null || !callerPackages.contains(ALLOWED_CALLER_PACKAGE)) {
            return false
        }
        if (allowedCertSha256s.isEmpty()) {
            return true
        }
        val normalizedAllowed = allowedCertSha256s.map { normalizeFingerprint(it) }.toSet()
        return callerCertSha256s.any { normalizeFingerprint(it) in normalizedAllowed }
    }

    internal fun normalizeFingerprint(hex: String): String {
        return hex.replace(":", "").trim().uppercase(Locale.ROOT)
    }

    @Suppress("DEPRECATION")
    private fun readSigningCertSha256s(pm: PackageManager, packageName: String): Set<String> {
        return try {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                PackageManager.GET_SIGNATURES
            }
            val pkgInfo: PackageInfo = pm.getPackageInfo(packageName, flags)
            val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val signingInfo = pkgInfo.signingInfo ?: return emptySet()
                if (signingInfo.hasMultipleSigners()) {
                    signingInfo.apkContentsSigners
                } else {
                    signingInfo.signingCertificateHistory
                }
            } else {
                pkgInfo.signatures
            }
            signatures?.map { sha256Hex(it.toByteArray()) }?.toSet() ?: emptySet()
        } catch (_: Exception) {
            emptySet()
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02X".format(Locale.ROOT, it) }
    }
}
