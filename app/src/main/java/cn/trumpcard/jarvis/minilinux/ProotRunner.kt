package cn.trumpcard.jarvis.minilinux

import android.content.Context
import android.os.Build
import android.system.Os
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages Alpine Mini-Linux rootfs extraction and sandboxed PRoot execution.
 *
 * W^X / Android 10+ compliance:
 * All native executables (`libproot.so`, `libtalloc.so`, `libproot-loader.so`) are packaged in
 * `jniLibs/arm64-v8a/` with `android:extractNativeLibs="true"` and invoked exclusively from
 * `context.applicationInfo.nativeLibraryDir`.
 */
class ProotRunner(private val context: Context) {

    private val nativeLibDir = File(context.applicationInfo.nativeLibraryDir)
    private val rootfsDir = File(context.filesDir, "rootfs")
    private val workspacesRoot = File(context.filesDir, "workspaces")
    private val prootTmpDir = File(context.cacheDir, "proot-tmp")
    private val bootstrappedMarker = File(rootfsDir, ".jarvis_rootfs_ready")

    private val activeProcesses = ConcurrentHashMap<String, ProcessHandle>()
    private val bootstrapLock = Any()

    private data class ProcessHandle(
        val process: Process,
        val cancelled: AtomicBoolean = AtomicBoolean(false)
    )

    fun getCurrentAbi(): String {
        return Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"
    }

    fun areNativeBinariesReady(): Boolean {
        return prootBinary().isFile && tallocLibrary().isFile && prootLoaderBinary().isFile
    }

    fun isRootfsInitialized(): Boolean {
        return bootstrappedMarker.isFile && File(rootfsDir, "etc/alpine-release").isFile
    }

    fun isRootfsReady(): Boolean = isRootfsInitialized()

    fun getPluginInfoJson(): String {
        val rootfsReady = isRootfsReady()
        val nativeReady = areNativeBinariesReady()
        var pythonVer = ""
        var nodeVer = ""
        var gitVer = ""

        if (rootfsReady && nativeReady) {
            val probeOutput = runQuickProbe(
                "python3 -V 2>/dev/null || true; " +
                    "echo '---'; node -v 2>/dev/null || true; " +
                    "echo '---'; git --version 2>/dev/null || true"
            )
            val parts = probeOutput.split("---")
            pythonVer = parts.getOrNull(0)?.trim().orEmpty()
            nodeVer = parts.getOrNull(1)?.trim().orEmpty()
            gitVer = parts.getOrNull(2)?.trim().orEmpty()
        }

        return JSONObject().apply {
            put("version", BuildConfig.VERSION_NAME)
            put("abi", getCurrentAbi())
            put("nativeBinariesReady", nativeReady)
            put("rootfsReady", rootfsReady)
            put("python3", pythonVer)
            put("node", nodeVer)
            put("git", gitVer)
        }.toString()
    }

    fun bootstrapRuntime(
        packagesJson: String?,
        onLog: (stream: String, chunk: String) -> Unit,
        onComplete: (exitCode: Int, errorMessage: String?) -> Unit
    ) {
        synchronized(bootstrapLock) {
            try {
                ensureNativeBinariesPresent()
                val requestedPackages = SandboxPolicy.parsePackagesJson(packagesJson)
                val installPackages = (listOf("ca-certificates") + requestedPackages).distinct()

                if (!File(rootfsDir, "etc/alpine-release").isFile) {
                    onLog("stdout", "[1/3] Extracting Alpine 3.21 aarch64 minirootfs...\n")
                    extractRootfsAsset()
                } else {
                    onLog("stdout", "[1/3] Base rootfs already extracted, reusing.\n")
                }

                onLog("stdout", "[2/3] Configuring DNS (223.5.5.5 / 8.8.8.8 / 1.1.1.1) and probing Alpine HTTP mirrors...\n")
                configureDns()

                var hitMirrorName: String? = null
                var lastError: String? = null
                var updateCode = -1

                for ((index, mirrorEntry) in SandboxPolicy.HTTP_MIRROR_CANDIDATES.withIndex()) {
                    val (mirrorName, repos) = mirrorEntry
                    onLog("stdout", "[2/3] Trying mirror ${index + 1}/${SandboxPolicy.HTTP_MIRROR_CANDIDATES.size}: $mirrorName...\n")
                    writeRepositories(repos)

                    execCommandInternal(
                        requestId = "bootstrap-update-$index",
                        command = "apk update",
                        workspaceDir = null,
                        timeoutMs = SandboxPolicy.DEFAULT_TIMEOUT_MS,
                        envJson = null,
                        requireBootstrapped = false,
                        onLog = onLog,
                        onComplete = { code, err ->
                            updateCode = code
                            lastError = err
                        }
                    )

                    if (updateCode == 0) {
                        hitMirrorName = mirrorName
                        onLog("stdout", "[2/3] Mirror hit: $mirrorName\n")
                        break
                    } else {
                        onLog("stderr", "[2/3] Mirror failed ($mirrorName, exit=$updateCode): ${lastError ?: "apk update failed"}\n")
                    }
                }

                if (hitMirrorName == null) {
                    onComplete(updateCode, lastError ?: "All Alpine HTTP mirrors failed during apk update")
                    return
                }

                onLog("stdout", "[3/3] Installing packages (${installPackages.joinToString(" ")}) from $hitMirrorName...\n")
                val pkgArgs = installPackages.joinToString(" ")
                val installCmd = "apk add --no-cache $pkgArgs"

                var finalCode = -1
                execCommandInternal(
                    requestId = "bootstrap-install",
                    command = installCmd,
                    workspaceDir = null,
                    timeoutMs = SandboxPolicy.MAX_TIMEOUT_MS,
                    envJson = null,
                    requireBootstrapped = false,
                    onLog = onLog,
                    onComplete = { code, err ->
                        finalCode = code
                        lastError = err
                    }
                )

                if (finalCode == 0) {
                    val markerContent = "mirror=$hitMirrorName\ntimestamp=${System.currentTimeMillis()}\n"
                    bootstrappedMarker.writeText(markerContent, StandardCharsets.UTF_8)
                    onLog("stdout", "[done] Alpine Mini-Linux runtime is ready (mirror: $hitMirrorName).\n")
                    onComplete(0, null)
                } else {
                    onComplete(finalCode, lastError ?: "apk install failed with exit code $finalCode")
                }
            } catch (e: Exception) {
                val detail = "${e.javaClass.simpleName}: ${e.message ?: "Bootstrap failed"}"
                onLog("stderr", "Bootstrap error ($detail)\n")
                onComplete(-1, detail)
            }
        }
    }

    fun execCommand(
        requestId: String,
        command: String,
        workspaceDir: String?,
        timeoutMs: Int,
        envJson: String?,
        onLog: (stream: String, chunk: String) -> Unit,
        onComplete: (exitCode: Int, errorMessage: String?) -> Unit
    ) {
        execCommandInternal(
            requestId = requestId,
            command = command,
            workspaceDir = workspaceDir,
            timeoutMs = timeoutMs,
            envJson = envJson,
            requireBootstrapped = true,
            onLog = onLog,
            onComplete = onComplete
        )
    }

    fun cancelCommand(requestId: String): Boolean {
        val handle = activeProcesses[requestId] ?: return false
        handle.cancelled.set(true)
        terminateProcessTree(handle.process)
        return true
    }

    private fun execCommandInternal(
        requestId: String,
        command: String,
        workspaceDir: String?,
        timeoutMs: Int,
        envJson: String?,
        requireBootstrapped: Boolean,
        onLog: (stream: String, chunk: String) -> Unit,
        onComplete: (exitCode: Int, errorMessage: String?) -> Unit
    ) {
        val validRequestId: String
        val validCommand: String
        val resolvedWorkspace: File
        val resolvedTimeoutMs: Int
        val extraEnv: Map<String, String>
        try {
            validRequestId = SandboxPolicy.validateRequestId(requestId)
            validCommand = SandboxPolicy.validateCommand(command)
            if (requireBootstrapped && !isRootfsReady()) {
                throw IllegalStateException("Mini-Linux rootfs is not initialized. Call bootstrapRuntime first.")
            }
            ensureNativeBinariesPresent()
            workspacesRoot.mkdirs()
            resolvedWorkspace = SandboxPolicy.resolveWorkspaceDir(workspacesRoot, workspaceDir)
            resolvedWorkspace.mkdirs()
            resolvedTimeoutMs = SandboxPolicy.resolveTimeoutMs(timeoutMs)
            extraEnv = SandboxPolicy.parseEnvJson(envJson)
        } catch (e: Exception) {
            onComplete(-1, e.message ?: "Invalid execution parameters")
            return
        }

        if (activeProcesses.containsKey(validRequestId)) {
            onComplete(-1, "Duplicate active requestId: $validRequestId")
            return
        }

        prootTmpDir.mkdirs()

        val cmd = mutableListOf(
            prootBinary().absolutePath,
            "--link2symlink",
            "-0",
            "-r", rootfsDir.absolutePath,
            "-b", "/dev",
            "-b", "/proc",
            "-b", "/sys",
            "-b", "${resolvedWorkspace.absolutePath}:/workspace",
            "-w", "/workspace",
            "/usr/bin/env", "-i",
            "HOME=/root",
            "TERM=xterm-256color",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "LANG=C.UTF-8"
        )
        for ((k, v) in extraEnv) {
            cmd.add("$k=$v")
        }
        cmd.add("/bin/sh")
        cmd.add("-c")
        cmd.add(validCommand)

        val pb = ProcessBuilder(cmd)
        pb.directory(resolvedWorkspace)
        val env = pb.environment()
        env["PROOT_TMP_DIR"] = prootTmpDir.absolutePath
        env["PROOT_LOADER"] = prootLoaderBinary().absolutePath
        env["LD_LIBRARY_PATH"] = nativeLibDir.absolutePath
        env["PROOT_NO_SECCOMP"] = "1"

        var process: Process? = null
        try {
            process = pb.start()
            val handle = ProcessHandle(process)
            activeProcesses[validRequestId] = handle

            val limiter = OutputLimiter(SandboxPolicy.MAX_OUTPUT_BYTES)
            val stdoutThread = Thread({
                drainStream(process.inputStream, "stdout", limiter, onLog)
            }, "proot-out-$validRequestId")
            val stderrThread = Thread({
                drainStream(process.errorStream, "stderr", limiter, onLog)
            }, "proot-err-$validRequestId")
            stdoutThread.start()
            stderrThread.start()

            val finished = process.waitFor(resolvedTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
            if (!finished) {
                terminateProcessTree(process)
                stdoutThread.join(1500)
                stderrThread.join(1500)
                if (handle.cancelled.get()) {
                    onComplete(-1, "Command cancelled")
                } else {
                    onComplete(-1, "Command timed out after ${resolvedTimeoutMs}ms")
                }
                return
            }

            stdoutThread.join(2000)
            stderrThread.join(2000)
            val exitCode = process.exitValue()
            if (handle.cancelled.get()) {
                onComplete(-1, "Command cancelled")
            } else {
                onComplete(exitCode, null)
            }
        } catch (e: Exception) {
            process?.let { terminateProcessTree(it) }
            onComplete(-1, e.message ?: "Execution failed")
        } finally {
            activeProcesses.remove(validRequestId)
        }
    }

    private fun runQuickProbe(command: String): String {
        val sb = StringBuilder()
        execCommandInternal(
            requestId = "probe-${System.nanoTime()}",
            command = command,
            workspaceDir = null,
            timeoutMs = 10_000,
            envJson = null,
            requireBootstrapped = true,
            onLog = { stream, chunk ->
                if (stream == "stdout") sb.append(chunk)
            },
            onComplete = { _, _ -> }
        )
        return sb.toString()
    }

    private fun drainStream(
        inputStream: java.io.InputStream,
        streamName: String,
        limiter: OutputLimiter,
        onLog: (stream: String, chunk: String) -> Unit
    ) {
        try {
            InputStreamReader(inputStream, StandardCharsets.UTF_8).use { reader ->
                val buffer = CharArray(4096)
                while (true) {
                    val read = reader.read(buffer)
                    if (read <= 0) break
                    val chunk = String(buffer, 0, read)
                    val allowed = limiter.consume(chunk)
                    if (!allowed.isNullOrEmpty()) {
                        onLog(streamName, allowed)
                    }
                }
            }
        } catch (_: Exception) {
            // Stream closed on process termination
        }
    }

    private fun ensureNativeBinariesPresent() {
        val missing = mutableListOf<String>()
        if (!prootBinary().isFile) missing.add("libproot.so")
        if (!tallocLibrary().isFile) missing.add("libtalloc.so")
        if (!prootLoaderBinary().isFile) missing.add("libproot-loader.so")
        if (missing.isNotEmpty()) {
            throw IllegalStateException(
                "Missing native binaries in ${nativeLibDir.absolutePath}: ${missing.joinToString(", ")}"
            )
        }
    }

    private fun extractRootfsAsset() {
        if (rootfsDir.exists()) {
            rootfsDir.deleteRecursively()
        }
        rootfsDir.mkdirs()

        val rootCanonical = rootfsDir.canonicalFile
        val pendingHardLinks = mutableListOf<Pair<File, String>>()

        val assetStream = try {
            context.assets.open(ROOTFS_ASSET_NAME)
        } catch (e: Exception) {
            val availableAssets = try {
                context.assets.list("")?.joinToString(", ") ?: "<null>"
            } catch (listEx: Exception) {
                "<list failed: ${listEx.javaClass.simpleName}: ${listEx.message}>"
            }
            throw IllegalStateException(
                "Failed to open asset '$ROOTFS_ASSET_NAME' (${e.javaClass.simpleName}: ${e.message}); " +
                    "available root assets=[$availableAssets]",
                e
            )
        }

        assetStream.use { raw ->
            GzipCompressorInputStream(BufferedInputStream(raw, 65536)).use { gz ->
                TarArchiveInputStream(gz).use { tar ->
                    var entry: TarArchiveEntry? = tar.nextEntry
                    while (entry != null) {
                        val relName = entry.name.trimStart('.', '/')
                        if (relName.isNotEmpty()) {
                            val target = File(rootCanonical, relName).canonicalFile
                            val rootPath = rootCanonical.path
                            val targetPath = target.path
                            if (targetPath != rootPath && !targetPath.startsWith("$rootPath${File.separator}")) {
                                throw SecurityException("Blocked TarSlip path: ${entry.name}")
                            }

                            when {
                                entry.isDirectory -> {
                                    target.mkdirs()
                                }
                                entry.isSymbolicLink -> {
                                    target.parentFile?.mkdirs()
                                    if (target.exists()) target.delete()
                                    Os.symlink(entry.linkName, target.absolutePath)
                                }
                                entry.isLink -> {
                                    val linkRel = entry.linkName.trimStart('.', '/')
                                    pendingHardLinks.add(target to linkRel)
                                }
                                entry.isFile -> {
                                    target.parentFile?.mkdirs()
                                    FileOutputStream(target).use { out ->
                                        tar.copyTo(out)
                                    }
                                    try {
                                        Os.chmod(target.absolutePath, entry.mode and 0x1FF)
                                    } catch (_: Exception) {
                                        target.setExecutable((entry.mode and 0b001_000_000) != 0, false)
                                    }
                                }
                            }
                        }
                        entry = tar.nextEntry
                    }
                }
            }
        }

        for ((target, linkRel) in pendingHardLinks) {
            val source = File(rootCanonical, linkRel).canonicalFile
            if (source.exists()) {
                target.parentFile?.mkdirs()
                if (target.exists()) target.delete()
                try {
                    Os.link(source.absolutePath, target.absolutePath)
                } catch (_: Exception) {
                    source.copyTo(target, overwrite = true)
                }
            }
        }
    }

    private fun configureDns() {
        val etcDir = File(rootfsDir, "etc").apply { mkdirs() }
        File(etcDir, "resolv.conf").writeText(
            "nameserver 223.5.5.5\nnameserver 8.8.8.8\nnameserver 1.1.1.1\n",
            StandardCharsets.UTF_8
        )
    }

    private fun writeRepositories(repositories: List<String>) {
        val apkDir = File(rootfsDir, "etc/apk").apply { mkdirs() }
        File(apkDir, "repositories").writeText(
            repositories.joinToString("\n") + "\n",
            StandardCharsets.UTF_8
        )
    }

    private fun terminateProcessTree(process: Process) {
        val pid = extractPid(process)
        if (pid != null && pid > 0) {
            val descendants = collectDescendantPids(pid)
            for (childPid in descendants.reversed()) {
                try {
                    Os.kill(childPid, 9)
                } catch (_: Exception) {
                }
            }
            try {
                Os.kill(-pid, 9)
            } catch (_: Exception) {
            }
            try {
                Os.kill(pid, 9)
            } catch (_: Exception) {
            }
        }
        try {
            process.destroyForcibly()
        } catch (_: Exception) {
        }
    }

    private fun extractPid(process: Process): Int? {
        return try {
            val field = process.javaClass.getDeclaredField("pid")
            field.isAccessible = true
            field.getInt(process)
        } catch (_: Exception) {
            null
        }
    }

    private fun collectDescendantPids(rootPid: Int): List<Int> {
        val childrenMap = hashMapOf<Int, MutableList<Int>>()
        val procDir = File("/proc")
        val entries = procDir.listFiles() ?: return emptyList()
        for (entry in entries) {
            val pid = entry.name.toIntOrNull() ?: continue
            val statFile = File(entry, "stat")
            if (!statFile.isFile) continue
            try {
                val content = statFile.readText()
                val rparen = content.lastIndexOf(')')
                if (rparen <= 0) continue
                val rest = content.substring(rparen + 2).split(' ')
                val ppid = rest.getOrNull(1)?.toIntOrNull() ?: continue
                childrenMap.getOrPut(ppid) { mutableListOf() }.add(pid)
            } catch (_: Exception) {
            }
        }

        val result = mutableListOf<Int>()
        val queue = ArrayDeque<Int>()
        queue.add(rootPid)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            val kids = childrenMap[current] ?: continue
            for (kid in kids) {
                result.add(kid)
                queue.add(kid)
            }
        }
        return result
    }

    private fun prootBinary(): File = File(nativeLibDir, "libproot.so")
    private fun tallocLibrary(): File = File(nativeLibDir, "libtalloc.so")
    private fun prootLoaderBinary(): File = File(nativeLibDir, "libproot-loader.so")

    companion object {
        const val ROOTFS_ASSET_NAME = "alpine-minirootfs-aarch64.tgz.bin"
    }
}
