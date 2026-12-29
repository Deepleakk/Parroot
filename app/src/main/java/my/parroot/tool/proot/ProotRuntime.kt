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
                "Unsupported CPU. Device reports: " +
                    allDeviceAbis() +
                    " | available: ${AbiCatalog.supportedListText()}"
            )
        }

        val assetPrefix = AbiCatalog.prootAssetPrefix(abi)
            ?: return State.Failed(abi, "No PRoot asset for ABI $abi")
        val assetPath = resolveAsset(assetPrefix)
            ?: return State.Failed(
                abi,
                "PRoot asset missing for $abi (prefix $assetPrefix)"
            )

        val dir = treeDir(abi)
        val marker = File(dir, ".ok")
        val binary = File(dir, "root/bin/proot")
        // PROOT_UNBUNDLE_LOADER is a directory next to bin/, holding the
        // unbundled bionic loader (`loader`, plus `loader32` on 64-bit builds).
        val loader = File(dir, "root/libexec/proot/loader")

        if (marker.isFile && binary.isFile) {
            // Re-apply even on an already-installed tree: builds before this
            // left the binary readable-but-not-executable the other way round,
            // and the marker would otherwise hide the fix forever.
            repairPermissions(dir, binary, loader)
            return State.Ready(abi, binary, loader.takeIf { it.isFile }, alreadyInstalled = true)
        }

        return try {
            extractTree(assetPath, dir, abi, binary, loader)
        } catch (e: Exception) {
            deleteRecursively(dir)
            State.Failed(abi, "Failed to set up PRoot ($abi): ${e.message}")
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
            return State.Failed(abi, "Cannot create folder ${dir.path}")
        }

        val cached = File(context.cacheDir, "proot-$abi.tar.gz")
        try {
            context.assets.open(assetPath).use { input ->
                cached.outputStream().use { output -> input.copyTo(output) }
            }
            ArchiveExtractor.extract(cached, dir)
        } catch (e: IOException) {
            return State.Failed(abi, "Failed to extract the PRoot asset: ${e.message}")
        } finally {
            cached.delete()
        }

        if (!binary.isFile) {
            return State.Failed(
                abi,
                "PRoot asset does not contain root/bin/proot (unknown layout)"
            )
        }
        // One chmod, not File.setExecutable: the tree must be readable as well
        // as executable, otherwise execve opens the binary O_RDONLY and fails
        // with EACCES ("Permission denied", exit 126). Directory entries in
        // the tar are already handled by TarExtractor.applyMode; this only
        // guarantees the files that have to run.
        repairPermissions(dir, binary, loader)

        File(dir, ".ok").writeText(abi)
        return State.Ready(abi, binary, loader.takeIf { it.isFile }, alreadyInstalled = false)
    }

    /**
     * Forces 0755 on the executable, its loader and the directories leading
     * to them. Cheap (six chmods) and idempotent, so it runs on every launch
     * and repairs trees extracted by older builds.
     */
    private fun repairPermissions(dir: File, binary: File, loader: File) {
        listOf(binary, loader, File(dir, "root/libexec/proot/loader32"))
            .filter { it.isFile }
            .forEach { chmod755(it) }
        listOf("root", "root/bin", "root/libexec", "root/libexec/proot")
            .map { File(dir, it) }
            .filter { it.isDirectory }
            .forEach { chmod755(it) }
    }

    /** chmod 0755, swallowing errors: a tree that is already right is fine. */
    private fun chmod755(target: File) {
        try {
            android.system.Os.chmod(target.absolutePath, 0x1ED) // 0755
        } catch (e: Throwable) {
            target.setReadable(true, false)
            target.setWritable(true, false)
            target.setExecutable(true, false)
        }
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
