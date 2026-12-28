package org.aircastify.app.device

import android.os.Build
import android.view.KeyEvent
import java.io.File
import org.aircastify.app.device.Phone.device
import org.aircastify.app.device.Phone.find
import org.aircastify.app.device.Phone.see
import org.aircastify.app.device.Phone.shot
import org.aircastify.app.device.Phone.tap
import org.aircastify.app.device.Phone.until
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TemporaryFolder

/** The installed app from its screen to the TV and back. */
class CastTest {
    private val folder = TemporaryFolder(Phone.context.cacheDir)
    @get:Rule val rules: RuleChain = RuleChain.outerRule(Phone.SteadyWifi()).around(folder).around(Phone.Evidence())
    private lateinit var tv: FakeTv

    @Before fun open() {
        Phone.restart()
        tv = FakeTv(folder.root, Phone.address(), Phone.programs)
    }

    @After fun close() = tv.close()

    private val now get() = tv.showings.last()

    private fun untilOnTv(count: Int = 1, seconds: Int = 60) =
        until("the TV does not play", seconds, { "${tv.state} ${tv.actions}" }) { tv.showings.size == count && tv.state == "PLAYING" }

    /** What must be true once nothing is cast any more. */
    private fun nothingLeft() {
        until("the TV was not stopped", detail = { tv.actions }) { tv.state == "STOPPED" }
        until("the service is still in the foreground") { !Phone.inForeground }
        until("the notification is still there", detail = { Phone.notice }) { Phone.notification == null }
        until("the phone is kept awake") { !Phone.staysAwake }
        until("programs are left running", detail = { Phone.helpers }) { Phone.helpers.isEmpty() }
        until("files are left", detail = { Phone.leftovers }) { Phone.leftovers.isEmpty() }
    }

    @Test fun picksTracksCastsAndSteers() {
        Phone.launch()
        see("Play any video")
        shot("1-welcome")
        Phone.open("Sample.mkv")
        see("Ready")
        see(tv.name)
        assertTrue("the TV was found by its own search", tv.searches > 0)
        see("English · No subtitles") // the phone's own language, though German comes first

        Phone.untilStill()
        shot("2-ready")

        tap("Sound and subtitles")
        tap("English · AC3")
        tap("German · AAC")
        until("the menu did not close") { find("English · AC3") == null }
        tap("Off")
        tap("English · SUBRIP")
        until("the menu did not close") { find("German · SUBRIP") == null }
        shot("3-sound")
        device.pressBack()
        see("German · English subtitles")

        Phone.play()
        untilOnTv()
        see("Playing on ${tv.name}")
        assertEquals("only the chosen tracks", listOf("video h264", "audio aac ger", "subtitle subrip eng"), now.kinds())
        assertEquals(150.0, now.length, 1.0)
        assertFalse(now.live)
        Phone.assertHas(now.metadata, "Sample")
        Phone.assertHas(now.subtitles!!, "Line 3")
        shot("4-casting")

        until("the service is not in the foreground") { Phone.inForeground }
        // A media player and a connected device: Android stops the first alone after a long pause
        if (Build.VERSION.SDK_INT >= 31) Phone.assertHas(Phone.service, "types=0x00000012")
        assertEquals("Sample: Playing on ${tv.name}", Phone.notice)
        Phone.assertHas(Phone.session, "active=true")
        assertTrue("the phone may fall asleep", Phone.staysAwake)

        Phone.slide("Position", .5)
        until("no jump", detail = { tv.actions }) { tv.actions.any { it.startsWith("Seek 00:01:1") } }
        assertTrue(tv.position >= 70)

        tap("Pause")
        until("no pause", detail = { tv.actions }) { tv.state == "PAUSED_PLAYBACK" }
        see("Paused")
        tap("Play on TV")
        until("it does not go on", detail = { tv.actions }) { tv.state == "PLAYING" }
        see("Playing on")

        Phone.slide("TV volume", .7)
        until("the volume is ${tv.volume}") { tv.volume in 66..74 }
        val volume = tv.volume
        Thread.sleep(6000) // the app has read it back
        device.pressKeyCode(KeyEvent.KEYCODE_VOLUME_UP)
        until("the volume keys do nothing: ${tv.volume}") { tv.volume > volume }
        until("the volume panel stays", 30) { find("TV volume") != null }

        device.openNotification()
        see("Sample")
        Thread.sleep(2000)
        shot("5-notification")
        assertFalse("offers a next video that isn't there", device.hasObject(Phone.nextButton))
        tap("Pause")
        until("the notification's button does nothing", detail = { tv.actions }) { tv.state == "PAUSED_PLAYBACK" }
        device.pressBack()

        tap("Stop")
        nothingLeft()
        see("Ready")
        assertNull(find("Something went wrong"))
        assertEquals("one copy was enough", 1, tv.showings.size)
    }

    @Test fun goesOnWithTheAppClosedAndTheScreenOff() {
        Phone.open("Sample.mkv")
        see(tv.name)
        Phone.play()
        untilOnTv()
        val app = Phone.app
        Phone.swipeAway()
        device.sleep()
        until("the screen is still on") { !device.isScreenOn }
        val from = System.currentTimeMillis()
        Thread.sleep(45_000)

        assertEquals("the app was started again", app, Phone.app)
        assertTrue(Phone.inForeground)
        assertTrue(Phone.staysAwake)
        assertEquals("PLAYING", tv.state)
        val questions = listOf(from) + tv.questions.filter { it > from } + System.currentTimeMillis()
        assertTrue("the app paused: $questions", questions.zipWithNext { a, b -> b - a }.max() < 6000)
        // Android ends processes with a higher number than this when memory runs low. 200 is for what the owner notices.
        val importance = File("/proc/$app/oom_score_adj").readText().trim().toInt()
        assertTrue("importance is $importance", importance <= 200)
        val (status, bytes) = tv.fetch(now, "1000000-1999999")
        assertEquals(206, status)
        assertTrue(bytes.contentEquals(now.file.readBytes().copyOfRange(1_000_000, 2_000_000)))

        device.wakeUp()
        Thread.sleep(3000)
        shot("6-lock-screen")
        tap("Pause")
        until("the lock screen's button does nothing", detail = { tv.actions }) { tv.state == "PAUSED_PLAYBACK" }
        tap("Play")
        until("the lock screen's button does nothing", detail = { tv.actions }) { tv.state == "PLAYING" }
        tv.stop()
        nothingLeft()
        until("the service was not ended") { !Phone.serviceExists }
        Phone.wake()
        Phone.launch()
        see("Play any video") // the queue went with the app
    }

    @Test fun playsTheNextVideoWithTheScreenOff() {
        tv.speed = 15.0
        Phone.open("Second.mkv", "Sample.mkv")
        see(tv.name)
        see("Ready")
        see("Sample")
        Phone.play()
        untilOnTv()
        device.sleep()
        untilOnTv(2)
        assertEquals(listOf(40.0, 150.0), tv.showings.map { Math.round(it.length).toDouble() })
        assertEquals(listOf("video h264", "audio ac3 eng"), now.kinds())
        assertTrue(Phone.inForeground)
        nothingLeft()
        assertFalse("it ran to its end, so nothing had to stop it", "Stop" in tv.actions)
        Phone.wake()
        see("Ready")
        Phone.untilStill()
        shot("7-queue")
    }

    /** Runs first on a freshly installed app, because Android only asks once. Before Android 13 it asks nothing. */
    @Test fun castsWithoutPermissionToNotify() {
        Phone.open("Second.mkv")
        see(tv.name)
        Phone.play(agree = false)
        untilOnTv()
        see("Playing on ${tv.name}")
        assertTrue(Phone.inForeground)
        shot("0-not-allowed")
        device.sleep()
        Thread.sleep(10_000)
        assertEquals("PLAYING", tv.state)
        Phone.wake()
        tap("Stop")
        nothingLeft()
    }

    @Test fun skipsToTheNextVideoFromTheNotification() {
        Phone.open("Second.mkv", "Sample.mkv")
        see(tv.name)
        see("Ready")
        Phone.play()
        untilOnTv()
        device.openNotification()
        until("there is no Next") { device.hasObject(Phone.nextButton) }
        Thread.sleep(2000)
        shot("12-next")
        device.findObject(Phone.nextButton).click()
        untilOnTv(2)
        until("the notification is wrong", detail = { Phone.notice }) { Phone.notice == "Sample: Playing on ${tv.name}" }
        until("Next is still offered") { !device.hasObject(Phone.nextButton) }
        device.pressBack()
        tap("Stop")
        nothingLeft()
    }

    @Test fun waitsForWifi() {
        Phone.launch()
        see(tv.name)
        try {
            Phone.shell("svc wifi disable")
            see("Waiting for Wi-Fi.", 30)
            shot("10-no-wifi")
            // The phone is on mobile data now, which a torrent could use up
            openTorrent()
            see("Torrents only download on Wi-Fi.")
            assertEquals(emptyList<String>(), Phone.helpers)
            Phone.tapExactly("OK")
        } finally {
            Phone.shell("svc wifi enable")
        }
        until("the app still waits for Wi-Fi", 60) { find("Waiting for Wi-Fi.") == null }
        // The TV is on the same phone, so it was away too and has a new address
        tv.close()
        tv = FakeTv(folder.root, Phone.address(), Phone.programs)
        tap(tv.name)
        tap("Search again")
        until("the app does not search again") { tv.searches > 0 && find("Looking for TVs") == null }
        device.pressBack()
        Phone.open("Second.mkv")
        see("Ready")
        Phone.tapExactly("Add")
        see("Paste torrent link…")
        shot("11-add")
        device.pressBack()
        Phone.play()
        untilOnTv()
        tap("Stop")
        nothingLeft()
    }

    /** The torrent's only source, as slow as a real one can be. */
    private fun source(): Web {
        val file = Phone.assets.open("Shared.mkv").use { it.readBytes() }
        return Web(java.net.InetAddress.getByName("127.0.0.1"), 18080) { request ->
            val range = Regex("bytes=(\\d+)-(\\d+)").find(request.headers["range"].orEmpty())?.groupValues
            when {
                request.path != "/Shared.mkv" -> Triple(404, "", ByteArray(0))
                range == null -> Triple(200, "", file)
                else -> Triple(206, "Content-Range: bytes ${range[1]}-${range[2]}/${file.size}\r\n", file.copyOfRange(range[1].toInt(), range[2].toInt() + 1))
            }
        }
    }

    /** Other apps can offer a torrent, but nothing starts before the owner agrees. */
    private fun openTorrent() {
        Phone.open("Shared.torrent")
        see("Add torrent file")
        see("Shared.torrent")
        assertEquals(emptyList<String>(), Phone.helpers)
        shot("8-offer")
        Phone.tapExactly("Add")
    }

    @Test fun castsATorrentWhileItDownloads() = source().use {
        openTorrent()
        see("Ready", 60)
        see(tv.name)
        assertEquals(listOf("aircastify_torrent"), Phone.helpers)
        tv.pace = 150_000
        Phone.play()
        untilOnTv()
        see("downloaded")
        shot("9-torrent")
        assertTrue(now.live)
        device.sleep()
        Thread.sleep(15_000)
        val before = now.received
        assertEquals("both programs run with the screen off", setOf("ffmpeg", "aircastify_torrent"), Phone.helpers.toSet())
        Thread.sleep(5_000)
        assertTrue("the stream stopped", now.received > before)
        tv.pace = Long.MAX_VALUE
        until("the stream never ended", 60) { now.complete }
        assertEquals(listOf("video h264", "audio ac3 eng"), now.kinds())
        assertEquals(60.0, now.length, 1.0)

        // A live stream starts anew where the owner jumps to
        Phone.wake()
        Phone.slide("Position", .5)
        untilOnTv(2)
        until("the stream never ended", 60) { now.complete }
        assertEquals(30.0, now.length, 4.0)
        tap("Stop")
        until("the TV was not stopped") { tv.state == "STOPPED" }
        see("Ready")
        tap("Remove Shared")
        nothingLeft()
    }

    @Test fun leavesNothingRunningWhenAndroidEndsIt() = source().use {
        openTorrent()
        see("Ready", 60)
        see(tv.name)
        tv.pace = 100_000
        Phone.play()
        untilOnTv()
        assertEquals(setOf("ffmpeg", "aircastify_torrent"), Phone.helpers.toSet())
        device.pressHome()
        Phone.kill()
        until("programs are left running", detail = { Phone.helpers }) { Phone.helpers.isEmpty() }
        Phone.launch()
        see("Play any video")
        until("files are left", detail = { Phone.leftovers }) { Phone.leftovers.isEmpty() }
        until("the notification is still there") { Phone.notification == null }
    }
}
