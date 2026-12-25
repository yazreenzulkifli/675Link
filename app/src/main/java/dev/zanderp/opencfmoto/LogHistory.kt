package dev.zanderp.opencfmoto

import android.content.Context
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Durable log history. Every [LogBus] line is also appended to a file under `filesDir/log_history/`
 * (not the cache, which Android may clear), so earlier sessions survive app restarts, updates and
 * Clear Logs. Files only go away when the total passes [MAX_TOTAL_BYTES] (oldest first), when the app
 * is uninstalled, or when its storage is cleared.
 */
object LogHistory {
    private const val DIR = "log_history"
    private const val MAX_FILE_BYTES = 2L * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 40L * 1024 * 1024

    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "log-history").apply { isDaemon = true } }
    private val nameFmt = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US)
    private val headFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    private var dir: File? = null
    private var writer: BufferedWriter? = null
    private var written = 0L

    fun init(ctx: Context) {
        val d = File(ctx.applicationContext.filesDir, DIR)
        exec.execute {
            try {
                d.mkdirs()
                dir = d
                openNew()
                prune()
            } catch (_: Exception) {
            }
        }
    }

    /** Called by [LogBus.log] for each already-redacted, timestamped line. */
    fun append(line: String) {
        exec.execute {
            try {
                if (dir == null) return@execute
                if (writer == null || written > MAX_FILE_BYTES) {
                    openNew()
                    prune()
                }
                val w = writer ?: return@execute
                w.write(line)
                w.write("\n")
                w.flush()
                written += line.length + 1
            } catch (_: Exception) {
            }
        }
    }

    private fun openNew() {
        try { writer?.close() } catch (_: Exception) {}
        val d = dir ?: return
        val now = Date()
        val f = File(d, "log-${nameFmt.format(now)}.log")
        writer = BufferedWriter(OutputStreamWriter(FileOutputStream(f, true), Charsets.UTF_8))
        written = 0L
        val head = "=== log file started ${headFmt.format(now)} (v${BuildConfig.VERSION_NAME}) ==="
        writer?.write(head + "\n")
        writer?.flush()
        written += head.length + 1
    }

    private fun prune() {
        val files = files()
        var total = files.sumOf { it.length() }
        for (f in files) {            // oldest first
            if (total <= MAX_TOTAL_BYTES) break
            if (f == files.last()) break
            total -= f.length()
            try { f.delete() } catch (_: Exception) {}
        }
    }

    /** History files, oldest first. */
    fun files(): List<File> =
        dir?.listFiles { f -> f.name.endsWith(".log") }?.sortedBy { it.name } ?: emptyList()

    /** Every saved session joined oldest to newest; keeps only the newest [maxBytes] when larger. */
    fun combined(maxBytes: Long = 6L * 1024 * 1024): String {
        val out = StringBuilder()
        for (f in files().asReversed()) {          // newest first until the budget is used
            val body = try { f.readText() } catch (_: Exception) { continue }
            out.insert(0, body)
            if (out.length > maxBytes) { out.delete(0, out.length - maxBytes.toInt()); break }
        }
        return out.toString()
    }
}
