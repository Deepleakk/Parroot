package my.parroot.tool.proot

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.io.BufferedReader
import java.io.File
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

    fun runCommand(
        rootfsDir: File,
        vararg commandArgs: String
    ): Flow<String> = flow {
        val state = runtime.ensureReady()
        val prootBin = when (state) {
            is ProotRuntime.State.Failed -> {
                emit("[ERR] ${state.message}")
                return@flow
            }
            is ProotRuntime.State.Ready -> {
                val suffix = if (state.alreadyInstalled) "sudah ada" else "diekstrak sekarang"
                emit("[OK] PRoot ${state.abi} siap ($suffix)")
                if (state.loader == null) {
                    emit("[WARN] loader proot tidak ditemukan; proot mungkin gagal start")
                }
                state.binary
            }
        }

        if (!rootfsDir.isDirectory) {
            emit("[ERR] Rootfs tidak ada di ${rootfsDir.absolutePath}. Preinstall dulu.")
            return@flow
        }

        val scriptFile = prepareStartScript()
        val args = mutableListOf(
            "/system/bin/sh",
            scriptFile.absolutePath,
            prootBin.absolutePath,
            rootfsDir.absolutePath,
            prootTmpDir.absolutePath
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
        emit("[EXIT] Kode keluar: $exitCode")
    }.flowOn(Dispatchers.IO)
}
