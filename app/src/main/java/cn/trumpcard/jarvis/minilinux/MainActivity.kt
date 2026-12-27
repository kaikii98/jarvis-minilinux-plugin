package cn.trumpcard.jarvis.minilinux

import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var runner: ProotRunner
    private lateinit var tvStatusAbi: TextView
    private lateinit var tvStatusBinaries: TextView
    private lateinit var tvStatusRootfs: TextView
    private lateinit var tvStatusTools: TextView
    private lateinit var btnBootstrap: Button
    private lateinit var btnSelfTest: Button
    private lateinit var scrollLogs: ScrollView
    private lateinit var tvLogs: TextView

    private val uiJob = SupervisorJob()
    private val uiScope = CoroutineScope(Dispatchers.Main + uiJob)
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        runner = ProotRunner(applicationContext)
        tvStatusAbi = findViewById(R.id.tvStatusAbi)
        tvStatusBinaries = findViewById(R.id.tvStatusBinaries)
        tvStatusRootfs = findViewById(R.id.tvStatusRootfs)
        tvStatusTools = findViewById(R.id.tvStatusTools)
        btnBootstrap = findViewById(R.id.btnBootstrap)
        btnSelfTest = findViewById(R.id.btnSelfTest)
        scrollLogs = findViewById(R.id.scrollLogs)
        tvLogs = findViewById(R.id.tvLogs)

        btnBootstrap.setOnClickListener { runBootstrap() }
        btnSelfTest.setOnClickListener { runSelfTest() }

        appendLog("[info] Jarvis Mini-Linux Plugin v${BuildConfig.VERSION_NAME} ready.\n")
        refreshStatus()
    }

    override fun onDestroy() {
        uiJob.cancel()
        super.onDestroy()
    }

    private fun refreshStatus() {
        uiScope.launch {
            val infoJson = withContext(Dispatchers.IO) {
                runner.getPluginInfoJson()
            }
            val obj = JSONObject(infoJson)
            val abi = obj.optString("abi", "unknown")
            val nativeReady = obj.optBoolean("nativeBinariesReady", false)
            val rootfsReady = obj.optBoolean("rootfsReady", false)
            val py = obj.optString("python3", "").ifBlank { "-" }
            val node = obj.optString("node", "").ifBlank { "-" }
            val git = obj.optString("git", "").ifBlank { "-" }

            tvStatusAbi.text = "ABI: $abi"
            tvStatusBinaries.text = "NATIVE BINS (libproot/libtalloc/loader): ${if (nativeReady) "READY" else "MISSING"}"
            tvStatusRootfs.text = "ROOTFS: ${if (rootfsReady) "READY" else "NOT INITIALIZED"}"
            tvStatusTools.text = "python3: $py\nnode: $node\ngit: $git"
        }
    }

    private fun runBootstrap() {
        if (busy) return
        setBusy(true)
        appendLog("\n=== 初始化 Mini-Linux（HTTP 多源镜像 + Python/Node/Git）===\n")
        uiScope.launch {
            withContext(Dispatchers.IO) {
                runner.bootstrapRuntime(
                    packagesJson = null,
                    onLog = { stream, chunk ->
                        runOnUiThread { appendLog("[$stream] $chunk") }
                    },
                    onComplete = { exitCode, errorMessage ->
                        runOnUiThread {
                            if (exitCode == 0) {
                                appendLog("[exit] 0 (Bootstrap succeeded)\n")
                            } else {
                                appendLog("[exit] $exitCode (${errorMessage ?: "failed"})\n")
                            }
                            setBusy(false)
                            refreshStatus()
                        }
                    }
                )
            }
        }
    }

    private fun runSelfTest() {
        if (busy) return
        setBusy(true)
        val cmd = "python3 -V && node -v && git --version"
        appendLog("\n=== 自测命令: $cmd ===\n")
        uiScope.launch {
            withContext(Dispatchers.IO) {
                runner.execCommand(
                    requestId = "selftest-${System.currentTimeMillis()}",
                    command = cmd,
                    workspaceDir = "selftest",
                    timeoutMs = SandboxPolicy.DEFAULT_TIMEOUT_MS,
                    envJson = null,
                    onLog = { stream, chunk ->
                        runOnUiThread { appendLog("[$stream] $chunk") }
                    },
                    onComplete = { exitCode, errorMessage ->
                        runOnUiThread {
                            if (exitCode == 0) {
                                appendLog("[exit] 0 (Self-test passed)\n")
                            } else {
                                appendLog("[exit] $exitCode (${errorMessage ?: "failed"})\n")
                            }
                            setBusy(false)
                            refreshStatus()
                        }
                    }
                )
            }
        }
    }

    private fun setBusy(isBusy: Boolean) {
        busy = isBusy
        btnBootstrap.isEnabled = !isBusy
        btnSelfTest.isEnabled = !isBusy
    }

    private fun appendLog(text: String) {
        tvLogs.append(text)
        scrollLogs.post { scrollLogs.fullScroll(View.FOCUS_DOWN) }
    }
}
