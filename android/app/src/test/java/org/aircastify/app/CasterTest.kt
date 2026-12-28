package org.aircastify.app

import java.io.File
import java.io.FileInputStream
import java.net.InetAddress
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.aircastify.app.cast.CastError
import org.aircastify.app.cast.MediaServer
import org.aircastify.app.cast.NetworkBlocked
import org.aircastify.app.cast.Television
import org.aircastify.app.cast.get
import org.aircastify.app.media.FFmpeg
import org.aircastify.app.media.OpenFile
import org.aircastify.app.media.OwnFile
import org.aircastify.app.media.make
import org.aircastify.app.media.tool
import org.aircastify.app.media.video
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The whole engine on this computer: real ffmpeg, real downloads, and a TV that plays 20 times too fast. */
class CasterTest {
    @get:Rule val folder = TemporaryFolder()
    private val thread = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + thread)
    private val phone = TestPhone()
    private lateinit var tv: PlayingTv
    private lateinit var caster: Caster
    private var before = setOf<Long>()

    private inner class TestPhone : Phone {
        override val temporary by lazy { File(folder.root, "temporary") }
        override val torrentEnvironment = mapOf("TMPDIR" to "/tmp")
        override val onLocalNetwork = MutableStateFlow(true)
        override val onMobileData = MutableStateFlow(false)
        val programs = mutableMapOf<String, String>()
        var space = Long.MAX_VALUE
        var starts = 0
        var discoveries = 0
        var blocked = 0
        override fun program(name: String) = programs[name] ?: tool(name)
        override fun freeSpace() = space
        override fun open(uri: String): Pair<String, OpenFile> {
            val file = File(uri.removePrefix("content://"))
            if (!file.exists()) throw CastError("A file could not be opened. It may have been moved or deleted.")
            return file.name to OpenFile(FileInputStream(file))
        }
        override suspend fun discover(): List<Television> {
            discoveries++
            if (blocked > 0) { blocked--; throw NetworkBlocked(Exception()) }
            return listOf(tv.television)
        }
        override fun startCasting() { starts++ }
    }

    @Before fun open() {
        before = children().map { it.pid() }.toSet()
        tv = PlayingTv(folder.newFolder("tv"))
        phone.temporary.mkdirs()
        File(phone.temporary, "left over").writeText("from an app that was killed")
        caster = Caster(phone, scope, tick = 50)
    }

    @After fun close() = runBlocking<Unit> {
        on { quit() }.join()
        until("programs are left running") { children().none { it.pid() !in before } }
        until("files are left: ${phone.temporary.walk().toList()}") { phone.temporary.walk().count() == 1 }
        until("still active") { !caster.active.value }
        tv.close()
        scope.cancel()
        thread.close()
    }

    private fun children() = ProcessHandle.current().children().toList()
    private suspend fun <T> on(action: Caster.() -> T): T = withContext(thread) { caster.action() }

    private suspend fun until(problem: String, seconds: Int = 20, done: () -> Boolean) {
        withTimeoutOrNull(seconds * 1000L) { while (!done()) delay(20) } ?: throw AssertionError(problem)
    }

    private suspend fun state(what: String, condition: CasterState.() -> Boolean): CasterState =
        withTimeoutOrNull(60_000) { caster.state.first { it.condition() } } ?: throw AssertionError("never $what: ${caster.state.value}\n${tv.actions}")

    private fun clip(name: String, seconds: Int = 60) = "content://" + video(File(folder.root, name), seconds).path

    /** Opens videos, finds the TV and picks English. */
    private suspend fun ready(vararg uris: String): CasterState {
        on { search(); addVideos(uris.toList()) }
        val state = state("ready") { canCast && queue.size == uris.size }
        on { setOptions(state.options.copy(audio = state.media!!.audio.last())) }
        return caster.state.value
    }

    private suspend fun probe(file: File) = FFmpeg(File(folder.root, "probe"), ::tool).probe(file.path)

    @Test fun castsAQueueOfFiles() = runBlocking<Unit> {
        val first = ready(clip("One.mkv"), clip("Two.mkv"))
        assertFalse("cleans up at start", File(phone.temporary, "left over").exists())
        assertEquals(listOf("One", "Two"), first.queue.map { it.name })
        on { setOptions(state.value.options.copy(subtitles = SubtitleChoice.Embedded(first.media!!.subtitles[0]), subtitleDelay = 1.0)); cast() }
        val casting = state("casting") { casting }
        assertEquals(first.queue[0], casting.playing)
        assertEquals(casting.options, casting.castOptions)
        assertFalse(casting.hasNewOptions)
        val moving = state("moving") { position > 5 }
        assertFalse(moving.paused)
        assertEquals(20, state("volume") { tvVolume != null }.tvVolume)
        val one = tv.showings[0]
        assertFalse(one.live)
        assertTrue("One" in one.metadata)
        assertTrue(one.subtitles!!, Regex("00:00:01,50. --> 00:00:02,50.").containsMatchIn(one.subtitles!!))
        val received = probe(one.file)
        assertEquals(listOf("eng"), received.audio.map { it.language })
        assertEquals("mpeg4", received.tracks.first { it.kind == "video" }.codec)
        assertEquals(1, received.subtitles.size)
        assertEquals(60.0, received.duration, 1.0)

        // Goes on with the second by itself, with the same languages, and never lets the phone sleep in between
        var slept = false
        withTimeoutOrNull(60_000) { caster.state.first { if (!caster.active.value) slept = true; it.casting && it.playing == first.queue[1] } } ?: throw AssertionError("no autoplay")
        assertFalse(slept)
        assertEquals(listOf("eng"), listOf(caster.state.value.options.audio!!.language))
        assertTrue(caster.state.value.options.subtitles is SubtitleChoice.Embedded)
        assertEquals(0.0, caster.state.value.options.subtitleDelay, 0.0)
        val done = state("done") { !this.casting && !preparing }
        assertEquals(0.0, done.position, 0.0)
        assertNull(done.error)
        assertEquals(first.queue[1], done.selected)
        until("still active") { !caster.active.value }
        assertEquals("the phone was only asked once", 1, phone.starts)
        assertEquals(404, get(one.url).status)
    }

    @Test fun streamsLiveWithoutSpaceForACopy() = runBlocking<Unit> {
        phone.space = 1000
        val start = ready(clip("Film.mkv"))
        val srt = File(folder.root, "Mine.srt").apply { writeText("1\n00:00:20,000 --> 00:00:21,000\nHello\n") }
        on { useSubtitleFile("content://${srt.path}") }
        val chosen = state("subtitles") { options.subtitles is SubtitleChoice.File }
        assertEquals("Mine.srt", (chosen.options.subtitles as SubtitleChoice.File).name)
        on { setOptions(chosen.options.copy(stereo = true, volume = 1.5, subtitleDelay = 2.0, audioDelay = .5)); cast() }
        state("moving") { casting && position > 5 }
        val whole = tv.showings[0]
        assertTrue(whole.live)
        val received = probe(whole.file)
        assertEquals(listOf("aac"), received.audio.map { it.codec })
        assertEquals(1, received.subtitles.size)
        val text = File(folder.root, "out.srt").also { make("-i", whole.file.path, "-map", "0:s", it.path) }.readText()
        assertTrue(text, Regex("00:00:2(1,99|2,00). --> 00:00:2(2,99|3,00).").containsMatchIn(text))

        // Seeking starts a new stream, and the clock goes on from there
        on { seek(40.0) }
        assertEquals(40.0, caster.state.value.position, 0.0)
        state("restarted") { position > 42 }
        assertEquals(2, tv.showings.size)
        assertEquals(20.0, tv.showings[1].length, 1.5)
        state("done") { !casting }
        assertNull(caster.state.value.error)
        assertEquals(start.selected, caster.state.value.selected)
    }

    @Test fun readsSubtitlesInOldEncodings() = runBlocking<Unit> {
        phone.space = 1000
        ready(clip("Film.mkv", 30))
        val text = "1\n00:00:01,000 --> 00:00:02,000\nPerché no?\n\n2\n00:00:03,000 --> 00:00:04,000\nPlain\n"
        for (encoding in listOf("ISO-8859-1", "UTF-16", "UTF-8")) {
            val srt = File(folder.root, "$encoding.srt").apply { writeBytes(text.toByteArray(charset(encoding))) }
            on { dismissError(); useSubtitleFile("content://${srt.path}") }
            state("subtitles") { (options.subtitles as? SubtitleChoice.File)?.name == srt.name }
            val count = tv.showings.size
            on { cast() }
            until("$encoding does not play: ${caster.state.value.error}") { tv.showings.size > count && tv.showings.last().length > 0 }
            assertNull(encoding, caster.state.value.error)
            val shown = File(folder.root, "out.srt").also { make("-i", tv.showings.last().file.path, "-map", "0:s", it.path) }.readText()
            assertTrue("$encoding: $shown", "Perché no?" in shown && "Plain" in shown)
        }
        val film = File(folder.root, "huge.srt").apply { outputStream().use { out -> repeat(11) { out.write(ByteArray(1 shl 20) { 'a'.code.toByte() }) } } }
        on { useSubtitleFile("content://${film.path}") }
        assertEquals("That file is too big to be subtitles.", state("refused") { error != null }.error)
    }

    @Test fun seeksPausesAndTurnsTheVolume() = runBlocking<Unit> {
        tv.speed = 10.0
        ready(clip("Film.mkv", 200))
        on { cast() }
        state("moving") { position > 2 }
        tv.refuseSeeks = 3
        on { seek(100.0) }
        state("there") { position in 101.0..150.0 }
        assertEquals("tries again when refused", 4, tv.actions.count { it == "Seek 00:01:40" })
        assertNull(caster.state.value.error)

        on { playPause() }
        until("no pause") { "Pause" in tv.actions }
        delay(300)
        val paused = state("paused") { paused }
        delay(300)
        assertEquals(paused.position, caster.state.value.position, 0.0)
        assertTrue(caster.active.value)
        on { playPause() }
        state("resumed") { !this.paused && position > paused.position + 2 }

        on { for (volume in 21..60) setTvVolume(volume) }
        until("volume is ${tv.volume}") { tv.volume == 60 }
        assertTrue("sends only some steps", tv.actions.count { it == "SetVolume" } < 10)
        assertEquals(60, caster.state.value.tvVolume)

        // New options start again at the same place
        val position = caster.state.value.position
        on { setOptions(state.value.options.copy(stereo = true)) }
        assertTrue(caster.state.value.hasNewOptions)
        on { cast() }
        state("cast again") { casting && !hasNewOptions && this.position > position + 5 }
        assertEquals(listOf("aac"), probe(tv.showings.last().file).audio.map { it.codec })

        on { stop() }
        until("the TV goes on") { "Stop" in tv.actions }
        val stopped = state("stopped") { !casting && !preparing }
        assertTrue("can go on later", stopped.position > position)
        assertNull(stopped.error)
    }

    @Test fun theRemoteCanStop() = runBlocking<Unit> {
        ready(clip("One.mkv"), clip("Two.mkv"))
        on { cast() }
        state("moving") { position > 5 }
        tv.stop()
        val stopped = state("stopped") { !casting }
        assertEquals("One", stopped.selected!!.name)
        delay(500)
        assertFalse("no autoplay", caster.active.value)
        assertEquals(1, tv.showings.size)
    }

    @Test fun nextGoesStraightToTheOtherVideo() = runBlocking<Unit> {
        val state = ready(clip("One.mkv"), clip("Two.mkv"))
        on { cast() }
        state("moving") { position > 5 }
        on { play(state.queue[1]) }
        state("next") { casting && playing == state.queue[1] && position > 1 }
        assertEquals(listOf("SetAVTransportURI", "Play", "Stop", "SetAVTransportURI", "Play"), tv.actions)
        on { remove(state.queue[1]) }
        val left = state("removed") { !casting && media != null }
        assertEquals(state.queue[0], left.selected)
    }

    @Test fun theTelevisionDisappears() = runBlocking<Unit> {
        ready(clip("One.mkv"), clip("Two.mkv"))
        on { cast() }
        state("moving") { position > 5 }
        tv.close()
        val lost = state("lost") { !casting && error != null }
        assertEquals("Lost contact with the TV.", lost.error)
        assertTrue(lost.position > 5)
        until("still active") { !caster.active.value }
        on { dismissError(); cast() }
        assertEquals("The TV did not answer.", state("refused") { error != null }.error)
    }

    @Test fun stopsWhilePreparing() = runBlocking<Unit> {
        ready(clip("Film.mkv"))
        phone.programs["ffmpeg"] = script("exec sleep 60")
        on { cast() }
        state("preparing") { preparing }
        until("ffmpeg does not run") { children().any { it.pid() !in before } }
        assertTrue(caster.active.value)
        on { stop() }
        state("stopped") { !preparing }
        until("still active") { !caster.active.value }
        until("still running") { children().none { it.pid() !in before } }
        assertNull(caster.state.value.error)
        assertEquals(emptyList<String>(), tv.actions.toList())
        // Stopping before anything has begun, or in the moment when ffmpeg starts
        for (wait in 0..40L) {
            state("ready") { canCast }
            on { cast() }
            delay(wait)
            on { stop() }
        }
        until("stuck") { !caster.active.value && !caster.state.value.preparing }
    }

    @Test fun goesOnWhenAndroidEndsFfmpeg() = runBlocking<Unit> {
        phone.space = 1000
        ready(clip("Film.mkv"))
        // Sends the first half and dies
        val half = File(folder.root, "half.mkv")
        make("-i", File(folder.root, "Film.mkv").path, "-t", "30", "-map", "0", "-c", "copy", half.path)
        phone.programs["ffmpeg"] = script("""if [ -e "$half" ]; then cat "$half"; rm "$half"; kill -9 $$; fi; exec ${tool("ffmpeg")} "$@"""")
        on { cast() }
        state("past the middle") { casting && position > 45 }
        assertEquals(2, tv.showings.size)
        state("done") { !casting }
        assertNull(caster.state.value.error)
    }

    @Test fun explainsWhatGoesWrong() = runBlocking<Unit> {
        val broken = File(folder.root, "broken.mkv").apply { writeText("nothing") }
        val music = File(folder.root, "music.mp3").also { make("-f", "lavfi", "-i", "sine=d=1", it.path) }
        on { search(); addVideos(listOf("content:///missing.mkv")) }
        assertEquals("A file could not be opened. It may have been moved or deleted.", state("error") { error != null }.error)
        on { dismissError(); addVideos(listOf("content://$broken")) }
        assertEquals("This video could not be read. The file may be damaged, or not a video.", state("error") { error != null }.error)
        on { dismissError(); addVideos(listOf("content://$music")) }
        state("added") { queue.size == 2 }
        on { play(state.value.queue[1]) }
        assertEquals("“music” has no video in it.", state("error") { error != null }.error)
        until("still active") { !caster.active.value }

        phone.space = 1000
        on { dismissError(); addVideos(listOf(clip("Film.mkv"))) }
        state("added") { queue.size == 3 }
        phone.programs["ffmpeg"] = script("echo 'Subtitle encoding failed' >&2; exit 1")
        on { play(state.value.queue[2]) }
        assertEquals("These subtitles could not be used. Try other subtitles, or none.", state("error") { error != null }.error)
    }

    @Test fun waitsForWifi() = runBlocking<Unit> {
        phone.onLocalNetwork.value = false
        state("offline") { offline }
        on { search() }
        delay(200)
        assertEquals(0, phone.discoveries)
        assertTrue(caster.state.value.searching)
        phone.blocked = 2
        phone.onLocalNetwork.value = true
        val found = state("found") { television != null }
        assertFalse(found.offline)
        assertNull(found.error)
        phone.blocked = 3
        state("idle") { !searching }
        on { search() }
        assertTrue("VPN" in state("blocked") { error != null }.error!!)
    }

    @Test fun makesPicturesForTheTimeline() = runBlocking<Unit> {
        ready(clip("Film.mkv"))
        val picture = withContext(thread) { caster.frame(23.0) }
        assertNotNull(picture)
        assertTrue("remembers it", withContext(thread) { caster.frame(29.0) } === picture)
        assertNotNull("near the end", withContext(thread) { caster.frame(1000.0) })
    }

    // Torrents, with a script instead of the helper, which has tests of its own

    private fun script(text: String) = File(folder.root, "script-${System.nanoTime()}").apply { writeText("#!/bin/sh\n$text\n"); setExecutable(true) }.path

    private suspend fun helper(local: MediaServer, seconds: Int = 60, name: String = "torrent"): File {
        val video = OwnFile(video(File(folder.root, "$name.mkv"), seconds), "application/octet-stream")
        val url = local.add(video, "video", "127.0.0.1")
        val log = File(folder.root, "$name-commands")
        phone.programs["aircastify_torrent"] = script("""
            echo "${'$'}1" > "$log"
            [ "${'$'}1" = magnet:wait ] && exec sleep 60
            [ "${'$'}1" = magnet:none ] && { echo 'this torrent has no video files' >&2; exit 1; }
            echo '[{"url":"$url","name":"Episode 1.mkv","size":${video.size}},{"url":"$url?2","name":"Episode 2.mkv","size":1}]'
            touch "${'$'}2/part"
            while read line; do echo "${'$'}line" >> "$log"; done""".trimIndent())
        return log
    }

    @Test fun castsTorrentsLive() = runBlocking<Unit> {
        MediaServer(InetAddress.getByName("127.0.0.1")).use { local ->
            val log = helper(local)
            on { search(); addLink(" magnet:?xt=1 ") }
            assertEquals(1, caster.state.value.openingTorrents)
            val state = state("ready") { canCast && queue.size == 2 }
            assertEquals("Episode 1" to true, state.queue[0].name to state.queue[0].isTorrent)
            assertEquals(0, state.openingTorrents)
            assertNull("no stills from torrents", withContext(thread) { caster.frame(1.0) })
            on { cast() }
            state("moving") { position > 5 }
            assertTrue(tv.showings[0].live)

            phone.onMobileData.value = true
            assertTrue("Wi-Fi" in state("warned") { error != null }.error!!)
            until("not paused") { "pause" in log.readText() }
            on { dismissError(); addLink("magnet:?xt=2") }
            assertTrue("Wi-Fi" in caster.state.value.error!!)
            assertEquals(0, caster.state.value.openingTorrents)
            phone.onMobileData.value = false
            until("not resumed") { "resume" in log.readText() }

            // The helper dies, for example because the phone is full
            on { dismissError() }
            val process = children().first { it.pid() !in before && "script" in it.info().commandLine().orElse("") }
            process.destroyForcibly()
            tv.stop()
            assertEquals("The torrent stopped. Try again.", state("error") { error != null }.error)
            on { state.queue.forEach(::remove) }
            until("the download is left") { phone.temporary.list()!!.none { it.startsWith("torrent") } }
        }
    }

    @Test fun opensATorrentAgainWhenItsHelperDied() = runBlocking<Unit> {
        MediaServer(InetAddress.getByName("127.0.0.1")).use { local ->
            val log = helper(local)
            val file = File(folder.root, "x.torrent").apply { writeText("d4:infoe") }
            on { search(); addTorrentFile("content://$file") }
            val before = state("ready") { canCast && queue.size == 2 }
            file.delete() // it can be opened again without the file
            fun dies() = children().first { it.pid() !in this@CasterTest.before && "script" in it.info().commandLine().orElse("") }.let { it.destroyForcibly(); it.onExit().join() }
            on { cast() }
            state("moving") { position > 5 }
            dies()
            tv.stop()
            val stopped = state("stopped") { error != null }
            assertTrue(stopped.position > 5)

            val again = helper(local, name = "again") // new addresses
            on { dismissError(); setOptions(state.value.options.copy(volume = 1.5)); cast() }
            val casting = state("cast again") { casting && position > stopped.position + 1 }
            assertNull(casting.error)
            assertEquals("the same place in the queue", before.queue, casting.queue)
            assertEquals(1.5, casting.castOptions!!.volume, 0.0)
            assertTrue("goes on where it stopped", tv.showings.last().length < 58)
            assertTrue(again.readText().trim().endsWith("source.torrent"))
            assertEquals("only one download is kept", 1, phone.temporary.list()!!.count { it.startsWith("torrent") })

            // The other video of the same torrent, whose helper has died too
            on { stop() }
            state("idle") { !this.casting && !preparing }
            dies()
            phone.programs["aircastify_torrent"] = script("exit 1")
            on { cast() }
            assertEquals("The torrent could not be opened again. Remove it and add it again.", state("gave up") { error != null }.error)
            on { state.value.queue.forEach(::remove) }
            until("the download is left") { phone.temporary.list()!!.none { it.startsWith("torrent") } }
            assertTrue(log.exists())
        }
    }

    @Test fun opensTorrentFilesAndGivesUp() = runBlocking<Unit> {
        MediaServer(InetAddress.getByName("127.0.0.1")).use { local ->
            val log = helper(local)
            on { addLink("magnet:wait") }
            until("not started") { log.exists() }
            on { cancelTorrents() }
            for (wait in 0..40L) {
                on { addLink("magnet:wait") }
                delay(wait)
                on { cancelTorrents() }
            }
            state("cancelled") { openingTorrents == 0 }
            until("still running") { children().none { it.pid() !in before } }
            assertNull(caster.state.value.error)

            for ((link, message) in listOf(
                "magnet:none" to "Could not open the torrent. It has no video files.",
                "ftp://x" to "That isn't a magnet link or the web address of a .torrent file.",
                "http://127.0.0.1:1/x.torrent" to "The torrent file could not be downloaded.",
            )) {
                on { addLink(link) }
                assertEquals(message, state("error") { error != null }.error)
                on { dismissError() }
            }
            val file = File(folder.root, "x.torrent").apply { writeText("<html>") }
            on { addTorrentFile("content://$file") }
            assertEquals("That isn't a .torrent file.", state("error") { error != null }.error)
            on { dismissError() }

            file.writeText("d4:infoe")
            on { addTorrentFile("content://$file") }
            state("opened") { queue.size == 2 }
            assertTrue(log.readText().trim().endsWith("source.torrent"))
            val link = local.add(OwnFile(file, "application/x-bittorrent"), "x.torrent", "127.0.0.1")
            on { state.value.queue.forEach(::remove); addLink(link) }
            state("downloaded") { queue.size == 2 }
        }
    }
}
