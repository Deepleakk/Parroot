package my.parroot.tool.xdis

import android.graphics.Bitmap
import android.graphics.Color
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Minimal RFB (VNC) client used by XDis.
 *
 * x11vnc inside the Parrot rootfs shares Android's loopback interface, so
 * this client connects to 127.0.0.1:5901, negotiates RFB 3.8 without a
 * password, asks for a 32-bit true-colour framebuffer and requests Raw
 * rectangle updates. Every update is painted into one Bitmap; the display
 * view scales that Bitmap according to the Display setting.
 */
class RfbClient(
    private val host: String,
    private val port: Int,
    private val listener: Listener
) {

    interface Listener {
        fun onConnected(bitmap: Bitmap, width: Int, height: Int)
        fun onFrame(bitmap: Bitmap)
        fun onDisconnected(message: String?)
    }

    @Volatile
    private var socket: Socket? = null

    @Volatile
    private var output: OutputStream? = null

    @Volatile
    private var stopped = false

    private val writeLock = Any()

    /** Blocks until the connection ends or [stop] is called. */
    fun run() {
        try {
            val s = Socket()
            socket = s
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            val input = BufferedInputStream(s.getInputStream())
            val out = BufferedOutputStream(s.getOutputStream())
            output = out

            negotiate(input, out)

            val width = readU16(input)
            val height = readU16(input)
            if (width <= 0 || height <= 0 || width > MAX_DIMENSION || height > MAX_DIMENSION) {
                throw IOException("Unsupported X display size ${width}x$height")
            }
            readFully(input, ByteArray(16)) // server pixel format, replaced below
            val nameLength = readU32(input)
            skipFully(input, nameLength)

            sendPixelFormat(out)
            sendEncodings(out)

            val frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            synchronized(frame) {
                frame.eraseColor(Color.BLACK)
            }
            listener.onConnected(frame, width, height)
            sendUpdateRequest(out, incremental = false, width = width, height = height)

            while (!stopped) {
                val type = input.read()
                if (type < 0) throw EOFException("XDis VNC connection closed")
                when (type) {
                    MSG_FRAMEBUFFER_UPDATE -> {
                        input.read() // padding
                        val rects = readU16(input)
                        var changed = false
                        for (i in 0 until rects) {
                            val x = readU16(input)
                            val y = readU16(input)
                            val w = readU16(input)
                            val h = readU16(input)
                            val encoding = readS32(input)
                            if (encoding != ENCODING_RAW) {
                                throw IOException("Unexpected RFB encoding $encoding")
                            }
                            if (w <= 0 || h <= 0 || x + w > width || y + h > height) {
                                throw IOException("Invalid RFB rectangle")
                            }
                            val byteCount = w * h * 4
                            val bytes = ByteArray(byteCount)
                            readFully(input, bytes)
                            val pixels = IntArray(w * h)
                            var b = 0
                            for (p in pixels.indices) {
                                val value = (bytes[b].toInt() and 0xFF) or
                                    ((bytes[b + 1].toInt() and 0xFF) shl 8) or
                                    ((bytes[b + 2].toInt() and 0xFF) shl 16)
                                pixels[p] = 0xFF000000.toInt() or value
                                b += 4
                            }
                            synchronized(frame) {
                                frame.setPixels(pixels, 0, w, x, y, w, h)
                            }
                            changed = true
                        }
                        if (changed) listener.onFrame(frame)
                        sendUpdateRequest(out, incremental = true, width = width, height = height)
                    }
                    MSG_SET_COLOUR_MAP -> {
                        input.read() // padding
                        readU16(input) // first colour
                        val count = readU16(input)
                        skipFully(input, count * 6L)
                    }
                    MSG_BELL -> Unit
                    MSG_SERVER_CUT_TEXT -> {
                        skipFully(input, 3)
                        val length = readU32(input)
                        skipFully(input, length)
                    }
                    else -> throw IOException("Unexpected RFB message $type")
                }
            }
        } catch (e: Exception) {
            if (!stopped) listener.onDisconnected(e.message ?: "XDis connection closed")
        } finally {
            closeSocket()
        }
    }

    fun stop() {
        stopped = true
        closeSocket()
    }

    fun sendPointer(buttonMask: Int, x: Int, y: Int) {
        val b = ByteArray(6)
        b[0] = MSG_POINTER_EVENT.toByte()
        b[1] = (buttonMask and 0xFF).toByte()
        putU16(b, 2, x)
        putU16(b, 4, y)
        write(b)
    }

    fun sendKey(keysym: Int, down: Boolean) {
        val b = ByteArray(8)
        b[0] = MSG_KEY_EVENT.toByte()
        b[1] = if (down) 1 else 0
        putU32(b, 4, keysym)
        write(b)
    }

    private fun negotiate(input: InputStream, out: OutputStream) {
        val version = String(readN(input, 12), Charsets.US_ASCII)
        if (!version.startsWith("RFB ")) throw IOException("Not an RFB server")
        val minor = version.substring(8, 11).toIntOrNull() ?: 3
        if (minor >= 8) {
            out.write("RFB 003.008\n".toByteArray(Charsets.US_ASCII))
            out.flush()
            val count = input.read()
            if (count <= 0) {
                val reasonLength = readU32(input).coerceAtMost(4096).toInt()
                val reason = String(readN(input, reasonLength), Charsets.UTF_8)
                throw IOException(reason.ifBlank { "XDis VNC refused the connection" })
            }
            val types = readN(input, count)
            if (!types.contains(SEC_NONE.toByte())) {
                throw IOException("XDis VNC requires a security type this client does not use")
            }
            out.write(SEC_NONE)
            out.flush()
            val result = readU32(input)
            if (result != 0L) {
                val reasonLength = readU32(input).coerceAtMost(4096).toInt()
                val reason = String(readN(input, reasonLength), Charsets.UTF_8)
                throw IOException(reason.ifBlank { "XDis VNC authentication failed" })
            }
        } else {
            out.write("RFB 003.003\n".toByteArray(Charsets.US_ASCII))
            out.flush()
            val security = readU32(input)
            if (security != 1L) throw IOException("XDis VNC requires unsupported security $security")
        }
        out.write(1) // shared desktop
        out.flush()
    }

    private fun sendPixelFormat(out: OutputStream) {
        val b = ByteArray(20)
        b[0] = MSG_SET_PIXEL_FORMAT.toByte()
        b[4] = 32 // bits per pixel
        b[5] = 24 // depth
        b[6] = 0 // little endian
        b[7] = 1 // true colour
        putU16(b, 8, 255) // red max
        putU16(b, 10, 255) // green max
        putU16(b, 12, 255) // blue max
        b[14] = 16 // red shift
        b[15] = 8 // green shift
        b[16] = 0 // blue shift
        writeLocked(out, b)
    }

    private fun sendEncodings(out: OutputStream) {
        val b = ByteArray(12)
        b[0] = MSG_SET_ENCODINGS.toByte()
        putU16(b, 2, 1)
        putU32(b, 4, ENCODING_RAW)
        writeLocked(out, b)
    }

    private fun sendUpdateRequest(out: OutputStream, incremental: Boolean, width: Int, height: Int) {
        val b = ByteArray(10)
        b[0] = MSG_FRAMEBUFFER_UPDATE_REQUEST.toByte()
        b[1] = if (incremental) 1 else 0
        putU16(b, 2, 0)
        putU16(b, 4, 0)
        putU16(b, 6, width)
        putU16(b, 8, height)
        writeLocked(out, b)
    }

    private fun write(bytes: ByteArray) {
        val out = output ?: return
        if (stopped) return
        try {
            writeLocked(out, bytes)
        } catch (e: IOException) {
            // The reader thread notices the closed socket and reconnects.
        }
    }

    private fun writeLocked(out: OutputStream, bytes: ByteArray) {
        synchronized(writeLock) {
            out.write(bytes)
            out.flush()
        }
    }

    private fun closeSocket() {
        try {
            socket?.close()
        } catch (e: IOException) {
            // already closed
        }
        socket = null
        output = null
    }

    private fun readU16(input: InputStream): Int {
        val hi = input.read()
        val lo = input.read()
        if (hi < 0 || lo < 0) throw EOFException("XDis VNC stream ended")
        return (hi shl 8) or lo
    }

    private fun readS32(input: InputStream): Int {
        val a = readU32(input)
        return a.toInt()
    }

    private fun readU32(input: InputStream): Long {
        var value = 0L
        for (i in 0 until 4) {
            val b = input.read()
            if (b < 0) throw EOFException("XDis VNC stream ended")
            value = (value shl 8) or b.toLong()
        }
        return value
    }

    private fun readN(input: InputStream, count: Int): ByteArray {
        val data = ByteArray(count)
        readFully(input, data)
        return data
    }

    private fun readFully(input: InputStream, data: ByteArray) {
        var offset = 0
        while (offset < data.size) {
            val n = input.read(data, offset, data.size - offset)
            if (n < 0) throw EOFException("XDis VNC stream ended")
            offset += n
        }
    }

    private fun skipFully(input: InputStream, count: Long) {
        var left = count
        val scratch = ByteArray(4096)
        while (left > 0) {
            val want = minOf(left, scratch.size.toLong()).toInt()
            val n = input.read(scratch, 0, want)
            if (n < 0) throw EOFException("XDis VNC stream ended")
            left -= n
        }
    }

    private fun putU16(b: ByteArray, offset: Int, value: Int) {
        b[offset] = ((value shr 8) and 0xFF).toByte()
        b[offset + 1] = (value and 0xFF).toByte()
    }

    private fun putU32(b: ByteArray, offset: Int, value: Int) {
        b[offset] = ((value shr 24) and 0xFF).toByte()
        b[offset + 1] = ((value shr 16) and 0xFF).toByte()
        b[offset + 2] = ((value shr 8) and 0xFF).toByte()
        b[offset + 3] = (value and 0xFF).toByte()
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 800
        private const val MAX_DIMENSION = 8192
        private const val SEC_NONE = 1
        private const val MSG_SET_PIXEL_FORMAT = 0
        private const val MSG_SET_ENCODINGS = 2
        private const val MSG_FRAMEBUFFER_UPDATE_REQUEST = 3
        private const val MSG_KEY_EVENT = 4
        private const val MSG_POINTER_EVENT = 5
        private const val MSG_FRAMEBUFFER_UPDATE = 0
        private const val MSG_SET_COLOUR_MAP = 1
        private const val MSG_BELL = 2
        private const val MSG_SERVER_CUT_TEXT = 3
        private const val ENCODING_RAW = 0
    }
}
