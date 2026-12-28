package org.aircastify.app

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ServiceInfo
import android.database.MatrixCursor
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.media3.common.DeviceInfo
import androidx.media3.common.Player
import java.io.File
import java.net.InetAddress
import java.time.Duration
import kotlin.io.path.createSymbolicLinkPointingTo
import org.aircastify.app.media.tool
import org.aircastify.app.media.video
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.shadows.ShadowProcess

/** The service and the Android side of the engine, on Android 11's own framework code and on a recent one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 36], application = AirCastifyApp::class)
class CastServiceTest {
    @get:Rule val folder = TemporaryFolder()

    class Files : ContentProvider() {
        override fun onCreate() = true
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = ParcelFileDescriptor.open(File(uri.path!!), ParcelFileDescriptor.MODE_READ_ONLY)
        override fun query(uri: Uri, projection: Array<String>?, selection: String?, arguments: Array<String>?, order: String?) =
            MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply { addRow(arrayOf(File(uri.path!!).name)) }
        override fun getType(uri: Uri) = "video/x-matroska"
        override fun insert(uri: Uri, values: ContentValues?) = null
        override fun delete(uri: Uri, selection: String?, arguments: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, arguments: Array<String>?) = 0
    }

    private val app get() = RuntimeEnvironment.getApplication() as AirCastifyApp

    private fun until(what: String, done: () -> Boolean) {
        val end = System.nanoTime() + 30_000_000_000
        while (!done()) {
            if (System.nanoTime() > end) throw AssertionError("never $what: ${app.caster.state.value}")
            Thread.sleep(10)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        }
    }

    private fun notification(service: Service) = shadowOf(service.getSystemService(NotificationManager::class.java)).getNotification(1)

    @Test fun keepsCastingInTheForeground() {
        val programs = folder.newFolder("programs")
        for (name in listOf("ffmpeg", "ffprobe")) File(programs, "lib$name.so").toPath().createSymbolicLinkPointingTo(File(tool(name)).toPath())
        app.applicationInfo.nativeLibraryDir = programs.path
        val wifi = ShadowNetworkCapabilities.newInstance().also { shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_WIFI) }
        app.getSystemService(ConnectivityManager::class.java).let { shadowOf(it).setNetworkCapabilities(it.activeNetwork, wifi) }
        Robolectric.setupContentProvider(Files::class.java, "files")
        val caster = app.caster
        PlayingTv(folder.newFolder("tv")).use { tv ->
            caster.addVideos(listOf("One.mkv", "Two.mkv").map { "content://files" + video(File(folder.root, it), 300).path })
            caster.choose(tv.television)
            until("ready") { caster.state.value.run { canCast && queue.size == 2 } }
            assertEquals("One", caster.state.value.selected!!.name)
            shadowOf(app).clearStartedServices()

            caster.cast()
            val intent = shadowOf(app).nextStartedService
            assertEquals(ComponentName(app, CastService::class.java), intent.component)
            val controller = Robolectric.buildService(CastService::class.java, intent).create().startCommand(0, 1)
            val service = controller.get()
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, service.foregroundServiceType)
            assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
            val locks = shadowOf(app.getSystemService(WifiManager::class.java))
            assertEquals(if (Build.VERSION.SDK_INT < 34) 1 else 0, locks.activeLockCount)

            until("moving") { caster.state.value.position > 5 && caster.state.value.tvVolume != null }
            assertEquals(listOf("Pause", "Next", "Stop"), notification(service).actions.map { it.title.toString() })
            assertEquals("One", notification(service).extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            assertNotNull("the lock screen finds the session here", notification(service).extras.get(Notification.EXTRA_MEDIA_SESSION))

            val player = service.player!!
            assertEquals(DeviceInfo.PLAYBACK_TYPE_REMOTE, player.deviceInfo.playbackType)
            assertEquals(20, player.deviceVolume)
            assertEquals(300_000.0, player.duration.toDouble(), 1000.0)
            assertTrue(player.isPlaying && player.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT))
            assertEquals("One", player.mediaMetadata.title)
            player.increaseDeviceVolume(0)
            until("louder") { tv.volume == 21 }
            player.seekTo(200_000)
            until("there") { "Seek 00:03:20" in tv.actions && caster.state.value.position > 200 }

            // The pause button in the notification
            shadowOf(app).clearStartedServices()
            notification(service).actions[0].actionIntent.send()
            controller.withIntent(shadowOf(app).nextStartedService).startCommand(0, 2)
            until("paused") { "Pause" in tv.actions && caster.state.value.paused }
            assertFalse(player.playWhenReady)
            assertEquals("Play", notification(service).actions[0].title.toString())
            repeat(20) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(1)) }
            assertFalse("a long pause keeps the foreground", shadowOf(service).isForegroundStopped)
            assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)

            // Swiped away while casting, then the TV is stopped with its own remote
            service.onTaskRemoved(null)
            assertTrue(caster.active.value)
            player.play()
            until("playing") { caster.state.value.run { casting && !paused } }
            player.seekToNext()
            until("the next one") { caster.state.value.run { casting && playing?.name == "Two" && position > 1 } }
            assertFalse("nothing follows", player.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT) || player.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM))
            assertEquals(listOf("Pause", "Stop"), notification(service).actions.map { it.title.toString() })
            assertFalse(shadowOf(service).isForegroundStopped)
            tv.stop()
            until("over") { shadowOf(service).isStoppedBySelf }
            assertTrue(shadowOf(service).isForegroundStopped)
            assertNull(service.player)
            assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
            assertEquals(0, locks.activeLockCount)
            assertTrue(caster.state.value.queue.isEmpty())
            controller.destroy()
        }
    }

    @Test fun cleansUpAfterAnAppThatWasKilled() {
        val programs = folder.newFolder("programs")
        val sleep = File(programs, "libsleep.so").also { it.toPath().createSymbolicLinkPointingTo(File("/bin/sleep").toPath()) }
        app.applicationInfo.nativeLibraryDir = programs.path
        val copy = File(app.noBackupFilesDir, "temporary/cast/video.mkv").apply { parentFile!!.mkdirs(); writeText("half a film") }
        val stray = ProcessBuilder(sleep.path, "60").start()
        try {
            assertFalse(app.caster.state.value.preparing)
            until("deleted") { !copy.exists() }
            assertTrue(ShadowProcess.wasKilled(stray.pid().toInt()))
        } finally {
            stray.destroyForcibly()
        }
    }

    @Test fun recognisesThePhonesOwnHotspot() {
        val address = InetAddress.getByName("192.168.43.1")
        for (name in listOf("wlan0", "wlan1", "ap0", "swlan0", "softap0")) assertTrue(name, isHotspot(name, listOf(address)))
        for (name in listOf("rmnet_data0", "ccmni1", "tun0", "lo", "p2p0", "dummy0")) assertFalse(name, isHotspot(name, listOf(address)))
        assertFalse("no address yet", isHotspot("wlan0", listOf(InetAddress.getByName("fe80::1"))))
    }

    @Test fun endsWhenSwipedAwayIdle() {
        val controller = Robolectric.buildService(CastService::class.java).create().startCommand(0, 1)
        controller.get().onTaskRemoved(null)
        assertTrue(shadowOf(controller.get()).isStoppedBySelf)
        controller.destroy()
    }
}
