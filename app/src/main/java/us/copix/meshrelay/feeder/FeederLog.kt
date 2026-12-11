package us.copix.meshrelay.feeder

import android.content.Context
import android.util.Log
import java.io.File
import java.util.ArrayDeque

/**
 * Last USB and crash lines, kept on disk so a stick that kills the process
 * can still be read from the console after the app starts again.
 */
object FeederLog {
    data class Line(
        val at: Long,
        val level: String,
        val source: String,
        val message: String,
        val hint: String,
    )

    private const val TAG = "FeederLog"
    private const val LIMIT = 40
    private val lock = Any()
    private val lines = ArrayDeque<Line>()
    private var file: File? = null

    fun install(context: Context) {
        file = File(context.applicationContext.filesDir, "feeder-log.txt")
        load()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            record("crash", thread.name, error.toString(), hintFor(error))
            val usbReader = thread.name.startsWith("rtl-") || thread.name.startsWith("airspy-")
            if (usbReader) {
                Log.e(TAG, "USB reader ${thread.name} crashed", error)
            } else {
                previous?.uncaughtException(thread, error)
            }
        }
    }

    fun record(level: String, source: String, message: String, hint: String = hintFor(message)) {
        val line = Line(System.currentTimeMillis(), level, source, message.take(400), hint)
        synchronized(lock) {
            lines.addLast(line)
            while (lines.size > LIMIT) lines.removeFirst()
            write()
        }
        Log.w(TAG, "$source: $message — $hint")
    }

    fun lines(): List<Line> = synchronized(lock) { lines.toList() }

    fun hintFor(error: Throwable): String = hintFor(error.toString() + " " + (error.message ?: ""))

    fun hintFor(text: String): String {
        val s = text.lowercase()
        return when {
            "permission" in s || "securityexception" in s ->
                "Tap Allow on the USB prompt. If it does not appear, unplug the new stick and plug it back in. On an Atlas phone, USB host must be Allowed for this app."
            "open" in s || "busy" in s || "claimed" in s ->
                "The phone could not open that stick. A third stick needs a powered USB hub. Unplug it, wait two seconds, plug it into the hub, and tap Allow."
            "outofmemory" in s || "allocate" in s ->
                "The phone ran out of memory opening another stick. Unplug one SDR and start the app again."
            "queue" in s || "requestwait" in s || "usb" in s ->
                "The USB host dropped a stick while it was streaming. Use a powered hub and a short cable. Unplug the stick that was just added, then plug it back in."
            else ->
                "Unplug the stick that was just added and start the app again. If it crashes only with three sticks, use a powered USB hub."
        }
    }

    private fun load() {
        val f = file ?: return
        if (!f.exists()) return
        f.readLines().takeLast(LIMIT).forEach { raw ->
            val parts = raw.split("\t", limit = 5)
            if (parts.size < 5) return@forEach
            lines.addLast(
                Line(
                    at = parts[0].toLongOrNull() ?: 0L,
                    level = parts[1],
                    source = parts[2],
                    message = parts[3],
                    hint = parts[4],
                )
            )
        }
    }

    private fun write() {
        val f = file ?: return
        try {
            f.writeText(lines.joinToString("\n") { "${it.at}\t${it.level}\t${it.source}\t${it.message}\t${it.hint}" })
        } catch (e: Exception) {
            Log.w(TAG, "log write failed", e)
        }
    }
}
