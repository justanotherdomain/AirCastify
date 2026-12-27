package org.aircastify.app.media

import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import org.aircastify.app.cast.FileSource

/**
 * Reads one open file from many places at once. It stays open while the video is in the queue,
 * because Android can take back the permission to open it again when the screen is closed.
 */
class OpenFile(private val file: FileInputStream) : FileSource, Closeable by file {
    private val channel = file.channel
    override val size = channel.size()
    override val contentType get() = "application/octet-stream" // lets ffmpeg decide

    override fun open(offset: Long) = object : InputStream() {
        private var position = offset

        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xFF }

        override fun read(buffer: ByteArray, start: Int, length: Int): Int =
            channel.read(ByteBuffer.wrap(buffer, start, length), position).also { if (it > 0) position += it }
    }
}

/** A file this app made. */
class OwnFile(private val file: File, override val contentType: String) : FileSource {
    override val size get() = file.length()
    override fun open(offset: Long): InputStream = FileInputStream(file).apply { channel.position(offset) }
}
