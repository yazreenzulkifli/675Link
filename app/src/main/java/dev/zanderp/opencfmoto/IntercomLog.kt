package dev.zanderp.opencfmoto

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * Intercom event log: logcat tag "Intercom", an in-memory ring shown on the Intercom screen
 * (with a Copy button), and a file at <app files>/intercom.log (pull with
 * `adb exec-out run-as dev.zanderp.opencfmoto.bike675 cat files/intercom.log`).
 */
object IntercomLog {
    private const val TAG = "Intercom"
    private const val MAX_LINES = 400
    private const val MAX_FILE = 512 * 1024L
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val lines = ArrayDeque<String>()
    private var file: File? = null
    @Volatile var onLine: ((String) -> Unit)? = null

    fun init(ctx: Context) {
        if (file != null) return
        file = File(ctx.applicationContext.filesDir, "intercom.log").also {
            if (it.length() > MAX_FILE) it.writeText("")
        }
    }

    @Synchronized
    fun log(msg: String) {
        val line = "${fmt.format(Date())} $msg"
        Log.i(TAG, msg)
        if (lines.size >= MAX_LINES) lines.removeFirst()
        lines.addLast(line)
        runCatching { file?.appendText(line + "\n") }
        onLine?.invoke(line)
    }

    /** Wipes the on-screen log and the log file (used by the Clear log button). */
    @Synchronized
    fun clear() {
        lines.clear()
        runCatching { file?.writeText("") }
    }

    @Synchronized
    fun dump(): String = lines.joinToString("\n")
}
