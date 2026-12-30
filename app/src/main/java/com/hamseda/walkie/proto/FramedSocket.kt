package com.hamseda.walkie.proto

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Length-prefixed frame transport over a connected byte stream.
 *
 * Each datagram on the wire is `uint32-be length || frame bytes`.
 * Shared by the Wi-Fi Direct (TCP socket) and Bluetooth Classic (RFCOMM
 * socket stream) transports so framing, size validation, and disconnect
 * detection behave identically on both.
 *
 * Disconnect detection: a clean peer close surfaces as `InputStream.read()`
 * returning -1 (EOF) — this is checked explicitly and reported as
 * [ReadResult.Closed], because some stacks deliver EOF without throwing.
 * Any other [IOException] is reported as [ReadResult.Error]; the caller
 * decides whether to retry or tear down. The one exception is a
 * [SocketTimeoutException] mid-read: it consumes no bytes, so [readExactly]
 * resumes the partial read instead of erroring — discarding it would
 * desync the length-prefixed stream and kill a recoverable session.
 */
class FramedSocket(
    private val input: InputStream,
    private val output: OutputStream,
    private val onClosed: (() -> Unit)? = null,
) {
    private val closed = AtomicBoolean(false)
    private val writeLock = Any()

    /**
     * Monotonic timestamp (System.nanoTime()) of the last successful socket
     * read; 0 if nothing has been read yet. Transports use it for dead-peer
     * idle detection: a peer that stops sending without closing the socket
     * would otherwise look alive forever.
     */
    @Volatile
    var lastReadAtNanos: Long = 0L
        private set

    sealed interface ReadResult {
        data class Frame(val frame: ByteArray) : ReadResult
        /** Peer performed an orderly shutdown (read() returned -1). */
        data object Closed : ReadResult
        data class Error(val cause: IOException) : ReadResult
    }

    /** Sends one frame (already-encoded [Frame] bytes). Thread-safe. */
    @Throws(IOException::class)
    fun writeFrame(frameBytes: ByteArray) {
        if (closed.get()) throw IOException("socket closed")
        require(frameBytes.isNotEmpty() && frameBytes.size <= Protocol.MAX_FRAME) {
            "frame size out of bounds: ${frameBytes.size}"
        }
        val envelope = ByteBuffer.allocate(4 + frameBytes.size)
            .order(ByteOrder.BIG_ENDIAN)
        envelope.putInt(frameBytes.size)
        envelope.put(frameBytes)
        try {
            synchronized(writeLock) {
                if (closed.get()) throw IOException("socket closed")
                output.write(envelope.array())
                output.flush()
            }
        } finally {
            // Match writeFrames(): the envelope copy (which for handshake
            // frames carries commitment-salt/signature material) does not
            // linger in the heap after the write.
            envelope.array().fill(0)
        }
    }

    /**
     * Sends a bounded group of complete frames in a single stream write.
     * Each frame retains its own 4-byte length prefix, so the peer's existing
     * readFrame() loop observes exactly the same protocol frames and ordering.
     */
    @Throws(IOException::class)
    fun writeFrames(frames: List<ByteArray>) {
        if (frames.isEmpty()) return
        require(frames.size <= MAX_BATCH_FRAMES) {
            "too many frames in one write: ${frames.size}"
        }
        if (closed.get()) throw IOException("socket closed")

        var totalBytes = 0
        for (frame in frames) {
            require(frame.isNotEmpty() && frame.size <= Protocol.MAX_FRAME) {
                "frame size out of bounds: ${frame.size}"
            }
            totalBytes += 4 + frame.size
        }

        val batch = ByteArray(totalBytes)
        try {
            val envelope = ByteBuffer.wrap(batch).order(ByteOrder.BIG_ENDIAN)
            for (frame in frames) {
                envelope.putInt(frame.size)
                envelope.put(frame)
            }
            synchronized(writeLock) {
                if (closed.get()) throw IOException("socket closed")
                output.write(batch)
                output.flush()
            }
        } finally {
            batch.fill(0)
        }
    }

    /**
     * Reads one length-prefixed frame.
     * Returns [ReadResult.Closed] on clean EOF, [ReadResult.Error] on I/O
     * failure, and throws [FrameException] for malformed/oversized envelopes
     * (protocol violation — the caller should drop the connection).
     */
    fun readFrame(): ReadResult {
        if (closed.get()) return ReadResult.Closed
        return try {
            val lenBytes = readExactly(4) ?: return ReadResult.Closed
            val length = ByteBuffer.wrap(lenBytes).order(ByteOrder.BIG_ENDIAN).int
            if (length <= 0 || length > Protocol.MAX_FRAME) {
                throw FrameException("envelope length out of bounds: $length")
            }
            // Once a valid length prefix has arrived, EOF before the declared
            // payload is complete is truncation, even when zero payload bytes
            // were received. It must not be mistaken for a clean frame-boundary
            // close, or the peer can silently truncate the final frame.
            val frame = readExactly(length)
                ?: throw EOFException("truncated frame: got 0 of $length bytes before EOF")
            ReadResult.Frame(frame)
        } catch (e: FrameException) {
            throw e
        } catch (e: IOException) {
            ReadResult.Error(e)
        }
    }

    /**
     * Reads exactly [n] bytes, or returns null if EOF is hit before any byte
     * could be read at the current position. A mid-frame EOF throws
     * [EOFException] (truncated peer stream = protocol error).
     *
     * A [SocketTimeoutException] (Wi-Fi Direct's SO_TIMEOUT) consumes no
     * bytes, so the partial read is resumed instead of discarded — discarding
     * would desync the length-prefixed stream and kill a recoverable session.
     */
    private fun readExactly(n: Int): ByteArray? {
        val buf = ByteArray(n)
        var off = 0
        var consecutiveZeroReads = 0
        while (off < n) {
            val r = try {
                input.read(buf, off, n - off)
            } catch (e: SocketTimeoutException) {
                continue // idle timeout: no bytes consumed, keep `off`
            }
            if (r == -1) {
                if (off == 0) return null // clean EOF at a frame boundary
                throw EOFException("truncated frame: got $off of $n bytes before EOF")
            }
            if (r == 0) {
                // InputStream's contract says a read with len > 0 blocks
                // until data, EOF, or an exception — but some Bluetooth
                // stacks return 0 instead. Spinning on that would burn a
                // core at 100% for as long as the peer stays silent, so
                // back off briefly and give up after a bounded run: a
                // stream that only ever returns 0 is broken, not idle.
                if (++consecutiveZeroReads > MAX_CONSECUTIVE_ZERO_READS) {
                    throw IOException("stream returned 0 bytes repeatedly")
                }
                try {
                    Thread.sleep(ZERO_READ_BACKOFF_MS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("interrupted while reading frame", e)
                }
                continue
            }
            consecutiveZeroReads = 0
            off += r
            lastReadAtNanos = System.nanoTime()
        }
        return buf
    }

    fun close() {
        if (closed.compareAndSet(false, true)) {
            try { input.close() } catch (_: IOException) {}
            try { output.close() } catch (_: IOException) {}
            try { onClosed?.invoke() } catch (_: Exception) {}
        }
    }

    companion object {
        private const val MAX_BATCH_FRAMES = 8
        /** ~1 s of consecutive 0-byte reads before the stream is declared broken. */
        private const val MAX_CONSECUTIVE_ZERO_READS = 1_000
        private const val ZERO_READ_BACKOFF_MS = 1L

        /** Wraps a connected TCP [Socket] with the configured timeouts. */
        fun fromTcpSocket(socket: Socket, onClosed: (() -> Unit)? = null): FramedSocket {
            socket.soTimeout = Protocol.SOCKET_TIMEOUT_MS
            socket.tcpNoDelay = true
            return FramedSocket(socket.inputStream, socket.outputStream, onClosed)
        }

        /**
         * Wraps Bluetooth RFCOMM streams. RFCOMM streams do not support
         * SO_TIMEOUT; callers should read on a dedicated thread and close
         * the socket to unblock a pending read.
         */
        fun fromStreams(input: InputStream, output: OutputStream, onClosed: (() -> Unit)? = null) =
            FramedSocket(input, output, onClosed)
    }

}
