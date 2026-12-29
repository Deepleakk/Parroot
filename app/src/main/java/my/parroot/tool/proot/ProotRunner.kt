package my.parroot.tool.proot

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader

/**
 * Runs a command inside the Parrot rootfs through proot, streaming stdout
 * and stderr line by line so the UI can render them as a terminal log.
 */
class ProotRunner(private val context: Context) {

    private val scriptDir: File
        get() = File(context.filesDir, "scripts").apply { mkdirs() }

    private val prootTmpDir: File
        get() = File(context.cacheDir, "proot_tmp").apply { mkdirs() }

    private val runtime = ProotRuntime(context)

    /** Copies the launcher script out of assets so it can be executed. */
    fun prepareStartScript(): File {
        val outFile = File(scriptDir, "start-parrot.sh")
        context.assets.open("start-parrot.sh").use { input ->
            outFile.outputStream().use { output -> input.copyTo(output) }
        }
        outFile.setReadable(true, false)
        outFile.setExecutable(true, false)
        return outFile
    }

    /**
     * Starts a long-lived proot process running [commandArgs] inside the
     * rootfs and returns it with stdout/stderr merged. Used by the interactive
     * terminal (see TerminalSession); throws IOException when the toolchain
     * or the rootfs is not ready.
     */
    fun startProcess(rootfsDir: File, vararg commandArgs: String): Process {
        val ready = when (val state = runtime.ensureReady()) {
            is ProotRuntime.State.Failed -> throw IOException(state.message)
            is ProotRuntime.State.Ready -> state
        }
        if (!rootfsDir.isDirectory) {
            throw IOException("Rootfs missing at ${rootfsDir.absolutePath}. Run Preinstall first.")
        }
        val scriptFile = prepareStartScript()
        val args = mutableListOf(
            "/system/bin/sh",
            scriptFile.absolutePath,
            ready.binary.absolutePath,
            rootfsDir.absolutePath,
            prootTmpDir.absolutePath,
            ready.loader.absolutePath
        )
        args.addAll(commandArgs)
        val pb = ProcessBuilder(args).redirectErrorStream(true)
        // Tells start-parrot.sh to exec proot instead of waiting on it, so
        // Process.destroy() hits proot itself and --kill-on-exit reaps guests.
        pb.environment()["PARROOT_EXEC"] = "1"
        return pb.start()
    }

    fun runCommand(
        rootfsDir: File,
        vararg commandArgs: String
    ): Flow<String> = flow {
        val state = runtime.ensureReady()
        val ready = when (state) {
            is ProotRuntime.State.Failed -> {
                emit("[ERR] ${state.message}")
                return@flow
            }
            is ProotRuntime.State.Ready -> state
        }
        emit("[OK] PRoot ${ready.abi} ready (native lib)")

        if (!rootfsDir.isDirectory) {
            emit("[ERR] Rootfs missing at ${rootfsDir.absolutePath}. Run Preinstall first.")
            return@flow
        }

        val scriptFile = prepareStartScript()
        val args = mutableListOf(
            "/system/bin/sh",
            scriptFile.absolutePath,
            ready.binary.absolutePath,
            rootfsDir.absolutePath,
            prootTmpDir.absolutePath,
            ready.loader.absolutePath
        )
        args.addAll(commandArgs)

        val process = ProcessBuilder(args)
            .redirectErrorStream(true)
            .start()

        BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                emit(line ?: "")
            }
        }

        val exitCode = process.waitFor()
        emit("[EXIT] Exit code: $exitCode")
    }.flowOn(Dispatchers.IO)
}
