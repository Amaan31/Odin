package com.hermesagent.hermes_android

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import android.system.Os
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.net.ServerSocket
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.zip.ZipInputStream

/**
 * Odin prefix runtime: Hermes asli berjalan di dalam prefix Termux-style
 * milik Odin sendiri (files/usr), bukan arsip local-runtime Ares/Chaquopy.
 *
 * Aset (dibuat tools/odin-prefix/build_prefix_assets.py, tidak di-commit):
 *  - assets/odin-prefix/odin-bootstrap.zip  -> files/usr (bash/coreutils)
 *  - assets/odin-prefix/odin-hermes.zip     -> files/usr/lib/hermes-agent
 *  - assets/odin-prefix/odin_launcher.py    -> files/odin/
 *  - assets/odin-prefix/ares_local_runtime/ -> files/odin/ares_local_runtime/
 *
 * applicationId "odin.agent" (10 byte) + targetSdk 28 membuat path prefix
 * hasil patch byte com.termux -> odin.agent valid dan exec dari files/usr
 * diizinkan Android (pola Yhoanes/Termux).
 *
 * Kontrak MethodChannel sama dengan LocalRuntimeBridge Ares supaya UI
 * local-runtime Odin yang sudah ada dipakai apa adanya. "Model" di sini
 * adalah Hermes prefix itu sendiri (sudah terpasang, tanpa unduhan model);
 * model/provider dipilih lewat onboarding cloud/Nous/endpoint sendiri.
 */
class PrefixRuntimeBridge(private val context: Context) {

    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var eventListener: ((Map<String, Any?>) -> Unit)? = null
    @Volatile private var process: Process? = null
    @Volatile private var runtimeState: String = "stopped"
    @Volatile private var runtimePort: Int = 0
    @Volatile private var generation: Int = 0
    @Volatile private var lastError: String? = null
    @Volatile private var extracted: Boolean = false

    private val filesDir: File get() = context.filesDir
    private val prefixDir: File get() = File(filesDir, "usr")
    private val odinDir: File get() = File(filesDir, "odin")
    private val hermesHome: File get() = File(filesDir, "local-hermes/home")
    private val logFile: File get() = File(odinDir, "prefix-runtime.log")

    // ---- kontrak LocalRuntimeBridge -------------------------------------

    fun setEventListener(listener: ((Map<String, Any?>) -> Unit)?) {
        eventListener = listener
    }

    fun getCapabilities(): Map<String, Any?> {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val free = runCatching { StatFs(filesDir.absolutePath).availableBytes }.getOrDefault(0L)
        val model = mapOf<String, Any?>(
            "id" to MODEL_ID,
            "displayName" to "Hermes di HP ini (prefix Odin)",
            "filename" to "",
            "repository" to "",
            "revision" to "",
            "expectedBytes" to 0L,
            "expectedSha256" to "",
            "license" to "MIT",
            "fp16KvBytesAt4096" to 0L,
            "capabilityLabel" to "Hermes penuh, terminal prefix sendiri",
            "description" to "Hermes Agent asli berjalan di prefix Odin di HP ini. " +
                "Pilih model dari Nous atau endpoint sendiri sesudah masuk.",
            "estimatedMinRuntimeRamBytes" to 1_000_000_000L,
            "minimumTotalRamBytes" to 2_000_000_000L,
            "ramRequirementLabel" to "2 GB+",
            "recommendedRamLabel" to "4 GB recommended",
            "accelerationDescription" to "Prefix Termux-style Odin, tanpa server.",
            "experimental" to true,
            "supportsTools" to true,
            "maxContextLength" to 131072,
            "decodeBackend" to "odin-prefix",
            "totalDownloadBytes" to 0L,
            "requiredFreeStorageBytes" to 1_500_000_000L,
            "recommendedContextLength" to 32768,
            "recommendedThreads" to 2,
            "storageSufficient" to (free > 1_500_000_000L),
            "memorySufficient" to (mem.totalMem >= 2_000_000_000L),
        )
        return mapOf(
            "supported" to true,
            "buildEnabled" to true,
            "reason" to null,
            "abi" to (Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"),
            "apiLevel" to Build.VERSION.SDK_INT,
            "totalRamBytes" to mem.totalMem,
            "availableRamBytes" to mem.availMem,
            "freeStorageBytes" to free,
            "requiredFreeStorageBytes" to 1_500_000_000L,
            "estimatedMinRuntimeRamBytes" to 1_000_000_000L,
            "recommendedContextLength" to 32768,
            "recommendedThreads" to 2,
            "storageSufficient" to (free > 1_500_000_000L),
            "memorySufficient" to (mem.totalMem >= 2_000_000_000L),
            "runtimeForkCommit" to "",
            "runtimeForkShort" to "",
            "runtimeUpstreamBaseCommit" to "",
            "runtimeUpstreamBaseShort" to "",
            "runtimeForkBranch" to "",
            "runtimePublishedUpstream" to false,
            "llamaCppCommit" to "",
            "singlePinnedModelOnly" to true,
            "basicChatTextOnly" to false,
            "desktopHost" to false,
            "model" to model,
            "models" to listOf(model),
        )
    }

    fun runtimeCapabilities(): Map<String, Any?> = mapOf(
        "profile" to "full",
        "basicChatTextOnly" to false,
        "backgroundSupported" to true,
        "backgroundEnabled" to true,
        "localModelForegroundOnly" to false,
        "prefixRuntime" to true,
    )

    fun getStatus(): Map<String, Any?> = statusMap()

    private fun statusMap(): Map<String, Any?> = mapOf(
        "supported" to true,
        "runtimeState" to runtimeState,
        "running" to (runtimeState == "running"),
        "port" to if (runtimeState == "running") runtimePort else 0,
        "nCtx" to 32768,
        "runtimeErrorCode" to if (runtimeState == "error") "prefix_start_failed" else null,
        "runtimeErrorMessage" to lastError,
        "modelId" to MODEL_ID,
        // Prefix+Hermes tertanam di APK: tidak ada unduhan model.
        "modelInstalled" to true,
        "localModelLoaded" to (runtimeState == "running" || extracted),
        "downloadState" to "ready",
        "downloadedBytes" to 0L,
        "totalBytes" to 0L,
        "downloadErrorCode" to null,
        "downloadErrorMessage" to null,
        "generation" to generation,
    )

    private fun emitStatus() {
        runCatching { eventListener?.invoke(statusMap()) }
    }

    fun selectModel(modelId: String?): Map<String, Any?> =
        if (modelId == null || modelId == MODEL_ID) mapOf("ok" to true)
        else mapOf("ok" to false, "errorCode" to "unknown_model", "error" to "Model tidak dikenal: $modelId")

    fun startDownload(modelId: String?, callback: (Map<String, Any?>) -> Unit) {
        // Tidak ada yang diunduh; ekstrak prefix saja supaya siap.
        executor.execute {
            val err = runCatching { ensureExtracted() }.exceptionOrNull()
            callback(
                if (err == null) mapOf("ok" to true, "downloadState" to "ready")
                else mapOf("ok" to false, "errorCode" to "extract_failed", "error" to (err.message ?: "$err")),
            )
        }
    }

    fun pauseDownload(): Map<String, Any?> = statusMap()
    fun cancelDownload(): Map<String, Any?> = statusMap()

    fun deleteModel(callback: (Map<String, Any?>) -> Unit) {
        callback(mapOf("ok" to false, "errorCode" to "builtin", "error" to "Prefix Odin tertanam di aplikasi."))
    }

    fun loadLocalModel(callback: (Map<String, Any?>) -> Unit) {
        executor.execute {
            val err = runCatching { ensureExtracted() }.exceptionOrNull()
            if (err == null) extracted = true
            emitStatus()
            callback(
                if (err == null) mapOf("ok" to true)
                else mapOf("ok" to false, "errorCode" to "extract_failed", "error" to (err.message ?: "$err")),
            )
        }
    }

    fun unloadLocalModel(callback: (Map<String, Any?>) -> Unit) {
        callback(mapOf("ok" to true))
    }

    fun setBackgroundEnabled(enabled: Boolean): Map<String, Any?> =
        mapOf("ok" to true, "enabled" to true, "backgroundEnabled" to true)

    fun setBackgroundWork(workId: String?, active: Boolean, label: String?): Map<String, Any?> =
        mapOf("ok" to true)

    fun onTrimMemory(level: Int) = Unit

    fun detach() = Unit

    fun startRuntime(modelId: String?, callback: (Map<String, Any?>) -> Unit) {
        executor.execute {
            try {
                if (runtimeState == "running" && process?.let { isAlive(it) } == true && runtimePort > 0) {
                    callback(startOk(runtimePort, currentToken()))
                    return@execute
                }
                runtimeState = "starting"; lastError = null; emitStatus()
                ensureExtracted()
                val port = ServerSocket(0).use { it.localPort }
                val token = randomToken()
                val tokenFile = File(odinDir, "session-token").apply {
                    parentFile?.mkdirs()
                    writeText(token)
                    setReadable(false, false); setReadable(true, true)
                    setWritable(false, false); setWritable(true, true)
                }
                val proc = launchHermes(port, tokenFile)
                process = proc
                waitReady(proc, port, token)
                runtimePort = port
                runtimeState = "running"
                generation += 1
                emitStatus()
                callback(startOk(port, token))
            } catch (t: Throwable) {
                Log.e(TAG, "startRuntime gagal", t)
                runtimeState = "error"
                lastError = t.message ?: "$t"
                runCatching { process?.destroy() }
                process = null
                emitStatus()
                callback(
                    mapOf(
                        "ok" to false,
                        "errorCode" to "prefix_start_failed",
                        "error" to (lastError ?: "Prefix Odin gagal jalan."),
                    ),
                )
            }
        }
    }

    fun stopRuntime(callback: (Map<String, Any?>) -> Unit) {
        executor.execute {
            runtimeState = "stopping"; emitStatus()
            runCatching { process?.destroy() }
            process = null
            runtimePort = 0
            runtimeState = "stopped"
            generation += 1
            emitStatus()
            callback(mapOf("ok" to true))
        }
    }

    private fun startOk(port: Int, token: String): Map<String, Any?> = mapOf(
        "ok" to true,
        "port" to port,
        "token" to token,
        "modelId" to MODEL_ID,
        "nCtx" to 32768,
        "generation" to generation,
        "pythonCliReady" to true,
        "pythonCliError" to "",
    )

    private fun currentToken(): String =
        runCatching { File(odinDir, "session-token").readText().trim() }.getOrDefault("")

    private fun randomToken(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    // ---- ekstrak prefix ---------------------------------------------------

    @Synchronized
    private fun ensureExtracted() {
        val marker = File(odinDir, "prefix-extracted.txt")
        val stamp = assetStamp()
        if (marker.isFile && marker.readText().trim() == stamp &&
            File(prefixDir, "lib/hermes-agent/bin/hermes").isFile &&
            File(prefixDir, "bin/bash").isFile
        ) {
            extracted = true
            return
        }
        prefixDir.mkdirs(); odinDir.mkdirs(); hermesHome.mkdirs()
        extractZipAsset("odin-prefix/odin-bootstrap.zip", prefixDir)
        extractZipAsset("odin-prefix/odin-hermes.zip", prefixDir)
        copyAsset("odin-prefix/odin_launcher.py", File(odinDir, "odin_launcher.py"))
        copyAsset(
            "odin-prefix/ares_local_runtime/__init__.py",
            File(odinDir, "ares_local_runtime/__init__.py"),
        )
        copyAsset(
            "odin-prefix/ares_local_runtime/mobile_asgi.py",
            File(odinDir, "ares_local_runtime/mobile_asgi.py"),
        )
        // Wrapper hermes dipanggil lewat usr/bin/hermes juga (terminal tool).
        val binHermes = File(prefixDir, "bin/hermes")
        runCatching {
            if (binHermes.exists() || binHermes.isFile) binHermes.delete()
            Os.symlink("../lib/hermes-agent/bin/hermes", binHermes.absolutePath)
        }
        marker.writeText(stamp)
        extracted = true
    }

    private fun assetStamp(): String {
        val parts = listOf("odin-bootstrap.zip", "odin-hermes.zip", "odin_launcher.py").map { name ->
            val len = runCatching {
                context.assets.openFd("odin-prefix/$name").use { it.length }
            }.getOrDefault(-1L)
            "$name:$len"
        }
        return parts.joinToString("|")
    }

    private fun copyAsset(assetPath: String, dest: File) {
        dest.parentFile?.mkdirs()
        context.assets.open(assetPath).use { input ->
            FileOutputStream(dest).use { input.copyTo(it) }
        }
    }

    private fun extractZipAsset(assetPath: String, destRoot: File) {
        val symlinks = mutableListOf<Pair<String, String>>()
        context.assets.open(assetPath).use { raw ->
            ZipInputStream(raw.buffered()).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    val name = entry.name
                    when {
                        name == "SYMLINKS.txt" -> {
                            val text = zip.readBytes().toString(Charsets.UTF_8)
                            text.lineSequence().forEach { line ->
                                val idx = line.indexOf('←')
                                if (idx > 0) {
                                    symlinks += line.substring(0, idx) to
                                        line.substring(idx + 1).removePrefix("./")
                                }
                            }
                        }
                        entry.isDirectory -> File(destRoot, name).mkdirs()
                        else -> {
                            val dest = File(destRoot, name)
                            // Tolak path traversal dari aset.
                            require(dest.canonicalPath.startsWith(destRoot.canonicalPath)) {
                                "Entri zip di luar prefix: $name"
                            }
                            dest.parentFile?.mkdirs()
                            if (dest.exists()) dest.delete()
                            FileOutputStream(dest).use { zip.copyTo(it) }
                            // ZipInputStream tidak membuka external_attr; izin
                            // eksekusi dari pola path prefix (bin/libexec/.so).
                            if (isExecutablePath(name)) dest.setExecutable(true, false)
                            dest.setReadable(true, false)
                            dest.setWritable(true, true)
                        }
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
        }
        for ((target, linkPath) in symlinks) {
            val link = File(destRoot, linkPath)
            link.parentFile?.mkdirs()
            runCatching {
                if (link.exists() || isSymlink(link)) link.delete()
                Os.symlink(target, link.absolutePath)
            }
        }
    }

    private fun isExecutablePath(name: String): Boolean {
        val n = name.lowercase()
        return n.contains("/bin/") || n.startsWith("bin/") ||
            n.contains("/libexec/") || n.startsWith("libexec/") ||
            n.endsWith(".so") || n.contains(".so.")
    }

    private fun isAlive(proc: Process): Boolean =
        runCatching { proc.exitValue(); false }.getOrDefault(true)

    private fun isSymlink(file: File): Boolean =
        runCatching {
            file.canonicalFile != file.absoluteFile &&
                File(file.parentFile, file.name).canonicalPath != file.absolutePath
        }.getOrDefault(false)

    // ---- jalankan Hermes --------------------------------------------------

    private fun launchHermes(port: Int, tokenFile: File): Process {
        val hermesRoot = File(prefixDir, "lib/hermes-agent")
        val python = File(hermesRoot, "venv/bin/python")
        val app = File(hermesRoot, "app")
        val site = File(hermesRoot, "venv/lib/python3.14/site-packages")
        require(python.exists()) { "Python prefix tidak ditemukan: ${python.absolutePath}" }
        val tmpDir = File(context.cacheDir, "odin-tmp").apply { mkdirs() }
        val home = File(filesDir, "home").apply { mkdirs() }
        hermesHome.mkdirs()
        File(hermesHome, "workspace").mkdirs()

        val builder = ProcessBuilder(
            python.absolutePath,
            File(odinDir, "odin_launcher.py").absolutePath,
            "--home", hermesHome.absolutePath,
            "--port", port.toString(),
            "--token-file", tokenFile.absolutePath,
            "--tmp", tmpDir.absolutePath,
        )
        builder.directory(File(hermesHome, "workspace"))
        builder.redirectErrorStream(true)
        odinDir.mkdirs()
        builder.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile))
        val env = builder.environment()
        env["HOME"] = home.absolutePath
        env["PREFIX"] = prefixDir.absolutePath
        env["HERMES_HOME"] = hermesHome.absolutePath
        env["TMPDIR"] = tmpDir.absolutePath
        env["PATH"] = listOf(
            File(prefixDir, "bin").absolutePath,
            File(hermesRoot, "tools/node/data/data/odin.agent/files/usr/bin").absolutePath,
            File(hermesRoot, "tools/ffmpeg/data/data/odin.agent/files/usr/bin").absolutePath,
            "/system/bin",
        ).joinToString(":")
        env["LD_LIBRARY_PATH"] = listOf(
            File(prefixDir, "lib").absolutePath,
            File(hermesRoot, "runtime-libs/lib").absolutePath,
            File(hermesRoot, "tools/node/data/data/odin.agent/files/usr/lib").absolutePath,
            File(hermesRoot, "tools/ffmpeg/data/data/odin.agent/files/usr/lib").absolutePath,
        ).joinToString(":")
        env["PYTHONPATH"] = listOf(
            odinDir.absolutePath,
            app.absolutePath,
            site.absolutePath,
        ).joinToString(":")
        env["HERMES_SITE"] = site.absolutePath
        env["HERMES_PYTHON"] = python.absolutePath
        env["HERMES_PYTHON_SRC_ROOT"] = app.absolutePath
        env["HERMES_NODE"] =
            File(hermesRoot, "tools/node/data/data/odin.agent/files/usr/bin/node").absolutePath
        env["HERMES_RUNTIME_DIR"] = File(hermesRoot, "tools").absolutePath
        env["SHELL"] = File(prefixDir, "bin/bash").absolutePath
        env["LANG"] = "C.UTF-8"
        env.remove("PYTHONHOME")
        return builder.start()
    }

    private fun waitReady(proc: Process, port: Int, token: String) {
        // Probe HTTP readiness yang sama dengan Dart (satu kali, timeout 3 dtk
        // di sisi Dart): socket mendengarkan belum berarti lifespan uvicorn
        // dan spawn gateway selesai, jadi tunggu endpoint benar-benar 200.
        val deadline = System.currentTimeMillis() + 180_000
        while (System.currentTimeMillis() < deadline) {
            if (!isAlive(proc)) {
                val tail = runCatching {
                    logFile.readLines().takeLast(30).joinToString("\n")
                }.getOrDefault("")
                throw IllegalStateException("Hermes prefix berhenti sebelum siap. Log:\n$tail")
            }
            val ready = runCatching {
                val conn = java.net.URL("http://127.0.0.1:$port/api/local-runtime/ready")
                    .openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 2000
                conn.readTimeout = 5000
                conn.setRequestProperty("X-Hermes-Session-Token", token)
                val code = conn.responseCode
                val body = runCatching {
                    conn.inputStream.bufferedReader().readText()
                }.getOrDefault("")
                conn.disconnect()
                code == 200 && body.contains("\"status\"") && body.contains("ok")
            }.getOrDefault(false)
            if (ready) return
            Thread.sleep(1000)
        }
        throw IllegalStateException("Hermes prefix tidak siap dalam 180 detik (port $port).")
    }

    companion object {
        private const val TAG = "OdinPrefix"
        const val MODEL_ID = "odin-prefix"
    }
}
