package com.hamseda.walkie

import com.hamseda.walkie.proto.FrameException
import com.hamseda.walkie.proto.FramedSocket
import com.hamseda.walkie.proto.Protocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.PipedInputStream
import java.io.PipedOutputStream

class FramedSocketTest {

    private fun pipe(): Triple<FramedSocket, FramedSocket, PipedOutputStream> {
        // a -> b direction
        val aOut = PipedOutputStream()
        val bIn = PipedInputStream(aOut)
        val a = FramedSocket.fromStreams(object : java.io.InputStream() {
            override fun read(): Int = -1 // a never reads
        }, aOut)
        val b = FramedSocket.fromStreams(bIn, object : java.io.OutputStream() {
            override fun write(b: Int) {}
        })
        return Triple(a, b, aOut)
    }

    @Test
    fun `write then read delivers the exact frame`() {
        val (a, b, _) = pipe()
        val payload = ByteArray(100) { it.toByte() }
        a.writeFrame(payload)
        val r = b.readFrame()
        assertTrue(r is FramedSocket.ReadResult.Frame)
        assertArrayEquals(payload, (r as FramedSocket.ReadResult.Frame).frame)
        a.close(); b.close()
    }

    @Test
    fun `multiple frames stay delimited`() {
        val (a, b, _) = pipe()
        repeat(5) { i -> a.writeFrame(byteArrayOf(i.toByte(), 1, 2, 3)) }
        repeat(5) { i ->
            val r = b.readFrame()
            assertTrue(r is FramedSocket.ReadResult.Frame)
            assertArrayEquals(
                byteArrayOf(i.toByte(), 1, 2, 3),
                (r as FramedSocket.ReadResult.Frame).frame,
            )
        }
        a.close(); b.close()
    }

    @Test
    fun `batched frames retain their individual length prefixes`() {
        val (a, b, _) = pipe()
        val frames = listOf(
            byteArrayOf(1, 2, 3),
            byteArrayOf(4, 5),
            byteArrayOf(6, 7, 8, 9),
        )
        a.writeFrames(frames)
        frames.forEach { expected ->
            val result = b.readFrame()
            assertTrue(result is FramedSocket.ReadResult.Frame)
            assertArrayEquals(expected, (result as FramedSocket.ReadResult.Frame).frame)
        }
        a.close(); b.close()
    }

    @Test
    fun `clean EOF is reported as Closed not an exception`() {
        val (a, b, aOut) = pipe()
        aOut.close() // peer closed its end
        val r = b.readFrame()
        assertTrue(r is FramedSocket.ReadResult.Closed)
        a.close(); b.close()
    }

    @Test
    fun `EOF immediately after the envelope header is a truncated frame`() {
        val rawOut = PipedOutputStream()
        val rawIn = PipedInputStream(rawOut)
        val b = FramedSocket.fromStreams(rawIn, object : java.io.OutputStream() {
            override fun write(x: Int) {}
        })
        rawOut.write(byteArrayOf(0, 0, 0, 50)) // claims a 50-byte payload
        rawOut.close() // no payload bytes arrive
        val result = b.readFrame()
        assertTrue(result is FramedSocket.ReadResult.Error)
        assertTrue((result as FramedSocket.ReadResult.Error).cause is java.io.EOFException)
        b.close()
    }

    @Test
    fun `oversized envelope length is rejected`() {
        val rawOut = PipedOutputStream()
        val rawIn = PipedInputStream(rawOut)
        val b = FramedSocket.fromStreams(rawIn, object : java.io.OutputStream() {
            override fun write(x: Int) {}
        })
        // Envelope claims more than MAX_FRAME bytes.
        val evil = byteArrayOf(0x7F, 0x7F, 0x7F, 0x7F.toByte())
        rawOut.write(evil)
        rawOut.flush()
        assertThrows(FrameException::class.java) { b.readFrame() }
        b.close()
    }

    @Test
    fun `truncated frame surfaces as Error`() {
        val rawOut = PipedOutputStream()
        val rawIn = PipedInputStream(rawOut)
        val b = FramedSocket.fromStreams(rawIn, object : java.io.OutputStream() {
            override fun write(x: Int) {}
        })
        rawOut.write(byteArrayOf(0, 0, 0, 50)) // claims 50 bytes
        rawOut.write(ByteArray(10)) // delivers only 10, then EOF
        rawOut.close()
        val r = b.readFrame()
        assertTrue(r is FramedSocket.ReadResult.Error)
        b.close()
    }

    @Test
    fun `empty frame write is rejected`() {
        val (a, b, _) = pipe()
        assertThrows(IllegalArgumentException::class.java) {
            a.writeFrame(ByteArray(0))
        }
        a.close(); b.close()
    }

    @Test
    fun `oversized write is rejected`() {
        val (a, b, _) = pipe()
        assertThrows(IllegalArgumentException::class.java) {
            a.writeFrame(ByteArray(Protocol.MAX_FRAME + 1))
        }
        a.close(); b.close()
    }

    @Test
    fun `stream that only returns zero bytes errors instead of spinning`() {
        // Some Bluetooth stacks violate the InputStream contract and
        // return 0 with len > 0; readFrame must give up (bounded), not
        // busy-loop at 100% CPU while the peer stays silent.
        val zeroStream = object : java.io.InputStream() {
            override fun read(): Int = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int = 0
        }
        val socket = FramedSocket.fromStreams(zeroStream, object : java.io.OutputStream() {
            override fun write(b: Int) {}
        })
        val started = System.nanoTime()
        val result = socket.readFrame()
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(result is FramedSocket.ReadResult.Error)
        assertTrue("zero-read guard must be bounded, took ${elapsedMs}ms", elapsedMs < 10_000)
        socket.close()
    }

    @Test
    fun `occasional zero reads do not break a valid frame`() {
        val frame = byteArrayOf(9, 8, 7)
        val envelope = java.nio.ByteBuffer.allocate(4 + frame.size)
            .order(java.nio.ByteOrder.BIG_ENDIAN)
            .putInt(frame.size).put(frame).array()
        var zeroReadsLeft = 3
        var pos = 0
        val flaky = object : java.io.InputStream() {
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (zeroReadsLeft > 0) {
                    zeroReadsLeft--
                    return 0
                }
                if (pos >= envelope.size) return -1
                val n = minOf(len, envelope.size - pos)
                envelope.copyInto(b, off, pos, pos + n)
                pos += n
                return n
            }
        }
        val socket = FramedSocket.fromStreams(flaky, object : java.io.OutputStream() {
            override fun write(b: Int) {}
        })
        val result = socket.readFrame()
        assertTrue(result is FramedSocket.ReadResult.Frame)
        assertArrayEquals(frame, (result as FramedSocket.ReadResult.Frame).frame)
        socket.close()
    }
}
