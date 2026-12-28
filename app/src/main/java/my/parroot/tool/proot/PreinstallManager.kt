package my.parroot.tool.proot

import android.content.Context
import android.os.StatFs
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import my.parroot.tool.abi.AbiCatalog

/**
 * Downloads and unpacks the Parrot rootfs for the device's ABI.
 *
 * State lives in app-private storage:
 *
 *   filesDir/rootfs/            the extracted rootfs
 *   filesDir/rootfs/.installed  the ABI it was extracted for
 *   cacheDir/downloads/         the .tar.xz, kept between attempts so an
 *                               interrupted download resumes instead of
 *                               restarting a 70 MB transfer
 */
class PreinstallManager(private val context: Context) {

    data class InstallProgress(val stage: String, val percent: Int?)

    sealed class StepResult {
        data class Success(val rootfsDir: File) : StepResult()
        data class Error(val message: String) : StepResult()
        data class Progress(val stage: String) : StepResult()
    }

    val rootfsDir: File
        get() = File(context.filesDir, "rootfs")

    private val marker: File
        get() = File(rootfsDir, ".installed")

    private val downloadDir: File
        get() = File(context.cacheDir, "downloads").apply { mkdirs() }

    /** Free bytes needed: ~75 MB archive + roughly 250 MB extracted. */
    private val requiredBytes: Long = 400L * 1024 * 1024

    fun installedAbi(): String? {
        if (!marker.isFile) return null
        return marker.readText().trim().takeIf { it.isNotEmpty() }
    }

    /** True when the rootfs on disk matches the ABI this device should use. */
    fun isInstalled(): Boolean {
        val abi = installedAbi() ?: return false
        if (abi != AbiCatalog.detected()) return false
        return looksLikeRootfs(rootfsDir)
    }

    /**
     * Full install: download the archive (resuming if a partial file is
     * already there), unpack it, normalise the layout and write the marker.
     */
    suspend fun installRootfs(
        abi: String,
        onProgress: (InstallProgress) -> Unit
    ): StepResult = withContext(Dispatchers.IO) {
        val source = AbiCatalog.rootfs(abi)
            ?: return@withContext StepResult.Error(
                "Tidak ada rootfs untuk ABI $abi"
            )

        try {
            onProgress(InstallProgress("Memeriksa ruang penyimpanan", null))
            val free = freeBytes()
            if (free < requiredBytes) {
                return@withContext StepResult.Error(
                    "Ruang penyimpanan kurang: ${mb(free)} MB tersedia, " +
                        "butuh sekitar ${mb(requiredBytes)} MB"
                )
            }

            val archive = File(downloadDir, source.fileName)
            download(source.url, archive) { written, total ->
                val percent = if (total > 0) ((written * 100) / total).toInt() else null
                onProgress(InstallProgress("Mengunduh ${source.label}", percent))
            }

            onProgress(InstallProgress("Mengekstrak ${source.label}", null))
            val staging = File(context.filesDir, "rootfs.new")
            deleteRecursively(staging)
            staging.mkdirs()

            var extractedBytes = 0L
            ArchiveExtractor.extract(archive, staging) { bytes ->
                extractedBytes = bytes
                onProgress(
                    InstallProgress(
                        "Mengekstrak ${source.label} - ${mb(bytes)} MB",
                        null
                    )
                )
            }
            if (extractedBytes > 0) {
                onProgress(InstallProgress("Mengekstrak ${source.label} - selesai", null))
            }

            val normalised = normaliseRootfs(staging)
            if (!looksLikeRootfs(normalised)) {
                deleteRecursively(staging)
                return@withContext StepResult.Error(
                    "Hasil ekstrak bukan rootfs yang valid (bin/sh tidak ada)"
                )
            }

            onProgress(InstallProgress("Menyelesaikan instalasi", null))
            File(normalised, MARKER_NAME).writeText(abi)

            deleteRecursively(rootfsDir)
            if (!normalised.renameTo(rootfsDir)) {
                deleteRecursively(staging)
                return@withContext StepResult.Error("Gagal memindahkan rootfs ke ${rootfsDir.path}")
            }

            archive.delete()
            StepResult.Success(rootfsDir)
        } catch (e: Exception) {
            StepResult.Error(e.message ?: e.javaClass.simpleName)
        }
    }

    // ------------------------------------------------------------- download

    private fun download(
        url: String,
        dest: File,
        onProgress: (written: Long, total: Long) -> Unit
    ) {
        var offset = if (dest.isFile) dest.length() else 0L
        var connection: HttpURLConnection? = null

        try {
            while (true) {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20_000
                    readTimeout = 60_000
                    instanceFollowRedirects = true
                    if (offset > 0) setRequestProperty("Range", "bytes=$offset-")
                }
                connection = conn

                val code = conn.responseCode
                if (code == 206 && offset > 0) break          // resumed
                if (code == 200) {                            // server ignored Range
                    offset = 0
                    dest.delete()
                    break
                }
                conn.disconnect()
                connection = null
                if (code == 416 && offset > 0) {              // range past the end
                    offset = 0
                    dest.delete()
                    continue
                }
                throw IOException("HTTP $code saat mengunduh $url")
            }

            val conn = connection ?: throw IOException("koneksi unduhan hilang")
            val remaining = conn.contentLength.toLong()
            val total = if (remaining > 0) offset + remaining else -1L
            var written = offset
            var lastReported = 0L

            conn.inputStream.use { input ->
                // Append when resuming, truncate when starting fresh.
                FileOutputStream(dest, offset > 0).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        written += n
                        if (written - lastReported >= 512 * 1024) {
                            lastReported = written
                            onProgress(written, total)
                        }
                    }
                    output.flush()
                }
            }
            onProgress(written, if (total > 0) total else written)
        } finally {
            connection?.disconnect()
        }
    }

    // ------------------------------------------------------------ filesystem

    private fun looksLikeRootfs(dir: File): Boolean =
        File(dir, "bin/sh").exists() || File(dir, "usr/bin/sh").exists()

    /**
     * Some archives wrap everything in a single top-level folder. If so,
     * lift its contents up so `<rootfs>/bin` is where proot expects it.
     */
    private fun normaliseRootfs(dir: File): File {
        if (File(dir, "bin").isDirectory || File(dir, "usr").isDirectory) return dir

        val children = dir.listFiles()?.filter { it.isDirectory } ?: return dir
        if (children.size != 1) return dir

        val inner = children[0]
        if (!File(inner, "bin").isDirectory && !File(inner, "usr").isDirectory) return dir

        inner.listFiles()?.forEach { child ->
            child.renameTo(File(dir, child.name))
        }
        inner.delete()
        return dir
    }

    private fun freeBytes(): Long {
        val target = rootfsDir.parentFile ?: context.filesDir
        return try {
            StatFs(target.path).availableBytes
        } catch (ignored: Exception) {
            Long.MAX_VALUE
        }
    }

    private fun deleteRecursively(file: File) {
        if (file.isDirectory) {
            file.listFiles()?.forEach { deleteRecursively(it) }
        }
        file.delete()
    }

    private fun mb(bytes: Long): String = (bytes / (1024 * 1024)).toString()

    companion object {
        private const val MARKER_NAME = ".installed"
    }
}
