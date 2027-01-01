package dev.panxo.snap

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.os.Build
import android.os.Process
import android.util.AtomicFile
import dev.panxo.snap.core.CrashLogPolicy
import java.io.File
import java.io.FileOutputStream
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.text.SimpleDateFormat

/** Local-only, bounded crash evidence. Never sends anything over the network. */
internal object CrashRecorder {
    private lateinit var app: Application
    private val lock = Any()
    private val events = ArrayDeque<String>()
    private var previousEvents = ""
    private var exitEvidence: String? = null
    private var nativeExit: ApplicationExitInfo? = null
    private const val MAX_NATIVE_TOMBSTONE_BYTES = 4 * 1024 * 1024
    private const val MAX_EVENTS = 24

    fun install(application: Application) {
        app = application
        val journal = AtomicFile(File(app.filesDir, "snap_stages.txt"))
        previousEvents = runCatching {
            journal.openRead().bufferedReader().use { it.readText().take(6000) }
        }.getOrDefault("")
        val prefs = app.getSharedPreferences("snap_diagnostics_state", 0)
        val previousBoot = prefs.getLong("last_boot_ms", 0)
        val lastReviewedExit = prefs.getLong("last_reviewed_exit_ms", 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && previousBoot != 0L) {
            exitEvidence = runCatching {
                val manager = app.getSystemService(ActivityManager::class.java)
                val exit = manager.getHistoricalProcessExitReasons(app.packageName, 0, 10)
                    .filter {
                        it.timestamp >= previousBoot &&
                        it.timestamp > lastReviewedExit &&
                        (it.reason == ApplicationExitInfo.REASON_CRASH ||
                         it.reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
                         it.reason == ApplicationExitInfo.REASON_ANR)
                    }
                    .maxByOrNull { it.timestamp }
                exit?.let {
                    // Only Android-defined reason and timestamp; no raw native
                    // tombstone or untrusted process description is copied.
                    val reason = when (it.reason) {
                        ApplicationExitInfo.REASON_CRASH -> "JAVA_CRASH"
                        ApplicationExitInfo.REASON_CRASH_NATIVE -> "NATIVE_CRASH"
                        ApplicationExitInfo.REASON_ANR -> "APPLICATION_NOT_RESPONDING"
                        else -> "UNKNOWN"
                    }
                    if (it.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) nativeExit = it
                    "Previous Android process exit: $reason at ${date(it.timestamp)} (signal/status ${it.status})"
                }
            }.getOrNull()
        }
        prefs.edit().putLong("last_boot_ms", System.currentTimeMillis()).commit()
        if (Build.VERSION.SDK_INT >= 31) {
            nativeExit?.let { priorExit ->
                // A native tombstone is a binary protobuf and may include private
                // paths. Save locally only; users explicitly choose any export.
                Thread {
                    try {
                        priorExit.traceInputStream?.use { input ->
                            val bytes = java.io.ByteArrayOutputStream()
                            val chunk = ByteArray(16 * 1024)
                            while (true) {
                                val n = input.read(chunk)
                                if (n < 0) break
                                if (bytes.size() + n > MAX_NATIVE_TOMBSTONE_BYTES) return@use
                                bytes.write(chunk, 0, n)
                            }
                            if (bytes.size() > 0) {
                                safeWriteBytes(
                                    AtomicFile(File(app.filesDir, "snap_native_tombstone.pb")),
                                    bytes.toByteArray(),
                                )
                            }
                        }
                    } catch (_: Exception) { /* Trace can be unavailable on some systems. */ }
                }.start()
            }
        }
        val original = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val file = AtomicFile(File(app.filesDir, "snap_java_crash.txt"))
                val report = "Crash at ${date(System.currentTimeMillis())}\n" +
                    "Thread: ${if (thread == android.os.Looper.getMainLooper().thread) "MAIN" else "BACKGROUND"}\n" +
                    CrashLogPolicy.throwableSummary(throwable) + "\n" +
                    "Recent player events:\n" + synchronized(lock) { events.joinToString("\n") }
                safeWrite(file, report.take(6000))
            } catch (_: Throwable) { /* Do not prevent Android's own crash handler. */ }
            if (original != null) original.uncaughtException(thread, throwable)
            else {
                Process.killProcess(Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
        mark("APP_BOOT")
    }

    fun mark(code: String) {
        if (!::app.isInitialized) return
        val event = runCatching { CrashLogPolicy.stage(code) }.getOrNull() ?: return
        synchronized(lock) {
            events.addLast("${date(System.currentTimeMillis())} $event")
            while (events.size > MAX_EVENTS) events.removeFirst()
            safeWrite(
                AtomicFile(File(app.filesDir, "snap_stages.txt")),
                events.joinToString("\n"),
            )
        }
    }

    fun hasCrashEvidence(): Boolean {
        if (!::app.isInitialized) return false
        return File(app.filesDir, "snap_java_crash.txt").isFile || exitEvidence != null
    }

    fun report(): String {
        val javaRecord = runCatching {
            File(app.filesDir, "snap_java_crash.txt").takeIf { it.isFile }
                ?.readText()?.take(6000)
        }.getOrNull()
        return buildString {
            appendLine("SNAP local crash diagnostics")
            appendLine("Version: ${BuildConfig.VERSION_NAME}")
            appendLine("Android API: ${Build.VERSION.SDK_INT}")
            appendLine("CPU ABI: ${Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"}")
            appendLine("No account credentials, torrent hashes, filenames, or viewing history are collected.")
            appendLine()
            appendLine(exitEvidence ?: "No recent OS-reported crash / ANR found.")
            if (nativeTraceAvailable()) appendLine(
                "Native tombstone saved privately. Export only if you choose to share it.",
            )
            if (!javaRecord.isNullOrBlank()) {
                appendLine()
                appendLine("Java crash:")
                appendLine(javaRecord)
            }
            appendLine()
            appendLine("Events from prior process:")
            appendLine(previousEvents.ifBlank { "(none)" })
            appendLine()
            appendLine("Events from current process:")
            appendLine(synchronized(lock) { events.joinToString("\n") }.ifBlank { "(none)" })
            appendLine()
            append("Native crashes may need Android bugreport / adb logcat for a full native backtrace.")
        }.take(12000)
    }

    fun nativeTraceAvailable(): Boolean =
        ::app.isInitialized && File(app.filesDir, "snap_native_tombstone.pb").isFile

    /** Only after a user explicitly picks an export destination. */
    fun exportNativeTrace(uri: android.net.Uri): Boolean = runCatching {
        val trace = File(app.filesDir, "snap_native_tombstone.pb")
        require(trace.isFile && trace.length() in 1L..MAX_NATIVE_TOMBSTONE_BYTES.toLong())
        app.contentResolver.openOutputStream(uri, "w")?.use { output ->
            trace.inputStream().use { input -> input.copyTo(output) }
        } ?: error("Cannot open selected output file")
        true
    }.getOrDefault(false)

    fun acknowledge() {
        File(app.filesDir, "snap_java_crash.txt").delete()
        File(app.filesDir, "snap_native_tombstone.pb").delete()
        val marker = runCatching {
            val manager = app.getSystemService(ActivityManager::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                manager.getHistoricalProcessExitReasons(app.packageName, 0, 10)
                    .maxOfOrNull { it.timestamp }
            } else null
        }.getOrNull()
        if (marker != null) {
            app.getSharedPreferences("snap_diagnostics_state", 0).edit()
                .putLong("last_reviewed_exit_ms", marker).apply()
        }
        exitEvidence = null
    }

    private fun safeWrite(file: AtomicFile, content: String) =
        safeWriteBytes(file, content.toByteArray(Charsets.UTF_8))

    private fun safeWriteBytes(file: AtomicFile, bytes: ByteArray) {
        var output: FileOutputStream? = null
        try {
            output = file.startWrite()
            output.write(bytes)
            file.finishWrite(output)
        } catch (_: Throwable) {
            if (output != null) runCatching { file.failWrite(output) }
        }
    }

    private fun date(time: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(time))
}

class SnapApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashRecorder.install(this)
    }
}
