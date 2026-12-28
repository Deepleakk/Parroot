package my.parroot.tool.proot

import android.content.Context
import java.io.File
import java.io.IOException
import my.parroot.tool.abi.AbiCatalog

/**
 * Owns the on-disk PRoot toolchain.
 *
 * CI drops one prebuilt tree per ABI into `assets/proot/<abi>.tar.gz`
 * (see .github/workflows/build.yml). Each tree has the layout
 *
 *     root/bin/proot        <- the proot binary
 *     root/libexec/proot    <- the unbundled dynamic loader it points at
 *
 * The tree is relocatable, so we unpack it into app-private storage and run
 * it from there. Because assets are not filtered per ABI, every APK ships all
 * four trees (~700 KB total) and we pick the one matching the device.
 */
class ProotRuntime(private val context: Context) {

    /** Result of making sure a runnable proot exists for this device. */
    sealed class State {
        data class Ready(
            val abi: String,
            val binary: File,
            val loader: File?,
            val alreadyInstalled: Boolean
        ) : State()

        data class Failed(val abi: String, val message: String) : State()
    }

    private val baseDir: File
        get() = File(context.filesDir, "proot")

    /** Unpacked tree for [abi]: `<filesDir>/proot/<abi>/root/bin/proot`. */
    fun binaryFor(abi: String): File = File(treeDir(abi), "root/bin/proot")

    fun treeDir(abi: String): File = File(baseDir, AbiCatalog.canonical(abi))

    /** Idempotent: extracts the asset tree on first use only. */
    fun ensureReady(): State {
        val abi = AbiCatalog.detected()
        if (abi == AbiCatalog.UNKNOWN) {
            return State.Failed(
                abi,
                "CPU tidak didukung. Perangkat: " +
                    allDeviceAbis() +
                    " | yang tersedia: ${AbiCatalog.supportedListText()}"
            )
        }

        val assetPath = AbiCatalog.prootAsset(abi)
            ?: return State.Failed(abi, "Tidak ada aset PRoot untuk ABI $abi")

        val dir = treeDir(abi)
        val marker = File(dir, ".ok")
        val binary = File(dir, "root/bin/proot")
        val loader = File(dir, "root/libexec/proot")

        if (marker.isFile && binary.isFile) {
            return State.Ready(abi, binary, loader.takeIf { it.isFile }, alreadyInstalled = true)
        }

        return try {
            extractTree(assetPath, dir, abi, binary, loader)
        } catch (e: Exception) {
            deleteRecursively(dir)
            State.Failed(abi, "Gagal menyiapkan PRoot ($abi): ${e.message}")
        }
    }

    private fun extractTree(
        assetPath: String,
        dir: File,
        abi: String,
        binary: File,
        loader: File
    ): State {
        deleteRecursively(dir)
        if (!dir.mkdirs() && !dir.isDirectory) {
            return State.Failed(abi, "Tidak bisa membuat folder ${dir.path}")
        }

        val cached = File(context.cacheDir, "proot-$abi.tar.gz")
        try {
            context.assets.open(assetPath).use { input ->
                cached.outputStream().use { output -> input.copyTo(output) }
            }
            ArchiveExtractor.extract(cached, dir)
        } catch (e: IOException) {
            return State.Failed(abi, "Ekstrak aset PRoot gagal: ${e.message}")
        } finally {
            cached.delete()
        }

        if (!binary.isFile) {
            return State.Failed(
                abi,
                "Aset PRoot tidak memuat root/bin/proot (layout tidak dikenal)"
            )
        }
        binary.setExecutable(true, false)
        if (loader.isFile) loader.setExecutable(true, false)

        File(dir, ".ok").writeText(abi)
        return State.Ready(abi, binary, loader.takeIf { it.isFile }, alreadyInstalled = false)
    }

    fun deleteRecursively(file: File) {
        if (file.isDirectory) {
            file.listFiles()?.forEach { deleteRecursively(it) }
        }
        file.delete()
    }

    private fun allDeviceAbis(): String =
        android.os.Build.SUPPORTED_ABIS.joinToString(", ")
}
