package org.aircastify.app.device

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import kotlin.concurrent.thread

class Request(val method: String, val path: String, val headers: Map<String, String>, val body: String)

/** A small web server. [answer] gives the status, extra headers and content. */
class Web(address: InetAddress, port: Int = 0, private val answer: (Request) -> Triple<Int, String, ByteArray>) : Closeable {
    private val server = ServerSocket(port, 50, address)
    private val sockets = Collections.synchronizedSet(mutableSetOf<Socket>())
    val url = "http://${address.hostAddress}:${server.localPort}"

    init {
        thread(isDaemon = true) {
            while (true) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                sockets += socket
                thread(isDaemon = true) {
                    try { socket.use(::serve) } catch (_: IOException) {} // the other side left
                    sockets -= socket
                }
            }
        }
    }

    private fun serve(socket: Socket) {
        val input = socket.getInputStream().buffered()
        val (method, path) = line(input).split(" ")
        val headers = generateSequence { line(input) }.takeWhile { it.isNotEmpty() }.associate { it.substringBefore(":").lowercase() to it.substringAfter(":").trim() }
        val body = ByteArray(headers["content-length"]?.toInt() ?: 0)
        var at = 0
        while (at < body.size) at += input.read(body, at, body.size - at).also { if (it < 0) return }
        val (status, extra, content) = answer(Request(method, path, headers, String(body)))
        socket.getOutputStream().run {
            write("HTTP/1.1 $status X\r\nContent-Length: ${content.size}\r\nConnection: close\r\n$extra\r\n".toByteArray())
            if (method != "HEAD") write(content)
        }
    }

    private fun line(input: InputStream) = buildString {
        while (true) {
            val byte = input.read()
            if (byte < 0) throw IOException()
            if (byte == '\n'.code) break
            if (byte != '\r'.code) append(byte.toChar())
        }
    }

    override fun close() {
        server.close()
        synchronized(sockets) { sockets.toList() }.forEach { it.close() }
    }
}
