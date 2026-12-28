package my.parroot.tool.proot

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream
import org.tukaani.xz.XZInputStream

/**
 * Sniffs the container of an archive and hands a decompressed tar stream to
 * [TarExtractor].
 *
 * Supported: plain `.tar`, `.tar.gz` (the PRoot trees) and `.tar.xz` (the
 * Parrot rootfs). xz is decoded with the pure-Java `org.tukaani:xz` library
 * because Android ships no `xz` binary.
 */
object ArchiveExtractor {

    fun extract(
        archive: File,
        destDir: File,
        onProgress: ((Long) -> Unit)? = null
    ) {
        if (!archive.isFile) throw IOException("archive not found: ${archive.path}")

        BufferedInputStream(FileInputStream(archive), 8192).use { raw ->
            raw.mark(16)
            val head = ByteArray(6)
            var got = 0
            while (got < head.size) {
                val n = raw.read(head, got, head.size - got)
                if (n < 0) break
                got += n
            }
            raw.reset()

            val stream: InputStream = when {
                isGzip(head, got) -> GZIPInputStream(raw)
                isXz(head, got) -> XZInputStream(raw)
                else -> raw
            }

            stream.use { TarExtractor(it).extractTo(destDir, onProgress) }
        }
    }

    private fun isGzip(head: ByteArray, got: Int): Boolean =
        got >= 2 && head[0] == 0x1F.toByte() && head[1] == 0x8B.toByte()

    private fun isXz(head: ByteArray, got: Int): Boolean {
        if (got < 6) return false
        val magic = byteArrayOf(
            0xFD.toByte(), 0x37, 0x7A, 0x58, 0x5A, 0x00
        )
        for (i in magic.indices) if (head[i] != magic[i]) return false
        return true
    }
}
