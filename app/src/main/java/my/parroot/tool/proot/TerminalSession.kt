package my.parroot.tool.proot

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import java.io.File
import java.io.IOException

/**
 * A long-lived interactive proot session wired to a terminal emulator.
 *
 * The guest side is `/root/.parroot-session.sh` (staged from assets): it runs
 * bash under util-linux `script`, which allocates a real PTY. Terminal size
 * changes from the UI are written to `rootfs/tmp/.parroot-term-size`; the
 * guest watcher applies them with `stty -F` so readline/vim/top get real
 * SIGWINCH updates.
 *
 * Output is delivered to [Listener.onOutput] as raw base64 chunks on the main
 * thread (the WebView bridge must be called on the UI thread).
 */
class TerminalSession(private val context: Context) {

    interface Listener {
        fun onOutput(base64: String)
        fun onExit(exitCode: Int)
        fun onError(message: String)
    }

    private val runner = ProotRunner(context)
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var process: Process? = null

    @Volatile
    private var generation = 0

    val isRunning: Boolean
        get() = process?.isAlive == true

    /**
     * Starts the interactive session. Returns true once the proot process is
     * running; failures are still reported through [Listener.onError].
     */
    fun start(rootfsDir: File, cols: Int, rows: Int, listener: Listener): Boolean {
        stop()
        val gen = ++generation

        val sizeFile = File(rootfsDir, SIZE_FILE_REL)
        val guestScript = File(rootfsDir, GUEST_SCRIPT_REL)
        try {
            sizeFile.parentFile?.mkdirs()
            writeSizeFile(sizeFile, cols, rows)
            guestScript.parentFile?.mkdirs()
            context.assets.open("parroot-session.sh").use { input ->
                guestScript.outputStream().use { output -> input.copyTo(output) }
            }
            guestScript.setReadable(true, false)
        } catch (e: IOException) {
            dispatch(listener, gen) {
                it.onError("Cannot stage guest session script: ${e.message}")
            }
            return false
        }

        val proc = try {
            runner.startProcess(rootfsDir, "/bin/sh", GUEST_SCRIPT_PATH)
        } catch (e: IOException) {
            dispatch(listener, gen) { it.onError(e.message ?: "Failed to start proot") }
            return false
        }
        process = proc
        active = this

        Thread({
            val buffer = ByteArray(8192)
            try {
                proc.inputStream.use { input ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (n == 0) continue
                        val b64 = Base64.encodeToString(buffer, 0, n, Base64.NO_WRAP)
                        dispatch(listener, gen) { it.onOutput(b64) }
                    }
                }
            } catch (e: IOException) {
                // Stream closed by stop().
            }
            val code = try {
                proc.waitFor()
            } catch (e: InterruptedException) {
                -1
            }
            if (gen == generation) {
                process = null
                dispatch(listener, gen) { it.onExit(code) }
            }
        }, "parroot-terminal-io").start()
        return true
    }

    /** Sends raw bytes (keystrokes, key sequences) to the guest PTY. */
    fun write(data: ByteArray) {
        val proc = process ?: return
        try {
            proc.outputStream.write(data)
            proc.outputStream.flush()
        } catch (e: IOException) {
            // Session already ended; the reader thread reports the exit.
        }
    }

    fun writeString(text: String) {
        write(text.toByteArray(Charsets.UTF_8))
    }

    /** Propagates a terminal size change to the guest watcher. */
    fun resize(rootfsDir: File, cols: Int, rows: Int) {
        try {
            writeSizeFile(File(rootfsDir, SIZE_FILE_REL), cols, rows)
        } catch (e: IOException) {
            // Non-fatal: the session keeps its previous size.
        }
    }

    fun stop() {
        generation++
        if (active === this) active = null
        val proc = process ?: return
        process = null
        try {
            proc.outputStream.close()
        } catch (e: IOException) {
            // already closed
        }
        proc.destroy()
        try {
            proc.waitFor()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun writeSizeFile(file: File, cols: Int, rows: Int) {
        val content = "rows $rows cols $cols\n"
        val tmp = File(file.parentFile, ".parroot-term-size.tmp")
        tmp.writeText(content)
        if (!tmp.renameTo(file)) {
            file.writeText(content)
            tmp.delete()
        }
    }

    private fun dispatch(listener: Listener, gen: Int, block: (Listener) -> Unit) {
        main.post {
            if (gen == generation) block(listener)
        }
    }

    companion object {
        /** Host path inside the rootfs; guest path is /tmp/.parroot-term-size. */
        const val SIZE_FILE_REL = "tmp/.parroot-term-size"
        /** Host path inside the rootfs; guest path is /root/.parroot-session.sh. */
        const val GUEST_SCRIPT_REL = "root/.parroot-session.sh"
        private const val GUEST_SCRIPT_PATH = "/root/.parroot-session.sh"

        /** The interactive session currently running in this process, if any. */
        @Volatile
        private var active: TerminalSession? = null

        /**
         * Set by MainActivity so that a stop request coming from outside the
         * activity (the notification's Stop action) also updates the UI.
         */
        @Volatile
        var externalStopHandler: ((TerminalSession) -> Unit)? = null

        /** Stops whichever interactive session is running. */
        fun stopActive() {
            val session = active ?: return
            val handler = externalStopHandler
            if (handler != null) handler(session) else session.stop()
        }
    }
}
