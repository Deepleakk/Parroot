package my.parroot.tool.proot

import android.system.Os
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Minimal, dependency-free tar reader.
 *
 * Why not just run `tar` from PATH: Android does not ship a tar that can
 * decompress anything on every API level we support, and the Parrot rootfs
 * is a GNU/pax archive with long paths, symlinks and hardlinks. This
 * parser handles exactly the shapes those archives use:
 *
 *  - POSIX ustar (including the 155-byte prefix field)
 *  - GNU long name `L` and long link `K` extension entries
 *  - pax extended headers `x` (path, linkpath)
 *  - directories, regular files, symlinks, hardlinks
 *
 * Device nodes, fifos and sockets are skipped: proot bind-mounts the host
 * /dev, so the rootfs does not need its own.
 */
class TarExtractor(private val input: InputStream) {

    companion object {
        private const val BLOCK = 512
        private const val COPY_BUFFER = 64 * 1024

        /** pax/GNU metadata entries larger than this are junk, not metadata. */
        private const val MAX_METADATA = 1_048_576L

        /** Emit progress at most once per this many extracted bytes. */
        private const val PROGRESS_STEP = 512L * 1024
    }

    private data class Header(
        val name: String,
        val mode: Long,
        val size: Long,
        val mtime: Long,
        val type: Char,
        val linkName: String
    )

    private val block = ByteArray(BLOCK)
    private val copyBuffer = ByteArray(COPY_BUFFER)

    private var gnuLongName: String? = null
    private var gnuLongLink: String? = null
    private var paxOverrides: Map<String, String>? = null

    /** (new path, existing path) for hardlinks whose target is not on disk yet. */
    private val pendingHardlinks = mutableListOf<Pair<String, String>>()

    private var entries = 0L
    private var bytes = 0L
    private var lastProgressAt = 0L

    /**
     * Unpacks the stream into [destDir], creating it if needed.
     * @param onProgress called with the total number of file bytes written.
     */
    fun extractTo(destDir: File, onProgress: ((Long) -> Unit)? = null) {
        destDir.mkdirs()

        while (readBlock()) {
            if (isZeroBlock()) break // end-of-archive marker

            val header = parseHeader(block)
                ?: throw IOException("corrupt tar header at entry $entries")

            entries++
            val padding = (BLOCK - (header.size % BLOCK)) % BLOCK

            when (header.type) {
                'L' -> {
                    gnuLongName = readString(header.size)
                    skip(padding)
                    continue
                }
                'K' -> {
                    gnuLongLink = readString(header.size)
                    skip(padding)
                    continue
                }
                'x' -> {
                    paxOverrides = parsePax(readString(header.size))
                    skip(padding)
                    continue
                }
                'g' -> {
                    skip(header.size + padding)
                    continue
                }
            }

            var name = header.name
            var link = header.linkName
            gnuLongName?.let { name = it; gnuLongName = null }
            gnuLongLink?.let { link = it; gnuLongLink = null }
            paxOverrides?.let { overrides ->
                overrides["path"]?.let { name = it }
                overrides["linkpath"]?.let { link = it }
                paxOverrides = null
            }

            when (header.type) {
                '0', ' ' -> {
                    val target = resolve(destDir, name)
                    target.parentFile?.mkdirs()
                    java.io.FileOutputStream(target).use { out ->
                        copyExactly(header.size, out)
                    }
                    applyMode(target, header.mode, directory = false)
                    if (header.mtime > 0) target.setLastModified(header.mtime * 1000)
                    bytes += header.size
                    skip(padding)
                    reportProgress(onProgress)
                }

                '5' -> {
                    val target = resolve(destDir, name)
                    target.mkdirs()
                    applyMode(target, header.mode, directory = true)
                    skip(header.size + padding)
                }

                '1' -> { // hardlink
                    val newPath = resolve(destDir, name)
                    val existing = resolve(destDir, link)
                    if (existing.exists()) {
                        makeHardlink(existing, newPath)
                    } else {
                        pendingHardlinks += newPath.path to existing.path
                    }
                    skip(header.size + padding)
                }

                '2' -> { // symlink
                    val target = resolve(destDir, name)
                    target.parentFile?.mkdirs()
                    makeSymlink(link, target)
                    skip(header.size + padding)
                }

                // '3' char device, '4' block device, '6' fifo, '7' contiguous
                else -> skip(header.size + padding)
            }
        }

        for ((newPath, existingPath) in pendingHardlinks) {
            val existing = File(existingPath)
            if (existing.exists()) makeHardlink(existing, File(newPath))
        }
        pendingHardlinks.clear()

        onProgress?.invoke(bytes)
    }

    // ---------------------------------------------------------------- reading

    /** @return false on clean EOF, true when a full block was read. */
    private fun readBlock(): Boolean = readFully(block, 0, BLOCK)

    private fun isZeroBlock(): Boolean {
        for (b in block) if (b.toInt() != 0) return false
        return true
    }

    private fun readFully(buffer: ByteArray, offset: Int, length: Int): Boolean {
        var done = 0
        while (done < length) {
            val n = input.read(buffer, offset + done, length - done)
            if (n < 0) return false
            done += n
        }
        return true
    }

    private fun skip(count: Long) {
        var left = count
        while (left > 0) {
            val step = minOf(left, copyBuffer.size.toLong()).toInt()
            if (!readFully(copyBuffer, 0, step)) return
            left -= step
        }
    }

    private fun copyExactly(count: Long, out: OutputStream) {
        var left = count
        while (left > 0) {
            val step = minOf(left, copyBuffer.size.toLong()).toInt()
            if (!readFully(copyBuffer, 0, step)) break
            out.write(copyBuffer, 0, step)
            left -= step
        }
    }

    private fun readString(size: Long): String {
        if (size <= 0 || size > MAX_METADATA) {
            skip(size)
            return ""
        }
        val buf = ByteArray(size.toInt())
        if (!readFully(buf, 0, buf.size)) return ""
        return String(buf, Charsets.UTF_8).trimEnd { it.code == 0 }
    }

    // --------------------------------------------------------------- headers

    private fun parseHeader(b: ByteArray): Header? {
        if (!checksumLooksValid(b)) return null
        val name = field(b, 0, 100)
        val prefix = field(b, 345, 155)
        val fullName = if (prefix.isEmpty()) name else "$prefix/$name"
        val rawType = b[156].toInt()
        return Header(
            name = fullName,
            mode = number(b, 100, 8),
            size = number(b, 124, 12),
            mtime = number(b, 136, 12),
            type = if (rawType == 0) '0' else rawType.toChar(),
            linkName = field(b, 157, 100)
        )
    }

    /** NUL-terminated string field. */
    private fun field(b: ByteArray, offset: Int, length: Int): String {
        var end = offset
        val limit = offset + length
        while (end < limit && b[end].toInt() != 0) end++
        if (end == offset) return ""
        return String(b, offset, end - offset, Charsets.UTF_8)
    }

    /** Octal numeric field, with GNU base-256 fallback for large values. */
    private fun number(b: ByteArray, offset: Int, length: Int): Long {
        val first = b[offset].toInt()
        if (first and 0x80 != 0) {
            var value = (first and 0x7F).toLong()
            for (i in 1 until length) {
                value = (value shl 8) or (b[offset + i].toLong() and 0xFF)
            }
            return value
        }
        var value = 0L
        var i = offset
        val limit = offset + length
        while (i < limit) {
            val c = b[i].toInt()
            if (c == 0 || c == ' '.code) break
            if (c < '0'.code || c > '7'.code) break
            value = (value shl 3) + (c - '0'.code)
            i++
        }
        return value
    }

    /** Header checksum, computed the two ways tars are written (unsigned / signed). */
    private fun checksumLooksValid(b: ByteArray): Boolean {
        val stored = number(b, 148, 8)
        if (stored == 0L) return false
        var unsigned = 0L
        var signed = 0L
        for (i in 0 until BLOCK) {
            val inChksum = i in 148..155
            val unsignedValue = if (inChksum) 32 else b[i].toInt() and 0xFF
            val signedValue = if (inChksum) 32 else b[i].toInt()
            unsigned += unsignedValue.toLong()
            signed += signedValue.toLong()
        }
        return stored == unsigned || stored == signed
    }

    private fun parsePax(text: String): Map<String, String> {
        val out = mutableMapOf<String, String>()
        var i = 0
        while (i < text.length) {
            val space = text.indexOf(' ', i)
            if (space < 0) break
            val length = text.substring(i, space).toIntOrNull() ?: break
            if (length <= 0 || i + length > text.length) break
            val end = i + length - 1 // records end with a newline
            if (space + 1 > end) break
            val record = text.substring(space + 1, end)
            val eq = record.indexOf('=')
            if (eq > 0) out[record.substring(0, eq)] = record.substring(eq + 1)
            i += length
        }
        return out
    }

    // ----------------------------------------------------------- filesystem

    /** Resolves an archive path inside [destDir], refusing dot-dot escapes. */
    private fun resolve(destDir: File, rawName: String): File {
        var name = rawName.replace('\\', '/')
        while (name.startsWith("./")) name = name.substring(2)
        while (name.startsWith("/")) name = name.substring(1)

        val parts = name.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty()) throw IOException("tar entry has no path: '$rawName'")
        if (parts.any { it == ".." }) {
            throw IOException("tar entry escapes the root: '$rawName'")
        }
        var current = destDir
        for (part in parts) current = File(current, part)
        return current
    }

    /**
     * Applies the mode from the tar header in ONE chmod.
     *
     * This used to be three sequential calls - setReadable, setWritable,
     * setExecutable - and each of them rewrites the whole permission word,
     * so the last call wins. A `0755` entry came out as `0111`: no read bit.
     * `test -x` still passes on that (it only looks at the execute bit), but
     * execve opens the file O_RDONLY and fails with EACCES, which the shell
     * reports as exit 126 "Permission denied" - exactly the failure this
     * app hit on "Tes Proot".
     *
     * Owner bits are forced on because the app owns everything it extracts:
     *  - a file its owner cannot read is useless (and cannot be exec'd),
     *  - a directory its owner cannot traverse or write blocks extraction,
     *    since a directory entry is processed *before* its children.
     * Group/other bits and the setuid/setgid/sticky bits stay as the tar
     * header says.
     */
    private fun applyMode(file: File, mode: Long, directory: Boolean) {
        val perms = (mode and 0xFFFL).toInt().let {
            if (directory) it or 0x1C0 // 0700 - owner rwx
            else it or 0x100           // 0400 - owner read
        }
        try {
            Os.chmod(file.absolutePath, perms)
        } catch (e: Throwable) {
            try {
                // Some filesystems reject setuid/setgid/sticky on app data.
                Os.chmod(file.absolutePath, perms and 0x1FF)
            } catch (e2: Throwable) {
                // Last resort: the File API (what this used to be).
                file.setReadable(true, false)
                file.setWritable(true, false)
                file.setExecutable(directory || (mode and 1L) != 0L, false)
            }
        }
    }

    private fun makeSymlink(linkPath: String, target: File) {
        try {
            android.system.Os.symlink(linkPath, target.path)
        } catch (e: android.system.ErrnoException) {
            if (e.errno != android.system.OsConstants.EEXIST) {
                throw IOException("symlink failed for ${target.path}: ${e.message}")
            }
        }
    }

    private fun makeHardlink(existing: File, target: File) {
        target.parentFile?.mkdirs()
        try {
            android.system.Os.link(existing.path, target.path)
        } catch (e: android.system.ErrnoException) {
            if (e.errno == android.system.OsConstants.EEXIST) return
            // Fall back to a copy when hardlinks are not allowed here.
            try {
                existing.copyTo(target, overwrite = true)
            } catch (ignored: Exception) {
                // Best effort: a missing hardlink does not stop proot.
            }
        }
    }

    private fun reportProgress(onProgress: ((Long) -> Unit)?) {
        if (onProgress == null) return
        if (bytes - lastProgressAt < PROGRESS_STEP) return
        lastProgressAt = bytes
        onProgress(bytes)
    }
}
