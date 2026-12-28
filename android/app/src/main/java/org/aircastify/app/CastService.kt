package org.aircastify.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Looper
import android.os.PowerManager
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaStyleNotificationHelper
import androidx.media3.session.R as Media
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch

/**
 * Keeps the phone casting with the screen off, and offers controls on the lock screen.
 * It holds the foreground itself: Media3's own service lets go after ten minutes of pause, and then the TV loses the video.
 */
@OptIn(UnstableApi::class)
class CastService : Service() {
    private val caster get() = (application as AirCastifyApp).caster
    private val scope = MainScope()
    private var session: MediaSession? = null
    internal val player get() = session?.player as? TvPlayer
    private var swipedAway = false
    private val awake by lazy { getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AirCastify:cast").apply { setReferenceCounted(false) } }

    // From Android 14 on this no longer does anything with the screen off
    @Suppress("DEPRECATION")
    private val wifi by lazy {
        if (Build.VERSION.SDK_INT >= 34) null
        else applicationContext.getSystemService(WifiManager::class.java).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "AirCastify:cast").apply { setReferenceCounted(false) }
    }

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        val channel = NotificationChannel(CHANNEL, "Casting", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        scope.launch { caster.active.collect { if (it) hold() else release() } }
        scope.launch { caster.state.collect { player?.refresh() } }
        scope.launch {
            caster.state.distinctUntilChangedBy { listOf(it.playing, it.selected, it.next, it.paused, it.preparing, it.television) }
                .collect { if (session != null) getSystemService(NotificationManager::class.java).notify(ID, notification()) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, id: Int): Int {
        when (intent?.action) {
            null -> swipedAway = false // the app is on screen
            CAST -> {
                hold()
                // Always, because Android ends an app that asks for this and doesn't follow up. Both types, because
                // it takes "mediaPlayback" alone out of the foreground after a long pause.
                ServiceCompat.startForeground(this, ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                if (!caster.active.value) release()
            }
            PLAY_PAUSE -> caster.playPause()
            NEXT -> caster.state.value.next?.let(caster::play)
            STOP -> caster.stop()
        }
        return START_NOT_STICKY
    }

    private fun hold() {
        if (session != null) return
        session = MediaSession.Builder(this, TvPlayer(caster)).setSessionActivity(openApp()).build()
        awake.acquire()
        wifi?.acquire()
    }

    private fun release() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        session?.run { player.release(); release() } ?: return
        session = null
        awake.release()
        wifi?.release()
        if (swipedAway) end()
    }

    private fun end() {
        caster.quit()
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        swipedAway = true
        if (!caster.active.value) end()
    }

    override fun onDestroy() {
        if (session != null) caster.stop()
        swipedAway = false
        release()
        scope.cancel()
        super.onDestroy()
    }

    // Notification. Up to Android 12 the buttons come from here, later from the session.

    private fun openApp() = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    private fun button(icon: Int, title: String, action: String) = NotificationCompat.Action(
        icon, title, PendingIntent.getService(this, 0, Intent(this, CastService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE))

    private fun notification(): Notification {
        val state = caster.state.value
        val buttons = listOfNotNull(
            button(Media.drawable.media3_icon_play, "Play", PLAY_PAUSE).takeIf { state.casting && state.paused },
            button(Media.drawable.media3_icon_pause, "Pause", PLAY_PAUSE).takeIf { state.casting && !state.paused },
            button(Media.drawable.media3_icon_next, "Next", NEXT).takeIf { state.canSkip },
            button(Media.drawable.media3_icon_stop, "Stop", STOP),
        )
        val tv = state.television?.name ?: "TV"
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle((state.playing ?: state.selected)?.name ?: "AirCastify")
            .setContentText(if (state.casting) "Playing on $tv" else "Getting ready for $tv")
            .setContentIntent(openApp())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .apply {
                buttons.forEach(::addAction)
                session?.let { setStyle(MediaStyleNotificationHelper.MediaStyle(it).setShowActionsInCompactView(*buttons.indices.toList().toIntArray())) }
            }
            .build()
    }

    companion object {
        const val CAST = "org.aircastify.app.CAST"
        private const val PLAY_PAUSE = "org.aircastify.app.PLAY_PAUSE"
        private const val NEXT = "org.aircastify.app.NEXT"
        private const val STOP = "org.aircastify.app.STOP"
        private const val CHANNEL = "casting"
        private const val ID = 1
    }
}

/** The same rule as for the button in the app. */
private val CasterState.canSkip get() = next != null && !preparing

/** Shows the TV to Android as a player, which gives the lock screen controls and points the volume keys at the TV. */
@OptIn(UnstableApi::class)
internal class TvPlayer(private val caster: Caster) : SimpleBasePlayer(Looper.getMainLooper()) {
    private val now get() = caster.state.value

    fun refresh() = invalidateState()

    override fun getState(): State {
        val state = now
        val item = state.playing ?: state.selected ?: return State.Builder().setAvailableCommands(COMMANDS).build()
        val duration = if (item == state.selected && state.duration > 0) (state.duration * 1_000_000).toLong() else C.TIME_UNSET
        val playing = state.casting && !state.paused
        val position = if (item == state.selected) (state.position * 1000).toLong() else 0
        return State.Builder()
            .setAvailableCommands(COMMANDS.buildUpon().apply {
                if (state.tvVolume != null) addAll(*VOLUME)
                if (state.canSkip) addAll(*SKIP)
            }.build())
            .setPlaylist(listOfNotNull(entry(item, duration), state.next?.takeIf { it != item }?.let { entry(it) }))
            .setCurrentMediaItemIndex(0)
            .setPlaybackState(if (state.casting) Player.STATE_READY else Player.STATE_BUFFERING)
            .setPlayWhenReady(!state.paused, Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE)
            .setContentPositionMs(if (playing) PositionSupplier.getExtrapolating(position, 1f) else PositionSupplier.getConstant(position))
            .setDeviceInfo(DeviceInfo.Builder(DeviceInfo.PLAYBACK_TYPE_REMOTE).setMinVolume(0).setMaxVolume(100).build())
            .setDeviceVolume(state.tvVolume ?: 0)
            .build()
    }

    private fun entry(item: QueueItem, duration: Long = C.TIME_UNSET): MediaItemData {
        val about = MediaMetadata.Builder().setTitle(item.name).setArtist(now.television?.name).build()
        return MediaItemData.Builder(item.uri).setMediaItem(MediaItem.Builder().setMediaId(item.uri).setMediaMetadata(about).build())
            .setDurationUs(duration).setIsSeekable(true).build()
    }

    private fun act(action: () -> Unit): ListenableFuture<*> {
        action()
        return Futures.immediateVoidFuture()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean) = act { if (now.casting && playWhenReady == now.paused) caster.playPause() }
    override fun handleStop() = act { caster.stop() }
    override fun handleRelease() = act {}
    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int) = act {
        if (mediaItemIndex == 0) caster.seek(positionMs / 1000.0) else now.next?.let(caster::play)
    }

    override fun handleSetDeviceVolume(deviceVolume: Int, flags: Int) = act { caster.setTvVolume(deviceVolume) }
    override fun handleIncreaseDeviceVolume(flags: Int) = act { now.tvVolume?.let { caster.setTvVolume(it + 1) } }
    override fun handleDecreaseDeviceVolume(flags: Int) = act { now.tvVolume?.let { caster.setTvVolume(it - 1) } }

    private companion object {
        val COMMANDS: Player.Commands = Player.Commands.Builder().addAll(
            Player.COMMAND_PLAY_PAUSE, Player.COMMAND_STOP, Player.COMMAND_RELEASE,
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
            Player.COMMAND_GET_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_TIMELINE, Player.COMMAND_GET_METADATA, Player.COMMAND_GET_DEVICE_VOLUME,
        ).build()
        val SKIP = intArrayOf(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
        val VOLUME = intArrayOf(Player.COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS, Player.COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS)
    }
}
