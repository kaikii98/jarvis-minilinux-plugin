package cn.trumpcard.jarvis.minilinux

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.RemoteException
import cn.trumpcard.jarvis.minilinux.aidl.IJarvisMiniLinuxService
import cn.trumpcard.jarvis.minilinux.aidl.IMiniLinuxCallback
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Exported AIDL service exposing sandboxed Alpine Mini-Linux execution to `com.jarvisai.app`.
 */
class MiniLinuxService : Service() {

    private lateinit var runner: ProotRunner
    private lateinit var executor: ExecutorService

    private val binder = object : IJarvisMiniLinuxService.Stub() {
        override fun getPluginInfo(): String {
            CallerVerifier.enforceCaller(this@MiniLinuxService)
            return runner.getPluginInfoJson()
        }

        override fun bootstrapRuntime(packagesJson: String?, callback: IMiniLinuxCallback?) {
            CallerVerifier.enforceCaller(this@MiniLinuxService)
            executor.submit {
                runner.bootstrapRuntime(
                    packagesJson = packagesJson,
                    onLog = { stream, chunk ->
                        safeOnLog(callback, "bootstrap", stream, chunk)
                    },
                    onComplete = { exitCode, errorMessage ->
                        safeOnComplete(callback, "bootstrap", exitCode, errorMessage)
                    }
                )
            }
        }

        override fun execCommand(
            requestId: String?,
            command: String?,
            workspaceDir: String?,
            timeoutMs: Int,
            envJson: String?,
            callback: IMiniLinuxCallback?
        ) {
            CallerVerifier.enforceCaller(this@MiniLinuxService)
            val idForError = requestId ?: ""
            executor.submit {
                if (requestId == null || command == null) {
                    safeOnComplete(callback, idForError, -1, "requestId and command are required")
                    return@submit
                }
                runner.execCommand(
                    requestId = requestId,
                    command = command,
                    workspaceDir = workspaceDir,
                    timeoutMs = timeoutMs,
                    envJson = envJson,
                    onLog = { stream, chunk ->
                        safeOnLog(callback, requestId, stream, chunk)
                    },
                    onComplete = { exitCode, errorMessage ->
                        safeOnComplete(callback, requestId, exitCode, errorMessage)
                    }
                )
            }
        }

        override fun cancelCommand(requestId: String?): Boolean {
            CallerVerifier.enforceCaller(this@MiniLinuxService)
            if (requestId.isNullOrBlank()) return false
            return runner.cancelCommand(requestId)
        }
    }

    override fun onCreate() {
        super.onCreate()
        runner = ProotRunner(applicationContext)
        executor = Executors.newCachedThreadPool()
    }

    override fun onBind(intent: Intent?): IBinder {
        CallerVerifier.enforceCaller(this)
        return binder
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun safeOnLog(
        callback: IMiniLinuxCallback?,
        requestId: String,
        stream: String,
        chunk: String
    ) {
        try {
            callback?.onLog(requestId, stream, chunk)
        } catch (_: RemoteException) {
        }
    }

    private fun safeOnComplete(
        callback: IMiniLinuxCallback?,
        requestId: String,
        exitCode: Int,
        errorMessage: String?
    ) {
        try {
            callback?.onComplete(requestId, exitCode, errorMessage)
        } catch (_: RemoteException) {
        }
    }
}
