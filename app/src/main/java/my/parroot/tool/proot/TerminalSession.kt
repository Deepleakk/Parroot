package my.parroot.tool.proot

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import my.parroot.tool.service.ParrootService
import java.io.ByteArrayOutputStream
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
 * There is one process-wide session ([get]) so that destroying and recreating
 * the activity (leaving the app briefly, rotation, low-memory recreation) does
 * not kill the shell. The session keeps a bounded raw output history; a newly
 * created WebView attaches and replays it before receiving live output.
 *
 * Output is coalesced and delivered to [Listener.onOutput] as base64 chunks on
 * the main thread. Coalescing used to be per 8 KB read, which flooded the
 * WebView bridge on commands like `apt update`; now at most one chunk is
 * flushed per frame.
 */
class TerminalSession private constructor(context: Context) {

    interface Listener {
        fun onOutput(base64: String)
        fun onExit(exitCode: Int)
        fun onError(message: String)
    }

    data class SessionInfo(
        val number: Int,
        val cols: Int,
        val rows: Int,
        val startedAt: Long,
        val rootfsPath: String
    )

    private val appContext = context.applicationContext
    private val runner = ProotRunner(appContext)
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()

    @Volatile
    private var process: Process? = null

    @Volatile
    private var generation = 0

    @Volatile
    private var listener: Listener? = null

    @Volatile
    var sessionNumber: Int = 0
        private set

    @Volatile
    var startedAt: Long = 0
        private set

    @Volatile
    var lastCols: Int = 80
        private set

    @Volatile
    var lastRows: Int = 24
        private set

    @Volatile
    var rootfsPath: String = ""
        private set

    private val pending = ByteArrayOutputStream()
    private var flushScheduled = false

    // Bounded raw terminal history, replayed when a new activity attaches.
    private val history = ArrayDeque<ByteArray>()
    private var historyBytes = 0

    val isRunning: Boolean
        get() = process?.isAlive == true

    fun currentInfo(): SessionInfo? {
        if (!isRunning) return null
        return SessionInfo(sessionNumber, lastCols, lastRows, startedAt, rootfsPath)
    }

    private val flushRunnable = Runnable {
        var bytes: ByteArray? = null
        var target: Listener? = null
        var gen = 0
        synchronized(lock) {
            flushScheduled = false
            if (pending.size() > 0) {
                bytes = pending.toByteArray()
                pending.reset()
                target = listener
                gen = generation
            }
        }
        val data = bytes
        val sink = target
        if (data != null && data.isNotEmpty() && sink != null && gen == generation) {
            sink.onOutput(Base64.encodeToString(data, Base64.NO_WRAP))
        }
    }

    /**
     * Attaches a newly created UI to the running session and replays the
     * retained output history in order. Returns false when nothing is running.
     */
    fun attach(listener: Listener): Boolean {
        var snapshot: ByteArray? = null
        var gen = 0
        synchronized(lock) {
            if (!isRunning) return false
            this.listener = listener
            gen = generation
            snapshot = snapshotHistoryLocked()
            // Anything still waiting in pending is already in history; drop it
            // so the live flush cannot duplicate bytes after the replay.
            pending.reset()
            flushScheduled = false
        }
        val data = snapshot
        if (data != null && data.isNotEmpty() && gen == generation) {
            var offset = 0
            while (offset < data.size) {
                val end = minOf(offset + REPLAY_CHUNK_BYTES, data.size)
                val part = data.copyOfRange(offset, end)
                listener.onOutput(Base64.encodeToString(part, Base64.NO_WRAP))
                offset = end
            }
        }
        return true
    }

    /** Drops the UI listener without touching the running shell. */
    fun detach(listener: Listener) {
        synchronized(lock) {
            if (this.listener === listener) this.listener = null
        }
    }

    /**
     * Starts a fresh interactive session. Returns true once the proot process
     * is running; failures are still reported through [Listener.onError].
     */
    fun start(rootfsDir: File, cols: Int, rows: Int, listener: Listener): Boolean {
        stopInternal()

        val gen = synchronized(lock) {
            val next = ++generation
            history.clear()
            historyBytes = 0
            pending.reset()
            flushScheduled = false
            this.listener = listener
            sessionNumber++
            startedAt = System.currentTimeMillis()
            lastCols = cols
            lastRows = rows
            rootfsPath = rootfsDir.absolutePath
            process = null
            next
        }

        val sizeFile = File(rootfsDir, SIZE_FILE_REL)
        val guestScript = File(rootfsDir, GUEST_SCRIPT_REL)
        try {
            sizeFile.parentFile?.mkdirs()
            writeSizeFile(sizeFile, cols, rows)
            guestScript.parentFile?.mkdirs()
            appContext.assets.open("parroot-session.sh").use { input ->
                guestScript.outputStream().use { output -> input.copyTo(output) }
            }
            guestScript.setReadable(true, false)
        } catch (e: IOException) {
            notifyError(listener, gen, "Cannot stage guest session script: ${e.message}")
            return false
        }

        val proc = try {
            runner.startProcess(rootfsDir, "/bin/sh", GUEST_SCRIPT_PATH)
        } catch (e: IOException) {
            notifyError(listener, gen, e.message ?: "Failed to start proot")
            return false
        }
        process = proc
        // The session count in the foreground notification went from 0 to 1.
        ParrootService.refresh(appContext)

        Thread({
            val buffer = ByteArray(8192)
            try {
                proc.inputStream.use { input ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (n == 0) continue
                        val chunk = buffer.copyOf(n)
                        var stale = false
                        synchronized(lock) {
                            if (gen != generation) {
                                stale = true
                            } else {
                                appendHistoryLocked(chunk)
                                pending.write(chunk)
                                if (!flushScheduled) {
                                    flushScheduled = true
                                    main.postDelayed(flushRunnable, FLUSH_DELAY_MS)
                                }
                            }
                        }
                        if (stale) break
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
            var target: Listener? = null
            synchronized(lock) {
                if (gen == generation) {
                    process = null
                    target = this@TerminalSession.listener
                    this@TerminalSession.listener = null
                    pending.reset()
                    flushScheduled = false
                }
            }
            if (target != null) {
                main.post {
                    if (gen == generation) target?.onExit(code)
                }
                // The foreground service only exists for the session; when
                // the shell exits naturally it must not linger.
                ParrootService.stop(appContext)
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
        lastCols = cols
        lastRows = rows
        try {
            writeSizeFile(File(rootfsDir, SIZE_FILE_REL), cols, rows)
        } catch (e: IOException) {
            // Non-fatal: the session keeps its previous size.
        }
    }

    fun stop() {
        stopInternal()
    }

    private fun stopInternal() {
        val proc: Process?
        synchronized(lock) {
            generation++
            proc = process
            process = null
            listener = null
            pending.reset()
            flushScheduled = false
            history.clear()
            historyBytes = 0
        }
        if (proc == null) return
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

    private fun appendHistoryLocked(chunk: ByteArray) {
        history.addLast(chunk)
        historyBytes += chunk.size
        while (historyBytes > MAX_HISTORY_BYTES && history.size > 1) {
            val old = history.removeFirst()
            historyBytes -= old.size
        }
    }

    private fun snapshotHistoryLocked(): ByteArray {
        val out = ByteArrayOutputStream(historyBytes)
        for (chunk in history) out.write(chunk)
        return out.toByteArray()
    }

    private fun notifyError(listener: Listener, gen: Int, message: String) {
        main.post {
            synchronized(lock) {
                if (gen == generation) listener.onError(message)
            }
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

    companion object {
        /** Host path inside the rootfs; guest path is /tmp/.parroot-term-size. */
        const val SIZE_FILE_REL = "tmp/.parroot-term-size"
        /** Host path inside the rootfs; guest path is /root/.parroot-session.sh. */
        const val GUEST_SCRIPT_REL = "root/.parroot-session.sh"
        private const val GUEST_SCRIPT_PATH = "/root/.parroot-session.sh"

        private const val FLUSH_DELAY_MS = 16L
        private const val REPLAY_CHUNK_BYTES = 32 * 1024
        private const val MAX_HISTORY_BYTES = 1024 * 1024

        /** The single process-wide interactive session. */
        @Volatile
        private var instance: TerminalSession? = null

        fun get(context: Context): TerminalSession {
            return instance ?: synchronized(this) {
                instance ?: TerminalSession(context).also { instance = it }
            }
        }

        /** Number of live terminal sessions (0 or 1). */
        fun runningCount(): Int = if (instance?.isRunning == true) 1 else 0

        /**
         * Set by MainActivity so that a stop request coming from outside the
         * activity (the notification's Stop action) also updates the UI.
         */
        @Volatile
        var externalStopHandler: ((TerminalSession) -> Unit)? = null

        /** Stops whichever interactive session is running. */
        fun stopActive() {
            val session = instance?.takeIf { it.isRunning } ?: return
            val handler = externalStopHandler
            if (handler != null) handler(session) else session.stop()
        }
    }
}
