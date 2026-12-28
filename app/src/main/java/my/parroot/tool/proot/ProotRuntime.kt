package my.parroot.tool.proot

import android.content.Context
import java.io.File
import java.io.IOException
import my.parroot.tool.abi.AbiCatalog

/**
 * Owns the on-disk PRoot toolchain.
 *
 * CI drops one prebuilt tree per ABI into `assets/proot/<abi>.tar*`
 * (see .github/workflows/build.yml). Each tree has the layout
 *
 *     root/bin/proot               <- the proot binary
 *     root/libexec/proot/loader    <- unbundled bionic loader it points at
 *     root/libexec/proot/loader32  <- 32-bit variant (64-bit builds)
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

    /**
     * Resolves the real asset name for [prefix] (e.g. `proot/arm64-v8a`).
     *
     * The extension cannot be hardcoded: AGP repackages `.gz` assets, so a
     * `arm64-v8a.tar.gz` that went into the build comes out of the APK as a
     * plain `arm64-v8a.tar`. Listing the directory sidesteps that entirely,
     * and [ArchiveExtractor] sniffs gzip/xz/plain from the magic bytes.
     */
    private fun resolveAsset(prefix: String): String? {
        val dir = prefix.substringBeforeLast('/', "")
        val name = prefix.substringAfterLast('/')
        if (dir.isEmpty() || name.isEmpty()) return null

        val listing = try {
            context.assets.list(dir)
        } catch (e: IOException) {
            return null
        } ?: return null

        return listing
            .filter { it == name || it.startsWith("$name.") }
            .sorted()
            .firstOrNull()
            ?.let { "$dir/$it" }
    }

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

        val assetPrefix = AbiCatalog.prootAssetPrefix(abi)
            ?: return State.Failed(abi, "Tidak ada aset PRoot untuk ABI $abi")
        val assetPath = resolveAsset(assetPrefix)
            ?: return State.Failed(
                abi,
                "Aset PRoot tidak ada untuk $abi (prefix $assetPrefix)"
            )

        val dir = treeDir(abi)
        val marker = File(dir, ".ok")
        val binary = File(dir, "root/bin/proot")
        // PROOT_UNBUNDLE_LOADER is a directory next to bin/, holding the
        // unbundled bionic loader (`loader`, plus `loader32` on 64-bit builds).
        val loader = File(dir, "root/libexec/proot/loader")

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
