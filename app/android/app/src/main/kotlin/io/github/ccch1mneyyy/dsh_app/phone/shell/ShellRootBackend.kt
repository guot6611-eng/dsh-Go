package io.github.ccch1mneyyy.dsh_app.phone.shell

import android.content.Context
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * [妲己血脉] Root backend: same ShellHost over `su -c app_process` stdio.
 * Launch mirrors ShellAdbBackend but rides on a local su binary; uid 0 is
 * validated by ShellProtocol.validUid("root", ...).
 */
internal class ShellRootBackend(private val context: Context, private val onChanged: () -> Unit) {
    private val guard = Object()
    private var generation = 0L
    private var busy = false
    private var cleanup = false
    @Volatile private var channel: ShellLink? = null
    @Volatile private var available: Boolean? = null

    fun status(): Map<String, Any?> = mapOf(
        "available" to (available ?: probe()),
        "connected" to (channel?.alive() == true),
    )

    /** Cheap probe: `su -c id -u` must print 0. Cached until it fails. */
    private fun probe(): Boolean {
        val result = runCatching {
            val process = ProcessBuilder("su", "-c", "id -u")
                .redirectErrorStream(false)
                .start()
            val finished = process.waitFor(6, TimeUnit.SECONDS)
            if (!finished) { process.destroyForcibly(); return false }
            val text = process.inputStream.bufferedReader().readText().trim()
            text == "0"
        }.getOrDefault(false)
        available = result
        return result
    }

    fun connect(wanted: () -> Boolean): ShellConnection {
        channel?.takeIf { it.alive() && wanted() }?.let { return ShellConnection(it) }
        val ticket = begin() ?: return ShellConnection(errorCode = "busy")
        var candidate: ShellLink? = null
        var published = false
        return try {
            if (!probe()) return ShellConnection(errorCode = "rootUnavailable")
            if (!valid(ticket) || !wanted()) return ShellConnection(errorCode = "cancelled")
            channel?.close(); channel = null
            val info = context.applicationInfo
            val classpath = (listOf(info.sourceDir) + info.splitSourceDirs.orEmpty()).joinToString(":")
            require(classpath.isNotBlank() && '\u0000' !in classpath)
            val quoted = "'" + classpath.replace("'", "'\\''") + "'"
            val cmdline = "CLASSPATH=$quoted exec /system/bin/app_process /system/bin " +
                AndroidShellMain::class.java.name
            val process = ProcessBuilder("su", "-c", cmdline)
                .redirectErrorStream(false)
                .start()
            candidate = ShellLink.root(process)
            if (!candidate.probe()) return ShellConnection(errorCode = "identityChanged")
            synchronized(guard) {
                if (!valid(ticket) || !wanted()) return ShellConnection(errorCode = "cancelled")
                channel = candidate
                published = true
            }
            ShellConnection(candidate)
        } catch (_: Exception) {
            ShellConnection(errorCode = "connectFailed")
        } finally {
            if (!published) candidate?.close()
            finish(ticket); onChanged()
        }
    }

    private fun begin(): Long? = synchronized(guard) {
        if (busy) null else { busy = true; generation }
    }
    private fun valid(ticket: Long): Boolean = synchronized(guard) { generation == ticket && !cleanup }
    private fun finish(ticket: Long) {
        synchronized(guard) {
            if (generation == ticket && !cleanup) { busy = false; guard.notifyAll(); return }
        }
        synchronized(guard) { busy = false; cleanup = false; guard.notifyAll() }
    }

    fun disconnect() {
        val shouldJoin = synchronized(guard) {
            ++generation; cleanup = true
            channel?.close(); channel = null
            guard.notifyAll()
            if (busy) false else { busy = true; true }
        }
        if (shouldJoin) synchronized(guard) { busy = false; cleanup = false; guard.notifyAll() }
        onChanged()
    }
}
