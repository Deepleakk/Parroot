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
 * One long-lived interactive proot session wired to a terminal emulator.
 *
 * The guest side is `/root/.parroot-session.sh` (staged from assets): it runs
 * bash under util-linux `script`, which allocates a real PTY. Terminal size
 * changes from the UI are written to a per-session file in `rootfs/tmp/`; the
 * guest watcher applies them with `stty -F` so readline/vim/top get real
 * SIGWINCH updates.
 *
 * The companion object owns the process-wide session list and the active
 * session, so several shells can run at once while destroying and recreating
 * the activity (leaving the app briefly, low-memory recreation) never kills
 * them. Each shell keeps a bounded raw output history; a newly attached UI
 * replays it before receiving live output.
 *
 * Output is coalesced and delivered to [Listener.onOutput] as base64 chunks on
 * the main thread. Coalescing used to be per 8 KB read, which flooded the
 * WebView bridge on commands like `apt update`; now at most one chunk is
 * flushed per frame.
 */
class TerminalSession private constructor(
    context: Context,
    val number: Int,
    val isXdis: Boolean
) {

    interface Listener {
        fun onOutput(base64: String)
        fun onExit(exitCode: Int)
        fun onError(message: String)
    }

    data class SessionInfo(
        val number: Int,
        val name: String,
        val cols: Int,
        val rows: Int,
        val startedAt: Long,
        val rootfsPath: String,
        val isXdis: Boolean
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

    @Volatile
    var name: String = "Session $number"

    fun rename(newName: String) {
        val clean = newName.trim().replace('\n', ' ').take(40)
        if (clean.isNotEmpty()) name = clean
    }

    private val pending = ByteArrayOutputStream()
    private var flushScheduled = false

    // Bounded raw terminal history, replayed when a UI attaches.
    private val history = ArrayDeque<ByteArray>()
    private var historyBytes = 0

    val isRunning: Boolean
        get() = process?.isAlive == true

    fun currentInfo(): SessionInfo? {
        if (!isRunning) return null
        return SessionInfo(number, name, lastCols, lastRows, startedAt, rootfsPath, isXdis)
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
     * Attaches a newly created UI to this running session and replays the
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

    /** True when [listener] is already receiving this session's output. */
    fun hasListener(listener: Listener): Boolean = synchronized(lock) {
        this.listener === listener
    }

    /** Attaches and replays history unless [listener] is already attached. */
    fun attachIfNeeded(listener: Listener): Boolean {
        synchronized(lock) {
            if (!isRunning) return false
            if (this.listener === listener) return true
        }
        return attach(listener)
    }

    /**
     * Starts the proot process for this session. Returns true once the proot
     * process is running; failures are reported through [Listener.onError].
     */
    fun start(
        rootfsDir: File,
        cols: Int,
        rows: Int,
        listener: Listener,
        xdisMode: Boolean = false
    ): Boolean {
        val gen = synchronized(lock) {
            val next = ++generation
            history.clear()
            historyBytes = 0
            pending.reset()
            flushScheduled = false
            this.listener = listener
            startedAt = System.currentTimeMillis()
            lastCols = cols
            lastRows = rows
            rootfsPath = rootfsDir.absolutePath
            process = null
            next
        }

        val proc = try {
            if (xdisMode) {
                stageGuestScript(rootfsDir, "parroot-xdis.sh", XDIS_SCRIPT_REL)
                runner.startProcess(rootfsDir, "/bin/sh", XDIS_SCRIPT_PATH)
            } else {
                val sizeFile = sizeFileFor(rootfsDir)
                sizeFile.parentFile?.mkdirs()
                writeSizeFile(sizeFile, cols, rows)
                stageGuestScript(rootfsDir, "parroot-session.sh", GUEST_SCRIPT_REL)
                runner.startProcess(
                    rootfsDir,
                    "/bin/sh",
                    GUEST_SCRIPT_PATH,
                    guestSizePath(number)
                )
            }
        } catch (e: IOException) {
            notifyError(
                listener,
                gen,
                if (xdisMode) "Cannot start XDis: ${e.message}"
                else "Cannot stage guest session script: ${e.message}"
            )
            return false
        }
        process = proc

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
            var endedNaturally = false
            var target: Listener? = null
            synchronized(lock) {
                if (gen == generation) {
                    endedNaturally = true
                    process = null
                    target = this.listener
                    this.listener = null
                    pending.reset()
                    flushScheduled = false
                }
            }
            if (endedNaturally) {
                handleSessionEnded(this, code, target)
            }
        }, "parroot-terminal-io-$number").start()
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
            writeSizeFile(sizeFileFor(rootfsDir), cols, rows)
        } catch (e: IOException) {
            // Non-fatal: the session keeps its previous size.
        }
    }

    fun stop() {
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
        if (rootfsPath.isNotEmpty()) {
            File(rootfsPath, sizeFileRel(number)).delete()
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

    /**
     * Cleans up a session whose start failed without bumping the generation,
     * so the queued onError callback is still delivered.
     */
    internal fun cleanupFailedStart() {
        if (rootfsPath.isNotEmpty()) {
            File(rootfsPath, sizeFileRel(number)).delete()
        }
        synchronized(lock) {
            process = null
            listener = null
            pending.reset()
            flushScheduled = false
            history.clear()
            historyBytes = 0
        }
    }

    private fun stageGuestScript(rootfsDir: File, assetName: String, relPath: String) {
        val guestScript = File(rootfsDir, relPath)
        guestScript.parentFile?.mkdirs()
        appContext.assets.open(assetName).use { input ->
            guestScript.outputStream().use { output -> input.copyTo(output) }
        }
        guestScript.setReadable(true, false)
    }

    private fun sizeFileFor(rootfsDir: File): File = File(rootfsDir, sizeFileRel(number))

    private fun writeSizeFile(file: File, cols: Int, rows: Int) {
        val content = "rows $rows cols $cols\n"
        // Per-session temp name so two shells resizing at once never collide.
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(content)
        if (!tmp.renameTo(file)) {
            file.writeText(content)
            tmp.delete()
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

    companion object {
        /** Host path prefix inside rootfs/tmp; guest path is /tmp/<name>. */
        private const val SIZE_FILE_PREFIX = ".parroot-term-size-"
        /** Host path inside the rootfs; guest path is /root/.parroot-session.sh. */
        const val GUEST_SCRIPT_REL = "root/.parroot-session.sh"
        private const val GUEST_SCRIPT_PATH = "/root/.parroot-session.sh"
        const val XDIS_SCRIPT_REL = "root/.parroot-xdis.sh"
        private const val XDIS_SCRIPT_PATH = "/root/.parroot-xdis.sh"

        private const val FLUSH_DELAY_MS = 16L
        private const val REPLAY_CHUNK_BYTES = 32 * 1024
        private const val MAX_HISTORY_BYTES = 1024 * 1024

        private val sessionLock = Any()
        private val sessions = ArrayList<TerminalSession>()
        private var active: TerminalSession? = null
        private var nextNumber = 0
        private var application: Context? = null
        private val mainHandler = Handler(Looper.getMainLooper())

        /**
         * Set by MainActivity so the notification's Stop action also updates
         * the UI (stops all shells, writes the stopped marker).
         */
        @Volatile
        var externalStopHandler: (() -> Unit)? = null

        /**
         * Called on the main thread when the active shell exits and another
         * shell takes over; the activity resets xterm and replays the new one.
         */
        @Volatile
        var activeReplacedHandler: ((TerminalSession) -> Unit)? = null

        private fun sizeFileRel(number: Int): String = "tmp/$SIZE_FILE_PREFIX$number"

        private fun guestSizePath(number: Int): String = "/tmp/$SIZE_FILE_PREFIX$number"

        /** Registers the application context for sessions started later. */
        fun init(context: Context) {
            synchronized(sessionLock) {
                application = context.applicationContext
            }
        }

        /** All live sessions, in creation order. */
        fun listInfos(): List<SessionInfo> {
            val copy = synchronized(sessionLock) {
                sessions.removeAll { !it.isRunning }
                sessions.toList()
            }
            return copy.mapNotNull { it.currentInfo() }
        }

        /** The session currently shown in the terminal, if any. */
        fun activeSession(): TerminalSession? {
            synchronized(sessionLock) {
                return active
            }
        }

        fun activeInfo(): SessionInfo? = activeSession()?.currentInfo()

        fun activeNumber(): Int = activeSession()?.number ?: -1

        /** Number of live terminal sessions. */
        fun runningCount(): Int {
            synchronized(sessionLock) {
                sessions.removeAll { !it.isRunning }
                return sessions.size
            }
        }

        /**
         * Creates and starts a new active session. The previous active shell
         * keeps running in the background without a UI listener.
         */
        fun startNew(
            rootfsDir: File,
            cols: Int,
            rows: Int,
            listener: Listener,
            xdis: Boolean = false
        ): TerminalSession? {
            val app = synchronized(sessionLock) { application } ?: return null
            val session: TerminalSession
            val previous: TerminalSession?
            synchronized(sessionLock) {
                nextNumber++
                session = TerminalSession(app, nextNumber, xdis)
                previous = active
                // Detach the old UI before the new shell starts so its output
                // cannot bleed into the freshly reset terminal.
                if (previous != null && previous !== session) {
                    previous.detach(listener)
                }
                sessions.add(session)
                active = session
            }
            val ok = session.start(rootfsDir, cols, rows, listener, xdis)
            if (!ok) {
                session.cleanupFailedStart()
                var restored: TerminalSession? = null
                synchronized(sessionLock) {
                    sessions.remove(session)
                    if (active === session) {
                        active = previous?.takeIf { it.isRunning }
                            ?: sessions.lastOrNull { it.isRunning }
                    }
                    restored = active
                }
                if (restored != null) {
                    restored?.attach(listener)
                    ParrootService.refresh(app)
                } else {
                    ParrootService.stop(app)
                }
                return null
            }
            ParrootService.refresh(app)
            return session
        }

        /** Stops the active shell and starts a fresh one as the new active. */
        fun restartActive(
            rootfsDir: File,
            cols: Int,
            rows: Int,
            listener: Listener
        ): TerminalSession? {
            val old = synchronized(sessionLock) { active }
            val wasXdis = old?.isXdis == true
            if (old != null) {
                old.detach(listener)
                synchronized(sessionLock) {
                    sessions.remove(old)
                    if (active === old) active = null
                }
                old.stop()
            }
            return startNew(rootfsDir, cols, rows, listener, xdis = wasXdis)
        }

        /** Finds a running session by its visible number. */
        fun findSession(number: Int): TerminalSession? = synchronized(sessionLock) {
            sessions.firstOrNull { it.number == number && it.isRunning }
        }

        /** Finds the running XDis session, if one exists. */
        fun findXdisSession(): TerminalSession? = synchronized(sessionLock) {
            sessions.firstOrNull { it.isXdis && it.isRunning }
        }

        /**
         * Stops and removes one session. Returns true when it was the active
         * session, so the caller knows to reset the terminal and attach to the
         * replacement (if any).
         */
        fun deleteSession(session: TerminalSession, listener: Listener): Boolean {
            val wasActive: Boolean
            val remaining: List<TerminalSession>
            synchronized(sessionLock) {
                session.detach(listener)
                sessions.remove(session)
                wasActive = active === session
                if (wasActive) {
                    active = sessions.lastOrNull { it.isRunning }
                }
                remaining = sessions.filter { it.isRunning }
            }
            session.stop()
            val app = application
            if (app != null) {
                if (remaining.isEmpty()) {
                    ParrootService.stop(app)
                } else {
                    ParrootService.refresh(app)
                }
            }
            return wasActive
        }

        /** Makes a running session active again; returns it or null. */
        fun switchTo(session: TerminalSession?, listener: Listener): TerminalSession? {
            if (session == null || !session.isRunning) return null
            val previous: TerminalSession?
            synchronized(sessionLock) {
                if (!sessions.contains(session)) return null
                previous = active
                active = session
            }
            if (previous !== null && previous !== session) {
                previous.detach(listener)
            }
            if (!session.attachIfNeeded(listener)) return null
            return session
        }

        /** Sends raw bytes to the active shell. */
        fun writeActive(data: ByteArray) {
            activeSession()?.write(data)
        }

        fun writeActiveString(text: String) {
            activeSession()?.writeString(text)
        }

        fun resizeActive(rootfsDir: File, cols: Int, rows: Int) {
            activeSession()?.resize(rootfsDir, cols, rows)
        }

        /** Drops [listener] from every session (activity destroyed). */
        fun detach(listener: Listener) {
            val copy = synchronized(sessionLock) { sessions.toList() }
            for (session in copy) session.detach(listener)
        }

        /** Stops all shells and clears the manager. */
        fun stopAll() {
            val copy: List<TerminalSession>
            val app: Context?
            synchronized(sessionLock) {
                copy = sessions.toList()
                sessions.clear()
                active = null
                app = application
            }
            for (session in copy) session.stop()
            app?.let { ParrootService.stop(it) }
        }

        /**
         * Stops every running shell on request from outside the activity
         * (notification Stop): the activity handler clears the UI too.
         */
        fun stopActive() {
            val handler = externalStopHandler
            if (handler != null) handler() else stopAll()
        }

        private fun handleSessionEnded(
            self: TerminalSession,
            exitCode: Int,
            target: Listener?
        ) {
            var wasActive = false
            var showInUi = false
            var replacement: TerminalSession? = null
            var remaining = 0
            synchronized(sessionLock) {
                sessions.remove(self)
                wasActive = active === self
                remaining = sessions.count { it.isRunning }
                if (wasActive) {
                    active = if (remaining > 0) sessions.lastOrNull { it.isRunning } else null
                    replacement = active
                } else {
                    replacement = sessions.lastOrNull { it.isRunning }
                }
                // Only the shell currently shown in the UI should reset the
                // terminal. A background shell that was just replaced by a
                // fresh one must not steal the screen.
                val current = active
                showInUi = target != null &&
                    (wasActive || current == null || !current.isRunning)
            }
            val app = application
            mainHandler.post {
                if (showInUi) {
                    val rep = replacement ?: active
                    if (rep != null && rep.isRunning) {
                        activeReplacedHandler?.invoke(rep)
                        if (app != null) ParrootService.refresh(app)
                    } else {
                        target?.onExit(exitCode)
                        if (app != null) ParrootService.stop(app)
                    }
                } else if (app != null) {
                    if (remaining == 0) {
                        ParrootService.stop(app)
                    } else {
                        ParrootService.refresh(app)
                    }
                }
            }
        }
    }
}
