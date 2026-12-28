package org.aircastify.app.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import org.aircastify.app.CasterActions
import org.aircastify.app.CasterState
import org.aircastify.app.QueueItem

enum class Sheet { Televisions, Sound, Link, About }

/** Things only the screen itself decides, shared by its parts. */
class Desk(
    val caster: CasterActions,
    val open: (Sheet) -> Unit,
    val addVideos: () -> Unit,
    val addTorrent: () -> Unit,
    val play: (QueueItem) -> Unit,
    val playPause: () -> Unit,
)

/** [offered] is a magnet link or torrent file from another app. Nothing is downloaded before the person agrees. */
@Composable
fun AirCastifyScreen(caster: CasterActions, offered: String? = null, onAnswered: (String) -> Unit = {}, onCast: () -> Unit = {}) {
    val state by caster.state.collectAsStateWithLifecycle()
    var sheet by rememberSaveable { mutableStateOf<Sheet?>(null) }
    var waiting by rememberSaveable { mutableStateOf<String?>(null) } // address of the video to play once a TV is chosen
    var scrub by remember { mutableStateOf<Double?>(null) }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    fun open(uris: List<Uri>) { scope.launch { caster.open(context, uris) } }
    // Many phones don't know .mkv or .torrent and call them plain data
    val videoPicker = rememberLauncherForActivityResult(OpenMultipleDocuments(), ::open)
    val torrentPicker = rememberLauncherForActivityResult(OpenDocument()) { open(listOfNotNull(it)) }
    val subtitlePicker = rememberLauncherForActivityResult(OpenDocument()) { it?.let { file -> caster.useSubtitleFile(file.toString()) } }

    fun play(item: QueueItem) {
        if (state.television == null) {
            if (!state.casting && !state.preparing) caster.select(item)
            waiting = item.uri
            sheet = Sheet.Televisions
        } else {
            onCast()
            caster.play(item)
        }
    }

    val desk = Desk(
        caster,
        open = { sheet = it },
        addVideos = { videoPicker.launch(arrayOf("video/*", "application/x-matroska", "application/octet-stream")) },
        addTorrent = { torrentPicker.launch(arrayOf("application/x-bittorrent", "application/octet-stream")) },
        play = ::play,
        playPause = { if (state.isOnTv) caster.playPause() else state.selected?.let(::play) },
    )

    AirCastifyTheme {
        Box(Modifier.fillMaxSize().background(Brand.Navy)) {
            if (state.queue.isEmpty()) Welcome(state, desk) else Player(state, desk, scrub) { scrub = it }
            // Keep the clock and the navigation buttons readable over whatever scrolls behind them
            Box(Modifier.fillMaxWidth().windowInsetsTopHeight(WindowInsets.statusBars)
                .background(Brush.verticalGradient(listOf(Brand.Navy.copy(alpha = .7f), Color.Transparent))))
            if (state.queue.isNotEmpty()) Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().windowInsetsBottomHeight(WindowInsets.navigationBars)
                .background(Brush.verticalGradient(0f to Color.Transparent, .4f to Brand.Navy.copy(alpha = .88f))))
        }

        fun close() { sheet = null; waiting = null }
        when (sheet) {
            Sheet.Televisions -> TelevisionSheet(state, caster, ::close) { tv ->
                caster.choose(tv)
                state.queue.find { it.uri == waiting }?.let { onCast(); caster.play(it) }
                close()
            }
            Sheet.Sound -> SoundSheet(state, caster, ::close) {
                subtitlePicker.launch(arrayOf("application/x-subrip", "text/*", "application/octet-stream"))
            }
            Sheet.Link -> LinkDialog("", caster::addLink, ::close)
            Sheet.About -> AboutSheet(::close)
            null -> {}
        }
        offered?.let { address ->
            key(address) {
                if (address.startsWith("content:")) TorrentFileDialog(address, caster::addTorrentFile) { onAnswered(address) }
                else LinkDialog(address, caster::addLink) { onAnswered(address) }
            }
        }
        state.error?.let { message ->
            AlertDialog(
                onDismissRequest = caster::dismissError,
                confirmButton = { TextButton(caster::dismissError) { Text("OK") } },
                title = { Text("Something went wrong") },
                text = { Text(message) },
            )
        }
    }
}

@Composable
private fun Player(state: CasterState, desk: Desk, scrub: Double?, onScrub: (Double?) -> Unit) {
    val poster = @Composable { modifier: Modifier, inset: WindowInsets -> Poster(state, scrub, desk, inset, modifier) }
    val controls = @Composable { low: Boolean -> Controls(state, desk, scrub, low, onScrub) }
    val bars = WindowInsets.safeDrawing
    val bottom = bars.only(WindowInsetsSides.Bottom).asPaddingValues().calculateBottomPadding() + 16.dp

    BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Horizontal))) {
        val top = bars.asPaddingValues().calculateTopPadding()
        val sides = bars.only(WindowInsetsSides.Horizontal)
        when {
            // A phone on its side: the picture on the left, everything else scrolls on the right
            maxHeight < 480.dp -> Row {
                poster(Modifier.weight(1f).fillMaxHeight(), bars.only(WindowInsetsSides.Start + WindowInsetsSides.Vertical))
                LazyColumn(Modifier.weight(1f).windowInsetsPadding(bars.only(WindowInsetsSides.End)), contentPadding = PaddingValues(top = top + 4.dp, bottom = bottom)) {
                    item { controls(true) }
                    queue(state, desk, low = true)
                }
            }
            maxWidth >= 840.dp -> Row(Modifier.windowInsetsPadding(sides).padding(horizontal = 24.dp), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                Column(Modifier.weight(1.3f).verticalScroll(rememberScrollState()).padding(top = top + 24.dp, bottom = bottom)) {
                    poster(Modifier.fillMaxWidth().aspectRatio(16f / 9).clip(RoundedCornerShape(24.dp)), WindowInsets(0))
                    controls(false)
                }
                LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(top = top + 16.dp, bottom = bottom)) { queue(state, desk) }
            }
            else -> {
                val card = maxWidth > 640.dp // a tablet held upright
                val width = minOf(maxWidth, 640.dp)
                LazyColumn(Modifier.fillMaxHeight().widthIn(max = 640.dp).align(Alignment.TopCenter), contentPadding = PaddingValues(top = if (card) top + 24.dp else 0.dp, bottom = bottom)) {
                    item {
                        if (card) poster(Modifier.fillMaxWidth().aspectRatio(16f / 9).clip(RoundedCornerShape(24.dp)), WindowInsets(0))
                        else poster(Modifier.fillMaxWidth().height(width * 9 / 16 + top + 24.dp), bars.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                    }
                    item { controls(false) }
                    queue(state, desk)
                }
            }
        }
    }
}

private fun LazyListScope.queue(state: CasterState, desk: Desk, low: Boolean = false) {
    item(key = "up next") { QueueHeader(desk, if (low) 6.dp else 20.dp) }
    items(state.queue, key = { it.uri }) { QueueRow(it, state, desk, Modifier.animateItem()) }
}
