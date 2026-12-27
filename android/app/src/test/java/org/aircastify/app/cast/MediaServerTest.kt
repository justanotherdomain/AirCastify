package org.aircastify.app.cast

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

internal class Bytes(count: Int, override val contentType: String = "video/x-matroska") : FileSource {
    val bytes = ByteArray(count) { (it * 31).toByte() }
    override val size get() = bytes.size.toLong()
    override fun open(offset: Long): InputStream = ByteArrayInputStream(bytes, offset.toInt(), bytes.size)
}

internal class Response(val status: Int, val headers: Map<String, String>, val body: ByteArray)

/** A bare client, so that nothing hides what is on the wire. */
internal fun request(url: String, method: String = "GET", range: String? = null): Socket = URL(url).let {
    Socket(it.host, it.port).apply {
        soTimeout = 10_000
        getOutputStream().write("$method ${it.path} HTTP/1.1\r\nHost: tv\r\n${range?.let { "Range: $it\r\n" } ?: ""}getCaptionInfo.sec: 1\r\n\r\n".toByteArray())
    }
}

internal fun get(url: String, method: String = "GET", range: String? = null): Response = request(url, method, range).use { answer(it) }

private fun answer(socket: Socket): Response {
    val (head, body) = socket.getInputStream().readBytes().let { all ->
        val end = String(all, Charsets.ISO_8859_1).indexOf("\r\n\r\n")
        String(all, 0, end) to all.copyOfRange(end + 4, all.size)
    }
    val lines = head.split("\r\n")
    return Response(lines[0].split(" ")[1].toInt(), lines.drop(1).associate { it.substringBefore(": ").lowercase() to it.substringAfter(": ") }, body)
}

/** Produces [limit] bytes, then ends or, like a stalled download, waits until it is closed. */
private class Producer(private val limit: Long, private val stalls: Boolean = false) : LiveStream {
    val closes = AtomicInteger()
    val closed = CountDownLatch(1)
    private var sent = 0L
    override val input = object : InputStream() {
        override fun read() = throw UnsupportedOperationException()
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (closed.count == 0L) return -1
            if (sent >= limit) {
                if (stalls) closed.await()
                return -1
            }
            val count = minOf(length.toLong(), limit - sent, 1000).toInt()
            buffer.fill(7, offset, offset + count)
            sent += count
            return count
        }
    }

    override fun close() {
        closes.incrementAndGet()
        closed.countDown()
    }

    fun assertClosedOnce() {
        assertTrue(closed.await(5, TimeUnit.SECONDS))
        Thread.sleep(50)
        assertEquals(1, closes.get())
    }
}

class MediaServerTest {
    private val server = MediaServer()
    private val host = "127.0.0.1"

    @After fun close() = server.close()

    /** Reads until the server hangs up, which some systems report as an error. */
    private fun drain(socket: Socket): Long {
        val buffer = ByteArray(65_536)
        var total = 0L
        try {
            while (true) total += socket.getInputStream().read(buffer).also { if (it < 0) return total }
        } catch (error: java.net.SocketTimeoutException) {
            throw AssertionError("The connection is still open", error)
        } catch (_: IOException) {
            return total
        }
    }

    @Test fun ranges() {
        fun parse(header: String) = MediaServer.parseRange(header, 10)
        assertEquals(0L..9L, parse("bytes=0-"))
        assertEquals(2L..4L, parse("bytes=2-4"))
        assertEquals(5L..9L, parse("bytes=5-99"))
        assertEquals(7L..9L, parse("bytes=-3"))
        assertEquals(0L..9L, parse("bytes=-99"))
        for (bad in listOf("bytes=10-", "bytes=4-2", "bytes=x-", "bytes=-0", "bytes=-", "bytes=0-1,3-4", "lines=1-2")) assertNull(bad, parse(bad))
        assertNull(MediaServer.parseRange("bytes=0-", 0))
    }

    @Test fun sendsFiles() = runBlocking {
        val source = Bytes(3_000_000)
        val (url, noSubtitles) = server.publish(source, null, host)
        assertNull(noSubtitles)
        val whole = get(url)
        assertEquals(200, whole.status)
        assertArrayEquals(source.bytes, whole.body)
        assertEquals(mapOf(
            "content-type" to "video/x-matroska",
            "accept-ranges" to "bytes",
            "transfermode.dlna.org" to "Streaming",
            "contentfeatures.dlna.org" to "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000",
            "content-length" to "3000000",
            "connection" to "close",
        ), whole.headers)

        val part = get(url, range = "bytes=1500000-1500099")
        assertEquals(206, part.status)
        assertEquals("bytes 1500000-1500099/3000000", part.headers["content-range"])
        assertArrayEquals(source.bytes.copyOfRange(1_500_000, 1_500_100), part.body)

        val refused = get(url, range = "bytes=3000000-")
        assertEquals(416, refused.status)
        assertEquals("bytes */3000000", refused.headers["content-range"])

        val head = get(url, "HEAD")
        assertEquals(whole.headers, head.headers)
        assertEquals(0, head.body.size)
        assertEquals("bytes 0-9/3000000", get(url, "HEAD", "bytes=0-9").headers["content-range"])
        assertEquals(405, get(url, "POST").status)
    }

    @Test fun needsTheToken() = runBlocking {
        val first = server.publish(Bytes(10), null, host).video
        assertEquals(404, get("http://${URL(first).authority}/video.mkv").status)
        val second = server.publish(Bytes(10), null, host).video
        assertEquals("the port stays", URL(first).port, URL(second).port)
        assertNotEquals(first, second)
        assertEquals(404, get(first).status)
        assertEquals(200, get(second).status)
        server.unpublish()
        assertEquals(404, get(second).status)
    }

    @Test fun offersSeveralFilesOnThisDeviceOnly() = runBlocking {
        MediaServer(InetAddress.getByName(host)).use { local ->
            val (first, second) = List(2) { Bytes(10 + it) }
            val urls = listOf(local.add(first, "Il film è qui.MKV", host), local.add(second, "", host))
            assertTrue(urls[0].endsWith("/Il_film___qui.MKV"))
            assertArrayEquals(first.bytes, get(urls[0]).body)
            assertArrayEquals(second.bytes, get(urls[1]).body)
            val outside = NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }.filter { !it.isLoopbackAddress }
            for (address in outside) assertThrows(IOException::class.java) { Socket(address, URL(urls[0]).port).close() }
            local.unpublish()
            assertEquals(404, get(urls[0]).status)
        }
    }

    @Test fun announcesSubtitles() = runBlocking {
        val (video, subtitles) = server.publish(Bytes(10), Bytes(20, "application/x-subrip"), host)
        assertEquals(subtitles, get(video, "HEAD").headers["captioninfo.sec"])
        val srt = get(subtitles!!)
        assertEquals("application/x-subrip", srt.headers["content-type"])
        assertEquals(20, srt.body.size)
    }

    @Test fun parallelRanges() = runBlocking {
        val source = Bytes(8_000_000)
        val url = server.publish(source, null, host).video
        val parts = (0 until 16).map { index ->
            async(Dispatchers.IO) { get(url, range = "bytes=${index * 500_000}-${index * 500_000 + 499_999}").body }
        }.awaitAll()
        assertArrayEquals(source.bytes, parts.reduce(ByteArray::plus))
    }

    @Test fun aStalledClientDoesNotHoldUpOthers() = runBlocking {
        val source = Bytes(50_000_000)
        val url = server.publish(source, null, host).video
        request(url).use { stalled ->
            Thread.sleep(300)  // its buffers fill up
            assertArrayEquals(source.bytes, get(url).body)
            assertArrayEquals(source.bytes, answer(stalled).body)
        }
    }

    @Test fun unpublishEndsDownloads() = runBlocking {
        val url = server.publish(Bytes(50_000_000), null, host).video
        request(url).use {
            Thread.sleep(300)
            server.unpublish()
            assertTrue(drain(it) < 50_000_000)
        }
    }

    @Test fun limitsConnections() = runBlocking {
        val url = server.publish(Bytes(10), null, host).video
        val idle = List(32) { Socket(host, URL(url).port) }
        Thread.sleep(300)
        Socket(host, URL(url).port).use {
            it.soTimeout = 2000
            assertEquals(0, drain(it))
        }
        idle.forEach(Socket::close)
        Thread.sleep(300)
        assertEquals(200, get(url).status)
    }

    @Test fun survivesABrokenSource() = runBlocking {
        val url = server.publish(object : FileSource {
            override val size = 10L
            override val contentType = "video/x-matroska"
            override fun open(offset: Long): InputStream = throw SecurityException("permission lost")
        }, null, host).video
        assertEquals(404, get(url).status)
        assertEquals(500, get(server.publishLive({ throw IOException("no ffmpeg") }, host)).status)
    }

    @Test fun sendsLiveStreams() = runBlocking {
        val producers = mutableListOf<Producer>()
        val url = server.publishLive({ Producer(5_000_000).also { producers += it } }, host)
        val live = get(url, range = "bytes=0-")
        assertEquals(200, live.status)
        assertEquals(5_000_000, live.body.size)
        assertEquals(mapOf(
            "content-type" to "video/x-matroska",
            "transfermode.dlna.org" to "Streaming",
            "contentfeatures.dlna.org" to "DLNA.ORG_OP=00;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=01700000000000000000000000000000",
            "connection" to "close",
        ), live.headers)
        producers.single().assertClosedOnce()
        assertEquals(416, get(url, range = "bytes=500-").status)
        assertEquals(live.headers, get(url, "HEAD").headers)
        assertEquals("only a GET starts the producer", 1, producers.size)
    }

    @Test fun disconnectingEndsTheLiveStream() = runBlocking {
        val producer = Producer(Long.MAX_VALUE)
        val url = server.publishLive({ producer }, host)
        request(url).use { it.getInputStream().read(ByteArray(1000)) }
        producer.assertClosedOnce()
    }

    @Test fun unpublishEndsTheLiveStream() = runBlocking {
        for (end in listOf<suspend () -> Unit>({ server.unpublish() }, { server.publish(Bytes(10), null, host) })) {
            for (producer in listOf(Producer(5000, stalls = true), Producer(Long.MAX_VALUE))) {
                val url = server.publishLive({ producer }, host)
                request(url).use {
                    it.getInputStream().read()
                    Thread.sleep(200)
                    end()
                    producer.assertClosedOnce()
                    drain(it)
                }
            }
        }
    }

    @Test fun unpublishWhileALiveStreamStarts() = runBlocking {
        val producer = Producer(Long.MAX_VALUE)
        val (starting, go) = CountDownLatch(1) to CountDownLatch(1)
        val url = server.publishLive({
            starting.countDown()
            go.await()
            producer
        }, host)
        request(url).use {
            starting.await()
            server.unpublish()
            go.countDown()
            producer.assertClosedOnce()
            assertEquals(0, drain(it))
        }
    }
}
