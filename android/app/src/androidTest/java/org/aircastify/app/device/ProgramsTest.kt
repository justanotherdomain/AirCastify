package org.aircastify.app.device

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The bundled programs, started from where Android unpacked them, under the limits it puts on an installed app. */
class ProgramsTest {
    private val folder = File(Phone.context.cacheDir, "programs").apply { mkdirs() }

    private fun works(name: String, vararg arguments: String): String {
        val (code, output) = Phone.run(name, *arguments)
        assertEquals("$name ${arguments.joinToString(" ")}\n$output", 0, code)
        return output
    }

    @Test fun runsUnderTheLimitsOfAnApp() {
        // Otherwise the tests below would prove little. 2 is a seccomp filter: a forbidden call ends the program with SIGSYS.
        Phone.assertHas(File("/proc/self/attr/current").readText(), "untrusted_app")
        assertTrue(File("/proc/self/status").readText(), Regex("Seccomp:\\s+2").containsMatchIn(File("/proc/self/status").readText()))
    }

    @Test fun starts() {
        Phone.assertHas(works("ffmpeg", "-version"), "ffmpeg version 9.1")
        Phone.assertHas(works("ffprobe", "-version"), "ffprobe version 9.1")
        val (code, output) = Phone.run("aircastify_torrent")
        assertEquals(output, 1, code)
        Phone.assertHas(output, "usage: aircastify-torrent")
    }

    @Test fun convertsWithEveryCodecTheAppUses() {
        val sample = File(folder, "Second.mkv").apply { outputStream().use { Phone.assets.open(name).copyTo(it) } }.path
        val video = File(folder, "video.mkv").path
        works("ffmpeg", "-v", "error", "-nostdin", "-y", "-ss", "10", "-i", sample, "-map", "0:v:0", "-map", "0:1", "-map", "0:2", "-map", "0:3",
            "-c:v", "copy", "-c:a:0", "ac3", "-b:a:0", "640k", "-filter:a:0", "volume=1.5", "-c:a:1", "aac", "-ac:a:1", "2", "-c:s", "srt", video)
        val tracks = works("ffprobe", "-v", "error", "-show_entries", "stream=codec_name", "-of", "csv=p=0", video).trim().lines()
        assertEquals(listOf("h264", "ac3", "aac", "subrip"), tracks.map { it.trim(',') })
        val still = File(folder, "still.png").path
        works("ffmpeg", "-v", "error", "-nostdin", "-y", "-i", video, "-frames:v", "1", "-vf", "scale=720:-2", "-c:v", "png", "-f", "image2pipe", "-y", still)
        assertEquals(720, android.graphics.BitmapFactory.decodeFile(still).width)
        folder.deleteRecursively()
    }
}
