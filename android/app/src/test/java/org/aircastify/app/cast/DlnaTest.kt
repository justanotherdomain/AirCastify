package org.aircastify.app.cast

import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.system.measureTimeMillis
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

private const val ORIGIN = "http://10.0.0.2:9197/dmr"

private fun service(type: String, control: String) =
    "<service><serviceType>urn:schemas-upnp-org:service:$type:1</serviceType><controlURL>$control</controlURL></service>"

private fun description(services: String, name: String = "Den", before: String = "") =
    "$before<root xmlns=\"urn:schemas-upnp-org:device-1-0\"><device><friendlyName>$name</friendlyName><serviceList>$services</serviceList></device></root>".toByteArray()

/** A TV on this computer: a description, a SOAP endpoint that keeps state, and discovery replies. */
private class FakeTv(val name: String = "Den") : AutoCloseable {
    class Call(val action: String, val head: String, val body: String)

    private val loopback = InetAddress.getByName("127.0.0.1")
    private val server = ServerSocket(0, 50, loopback)
    private val udp = DatagramSocket(0, loopback)
    val origin = "http://127.0.0.1:${server.localPort}"
    val discovery = InetSocketAddress(loopback, udp.localPort)
    val television = Television("$origin/dmr", name, "$origin/control", "$origin/volume")
    val calls = CopyOnWriteArrayList<Call>()
    val searches = CopyOnWriteArrayList<String>()
    var locations = listOf("$origin/dmr")
    var describe = { description(service("RenderingControl", "/volume") + service("AVTransport", "control"), name) }
    @Volatile var fault: String? = null
    @Volatile var chunked = false
    @Volatile var state = "NO_MEDIA_PRESENT"
    @Volatile var position = "0:00:00"
    @Volatile var volume = 20

    init {
        thread(isDaemon = true) {
            while (true) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                thread(isDaemon = true) { runCatching { socket.use(::serve) } }
            }
        }
        thread(isDaemon = true) {
            val packet = DatagramPacket(ByteArray(2048), 2048)
            while (true) {
                try { udp.receive(packet) } catch (_: IOException) { break }
                searches += String(packet.data, 0, packet.length)
                for (location in locations) {
                    val reply = "HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nLocation: $location\r\nST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n".toByteArray()
                    udp.send(DatagramPacket(reply, reply.size, packet.socketAddress))
                }
            }
        }
    }

    private fun serve(socket: Socket) {
        val (head, body) = readRequest(socket.getInputStream())
        val (status, reply) = if (head.startsWith("GET /dmr ")) 200 to String(describe()) else answer(head, body)
        val bytes = reply.toByteArray()
        val out = socket.getOutputStream()
        if (chunked) {
            out.write("HTTP/1.1 $status X\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray())
            bytes.toList().chunked(100).forEach { out.write("${it.size.toString(16)};x=y\r\n".toByteArray() + it.toByteArray() + "\r\n".toByteArray()) }
            out.write("0\r\n\r\n".toByteArray())
        } else {
            out.write("HTTP/1.1 $status X\r\nCONTENT-LENGTH: ${bytes.size}\r\n\r\n".toByteArray() + bytes)
        }
        // Like many TVs, leaves the connection open and expects the other side to close it
        socket.getInputStream().read()
    }

    private fun answer(head: String, body: String): Pair<Int, String> {
        val action = Regex("SOAPACTION: \"urn:schemas-upnp-org:service:\\w+:1#(\\w+)\"").find(head)!!.groupValues[1]
        calls += Call(action, head, body)
        fault?.let {
            return 500 to "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><s:Fault><detail><UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\"><errorCode>701</errorCode><errorDescription>$it</errorDescription></UPnPError></detail></s:Fault></s:Body></s:Envelope>"
        }
        val xml = Dlna.parse(body.toByteArray())!!
        fun argument(name: String) = xml.getElementsByTagName(name).item(0).textContent
        var result = ""
        when (action) {
            "SetAVTransportURI" -> state = "STOPPED"
            "Play" -> state = "PLAYING"
            "Pause" -> state = "PAUSED_PLAYBACK"
            "Stop" -> state = "STOPPED"
            "Seek" -> position = argument("Target")
            "GetTransportInfo" -> result = "<CurrentTransportState>$state</CurrentTransportState>"
            "GetPositionInfo" -> result = "<RelTime>$position</RelTime>"
            "GetVolume" -> result = "<CurrentVolume>$volume</CurrentVolume>"
            "SetVolume" -> volume = argument("DesiredVolume").toInt()
        }
        return 200 to "<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><u:${action}Response xmlns:u=\"urn:x\">$result</u:${action}Response></s:Body></s:Envelope>"
    }

    override fun close() {
        server.close()
        udp.close()
    }
}

private fun readRequest(input: InputStream): Pair<String, String> {
    val head = StringBuilder()
    while (!head.endsWith("\r\n\r\n")) head.append(input.read().also { if (it < 0) throw IOException() }.toChar())
    val body = ByteArray(Regex("Content-Length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0)
    var count = 0
    while (count < body.size) count += input.read(body, count, body.size - count)
    return head.toString() to String(body)
}

class DlnaTest {
    private suspend fun refusal(action: suspend () -> Unit): String {
        try { action() } catch (error: CastError) { return error.message!! }
        throw AssertionError("no CastError")
    }

    @Test fun clock() {
        assertEquals("00:20:00", Dlna.clock(1200.0))
        assertEquals("00:00:00", Dlna.clock(-3.0))
        assertEquals(1200.5, Dlna.seconds("0:20:00.500")!!, 0.0)
        assertNull(Dlna.seconds("NOT_IMPLEMENTED"))
        assertNull(Dlna.seconds("NaN:0:0"))
    }

    @Test fun clockIgnoresThePhonesLanguage() {
        val before = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("ar-EG-u-nu-arab"))
            assertEquals("01:02:03", Dlna.clock(3723.0))
        } finally {
            java.util.Locale.setDefault(before)
        }
    }

    @Test fun discoveryReply() {
        assertEquals(9197, Dlna.location("HTTP/1.1 200 OK\r\nLocation: http://10.0.0.2:9197/dmr\r\n\r\n")?.port)
        for (bad in listOf("file:///etc/passwd", "http://10.0.0.2:99999/", "http://10.0.0.2/a b", "nonsense")) {
            assertNull(bad, Dlna.location("HTTP/1.1 200 OK\r\nLOCATION: $bad\r\n\r\n"))
        }
    }

    @Test fun televisionDescription() {
        val tv = Dlna.parseDescription(description(service("AVTransport", "/control") + service("RenderingControl", "volume")), ORIGIN)
        assertEquals(Television(ORIGIN, "Den", "http://10.0.0.2:9197/control", "http://10.0.0.2:9197/volume"), tv)
        assertNull(Dlna.parseDescription(description(service("AVTransport", "/control")), ORIGIN)!!.rendering)
        assertNull(Dlna.parseDescription(description(service("RenderingControl", "/volume")), ORIGIN))
        assertNull(Dlna.parseDescription("not xml".toByteArray(), ORIGIN))
    }

    @Test fun controlAddressOnAnotherHostIsRejected() {
        assertNull(Dlna.parseDescription(description(service("AVTransport", "http://evil.example/x")), ORIGIN))
        assertNull(Dlna.parseDescription(description(service("AVTransport", "/x") + service("RenderingControl", "http://evil.example/x")), ORIGIN)!!.rendering)
    }

    @Test fun doctypeIsRefused() {
        val file = java.io.File.createTempFile("secret", ".txt").apply { writeText("SECRET"); deleteOnExit() }
        val doctype = "<?xml version=\"1.0\"?><!DOCTYPE root [<!ENTITY x SYSTEM \"${file.toURI()}\">]>"
        val hostile = description(service("AVTransport", "/control"), "&x;", doctype)
        assertNull(Dlna.parseDescription(hostile, ORIGIN))
        assertNull(Dlna.parseDescription(String(hostile).toByteArray(Charsets.UTF_16), ORIGIN))
        assertNotNull(Dlna.parseDescription(description(service("AVTransport", "/control"), before = "\uFEFF<?xml version=\"1.0\"?>"), ORIGIN))
    }

    @Test fun metadataIsValidXml() {
        val title = "Salt & \"<Pepper>\""
        val xml = Dlna.parse(Dlna.metadata(ORIGIN, "$ORIGIN?a=1&b=2", title, live = true).toByteArray())!!
        assertEquals(title, xml.getElementsByTagName("dc:title").item(0).textContent)
        assertEquals("$ORIGIN?a=1&b=2", xml.getElementsByTagName("sec:CaptionInfoEx").item(0).textContent)
        assertEquals("http-get:*:video/x-matroska:DLNA.ORG_OP=00;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=01700000000000000000000000000000",
                     xml.getElementsByTagName("res").item(0).attributes.getNamedItem("protocolInfo").nodeValue)
    }

    @Test fun findsTheTelevision() = runBlocking {
        FakeTv("Kitchen").use { tv ->
            // The second reply names a host that is not the sender's address
            tv.locations = listOf("${tv.origin}/dmr", "${tv.origin.replace("127.0.0.1", "localhost")}/dmr")
            var bound = 0
            assertEquals(listOf(tv.television), Dlna.discover(tv.discovery) { bound++ })
            assertEquals(1, bound)
            assertEquals(3, tv.searches.size)
            assertEquals("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n", tv.searches[0])
        }
    }

    @Test fun ignoresHostileDescriptions() = runBlocking {
        FakeTv().use { tv ->
            tv.describe = { description(service("AVTransport", "/control"), before = "<!DOCTYPE root [<!ENTITY x \"y\">]>") }
            assertEquals(emptyList<Television>(), Dlna.discover(tv.discovery))
            tv.describe = { description(service("AVTransport", "/control"), "x".repeat(2_000_000)) }
            assertEquals(emptyList<Television>(), Dlna.discover(tv.discovery))
        }
    }

    @Test fun reportsABlockedNetwork() = runBlocking {
        try {
            Dlna.discover { throw IOException("EPERM") }
            fail()
        } catch (_: NetworkBlocked) {}
    }

    @Test fun controlsTheTelevision() = runBlocking {
        FakeTv().use { fake ->
            val tv = fake.television
            Dlna.load(tv, "http://10.0.0.1:5/a/video.mkv", "http://10.0.0.1:5/a/subtitles.srt", "Tom & <Jerry>", live = false)
            assertEquals(listOf("SetAVTransportURI", "Play"), fake.calls.map { it.action })
            val load = fake.calls[0]
            assertTrue(load.head.startsWith("POST /control HTTP/1.1\r\n"))
            assertTrue(load.head.contains("\r\nSOAPACTION: \"urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI\"\r\n"))
            assertTrue(load.head.contains("\r\nContent-Type: text/xml; charset=\"utf-8\"\r\n"))
            val xml = Dlna.parse(load.body.toByteArray())!!
            assertEquals("http://10.0.0.1:5/a/video.mkv", xml.getElementsByTagName("CurrentURI").item(0).textContent)
            assertEquals(Dlna.metadata("http://10.0.0.1:5/a/video.mkv", "http://10.0.0.1:5/a/subtitles.srt", "Tom & <Jerry>", live = false),
                         xml.getElementsByTagName("CurrentURIMetaData").item(0).textContent)

            Dlna.seek(tv, 3723.9)
            assertTrue(fake.calls.last().body.contains("<InstanceID>0</InstanceID><Unit>REL_TIME</Unit><Target>01:02:03</Target>"))
            assertEquals(Dlna.Status("PLAYING", 3723.0), Dlna.status(tv))
            Dlna.pause(tv)
            assertEquals("PAUSED_PLAYBACK", Dlna.status(tv).state)
            fake.position = "NOT_IMPLEMENTED"
            fake.chunked = true
            assertEquals(Dlna.Status("PAUSED_PLAYBACK", 0.0), Dlna.status(tv))

            assertEquals(0.2, Dlna.volume(tv)!!, 0.0)
            Dlna.setVolume(tv, 0.355)
            assertEquals(36, fake.volume)
            assertTrue(fake.calls.last().head.startsWith("POST /volume "))
            assertTrue(fake.calls.last().body.contains("<u:SetVolume xmlns:u=\"urn:schemas-upnp-org:service:RenderingControl:1\"><InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>36</DesiredVolume>"))
            Dlna.setVolume(tv, 7.0)
            assertEquals(100, fake.volume)
            assertNull(Dlna.volume(tv.copy(rendering = null)))
            refusal { Dlna.setVolume(tv.copy(rendering = null), 0.5) }

            Dlna.stop(tv)
            assertEquals("STOPPED", Dlna.status(tv).state)
            assertEquals("127.0.0.1", Dlna.localAddress(tv))
        }
    }

    @Test fun explainsFailures() = runBlocking {
        val fake = FakeTv()
        fake.fault = "Transition not available"
        assertEquals("The TV refused “Play”: Transition not available", refusal { Dlna.play(fake.television) })
        fake.fault = "<b/>".repeat(300_000)
        assertEquals("The TV did not answer.", refusal { Dlna.play(fake.television) })
        fake.close()
        assertEquals("The TV did not answer.", refusal { Dlna.play(fake.television) })
    }

    @Test fun televisionPullsThePublishedFile() = runBlocking {
        FakeTv().use { fake ->
            MediaServer().use { server ->
                val source = Bytes(3_000_000)
                val published = server.publish(source, Bytes(50, "application/x-subrip"), Dlna.localAddress(fake.television))
                Dlna.load(fake.television, published.video, published.subtitles, "Film", live = false)
                val url = Dlna.parse(fake.calls[0].body.toByteArray())!!.getElementsByTagName("CurrentURI").item(0).textContent
                assertEquals(3_000_000, get(url, "HEAD").headers["content-length"]?.toInt())
                val start = get(url, range = "bytes=0-999999")
                val rest = get(url, range = "bytes=1000000-")
                assertEquals(206, rest.status)
                assertArrayEquals(source.bytes, start.body + rest.body)
            }
        }
    }

    @Test fun theSearchCanLeaveThroughOneInterface() = runBlocking {
        FakeTv().use { fake ->
            val loopback = NetworkInterface.getByInetAddress(InetAddress.getByName("127.0.0.1"))
            var chosen: NetworkInterface? = null
            Dlna.discover(fake.discovery) { (it as MulticastSocket).networkInterface = loopback; chosen = it.networkInterface }
            assertEquals(loopback, chosen)
        }
    }

    @Test fun tiesEveryConnectionToTheLocalNetwork() = runBlocking {
        FakeTv().use { fake ->
            var tied = 0
            Dlna.bindSocket = { assertFalse(it.isConnected); tied++ }
            try { Dlna.status(fake.television) } finally { Dlna.bindSocket = {} }
            assertEquals(2, tied)
        }
    }

    @Test fun cancellingStopsWaitingForAReply() = runBlocking {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { silent ->
            val closed = CountDownLatch(1)
            thread(isDaemon = true) {
                val input = silent.accept().getInputStream()
                try { while (input.read() >= 0) Unit } catch (_: IOException) {}
                closed.countDown()
            }
            cancelsPromptly { Dlna.play(television(silent)) }
            assertTrue(closed.await(1, TimeUnit.SECONDS))
        }
    }

    @Test fun cancellingStopsConnecting() = runBlocking {
        // Nothing accepts, so once the queue is full new connections hang
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { full ->
            val waiting = List(4) { Socket().apply { runCatching { connect(full.localSocketAddress, 200) } } }
            cancelsPromptly { Dlna.play(television(full)) }
            waiting.forEach(Socket::close)
        }
    }

    @Test fun cancellingStopsDiscovery() = runBlocking {
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { silent ->
            var socket: DatagramSocket? = null
            cancelsPromptly { Dlna.discover(silent.localSocketAddress as InetSocketAddress) { socket = it } }
            assertTrue(socket!!.isClosed)
        }
    }

    private fun television(server: ServerSocket) = "http://127.0.0.1:${server.localPort}".let { Television("$it/dmr", "Den", "$it/control", null) }

    private suspend fun cancelsPromptly(action: suspend () -> Unit) = coroutineScope {
        var finished = false
        val job = launch(Dispatchers.Default) {
            action()
            finished = true
        }
        delay(300)
        assertTrue(job.isActive)
        val taken = measureTimeMillis { job.cancelAndJoin() }
        assertTrue("took $taken ms", taken < 1000)
        assertFalse(finished)
    }
}
