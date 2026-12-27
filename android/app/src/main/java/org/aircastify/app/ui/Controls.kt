package org.aircastify.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.aircastify.app.CasterState

@Composable
fun Controls(state: CasterState, desk: Desk, scrub: Double?, low: Boolean, onScrub: (Double?) -> Unit) =
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Timeline(state, desk, scrub, onScrub)
        Transport(state, desk)
        val row = if (low) 52.dp else 64.dp // on its side, a phone should still show that Up Next follows
        Column(Modifier.padding(top = if (low) 6.dp else 20.dp).fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Brand.Raised)) {
            TelevisionRow(state, desk, row)
            HorizontalDivider(Modifier.padding(start = 56.dp), color = Brand.High)
            Setting(Icons.Tune, "Sound and subtitles", state.media?.let { state.options.summary() } ?: "Reading tracks…", state.media != null, height = row) { desk.open(Sheet.Sound) }
            state.tvVolume?.let { volume ->
                HorizontalDivider(Modifier.padding(start = 56.dp), color = Brand.High)
                Row(Modifier.padding(start = 18.dp, end = 26.dp).heightIn(min = row), Arrangement.spacedBy(22.dp), Alignment.CenterVertically) {
                    Icon(Icons.Volume, null, tint = Brand.Quiet)
                    SeekBar(volume / 100f, "TV volume", "$volume percent", { desk.caster.setTvVolume((it * 100).toInt()) })
                }
            }
        }
        Notices(state, desk)
    }

@Composable
private fun Timeline(state: CasterState, desk: Desk, scrub: Double?, onScrub: (Double?) -> Unit) {
    val whole = state.duration
    val now = (scrub ?: state.position).toInt().toDouble() // whole seconds: the slider moves and speaks once a second at most
    val ready = whole > 0
    SeekBar(
        value = if (ready) (now / whole).toFloat() else 0f,
        label = "Position",
        // Seconds only when the clock stands still, or TalkBack would read every one of them
        spoken = "${spoken(now, precise = !state.isOnTv || state.paused || scrub != null)} of ${spoken(whole, precise = whole < 60)}",
        onDone = { desk.caster.seek(it * whole) },
        enabled = ready,
        onDrag = { onScrub(it?.times(whole)) },
    )
    Row(Modifier.fillMaxWidth().offset(y = (-8).dp).clearAndSetSemantics {}, Arrangement.SpaceBetween) {
        Text(clock(now, whole), color = Brand.Text, style = MaterialTheme.typography.labelMedium)
        Text(if (ready) clock(whole) else "–:––", color = Brand.Quiet, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun Transport(state: CasterState, desk: Desk) = Row(Modifier.widthIn(max = 400.dp).fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
    val ready = state.media != null
    Key(Icons.Stop, "Stop", state.casting) { desk.caster.stop() }
    Key(Icons.Back, "Back 10 seconds", ready, "10") { desk.caster.seek((state.position - 10).coerceAtLeast(0.0)) }
    PlayKey(state, desk)
    Key(Icons.Forward, "Forward 30 seconds", ready, "30") { desk.caster.seek((state.position + 30).coerceAtMost(state.duration)) }
    Key(Icons.Next, "Next video", state.next != null && !state.preparing) { state.next?.let(desk.play) }
}

@Composable
private fun Key(icon: ImageVector, label: String, enabled: Boolean, number: String? = null, onClick: () -> Unit) =
    IconButton(onClick, Modifier.size(56.dp), enabled) {
        val color = if (enabled) Brand.Text else Brand.Quiet.copy(alpha = .35f)
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, label, Modifier.size(if (number == null) 32.dp else 38.dp), tint = color)
            number?.let {
                // Part of the drawing, so it keeps its size when text is enlarged
                val size = with(LocalDensity.current) { 10.5.dp.toSp() }
                Text(it, Modifier.padding(top = 3.dp).clearAndSetSemantics {}, color, fontSize = size, lineHeight = size, fontWeight = FontWeight.ExtraBold)
            }
        }
    }

/** The one warm thing on the screen: the sail from the icon. */
@Composable
private fun PlayKey(state: CasterState, desk: Desk) {
    val enabled = state.media != null && !state.preparing
    val playing = state.isOnTv && !state.paused
    Box(Modifier.size(84.dp), Alignment.Center) {
        if (state.preparing) CircularProgressIndicator(Modifier.size(84.dp), strokeWidth = 3.dp)
        Box(
            Modifier.size(74.dp).clip(CircleShape)
                .background(if (enabled) Brand.Sail else SolidColor(Brand.High))
                .clickable(enabled, role = Role.Button, onClick = desk.playPause)
                .semantics { contentDescription = if (playing) "Pause" else "Play on TV" },
            Alignment.Center,
        ) { Icon(if (playing) Icons.Pause else Icons.Play, null, Modifier.size(44.dp), tint = if (enabled) Brand.Navy else Brand.Quiet.copy(alpha = .5f)) }
    }
}

@Composable
fun TelevisionRow(state: CasterState, desk: Desk, height: Dp = 64.dp) {
    Setting(
        Icons.Tv,
        "TV",
        state.television?.name ?: if (state.searching) "Searching…" else "Choose a TV",
        strong = true, height = height,
    ) { desk.open(Sheet.Televisions) }
}

/** A row that names a choice, shows what is chosen now and opens the place to change it. */
@Composable
private fun Setting(icon: ImageVector, title: String, value: String, enabled: Boolean = true, strong: Boolean = false, height: Dp, onClick: () -> Unit) =
    Row(
        Modifier.fillMaxWidth().clickable(enabled, role = Role.Button, onClick = onClick).heightIn(min = height).padding(horizontal = 18.dp, vertical = 6.dp),
        Arrangement.spacedBy(14.dp), Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = if (strong) Brand.Teal else Brand.Quiet)
        Column(Modifier.weight(1f)) {
            Text(title, color = Brand.Quiet, style = MaterialTheme.typography.labelMedium)
            Text(value, color = if (strong) Brand.Teal else Brand.Text, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Icon(Icons.Down, null, tint = Brand.Quiet)
    }

@Composable
fun Notices(state: CasterState, desk: Desk) {
    if (state.offline) Notice("Waiting for Wi-Fi. Connect this phone to the same network as your TV.", Icons.Offline)
    if (state.openingTorrents > 0) Notice("Getting the torrent's file list…", button = "Cancel") { desk.caster.cancelTorrents() }
    if (state.preparing) Notice("Getting your video ready. The picture stays in original quality.", button = "Cancel") { desk.caster.stop() }
    if (state.hasNewOptions) NewOptions { desk.caster.cast() }
}

@Composable
fun NewOptions(onApply: () -> Unit) = Notice("Your sound and subtitle changes aren't on the TV yet.", Icons.Tune, "Apply", onApply)

/** Without an [icon] it shows that something is going on. */
@Composable
fun Notice(text: String, icon: ImageVector? = null, button: String? = null, onClick: () -> Unit = {}) =
    Row(
        Modifier.padding(top = 12.dp).fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Brand.Teal.copy(alpha = .16f))
            .heightIn(min = 60.dp).padding(start = 18.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        Arrangement.spacedBy(14.dp), Alignment.CenterVertically,
    ) {
        if (icon != null) Icon(icon, null, tint = Brand.Teal) else CircularProgressIndicator(Modifier.size(24.dp).padding(2.dp), strokeWidth = 2.5.dp)
        Text(text, Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }, Brand.Text, style = MaterialTheme.typography.bodyMedium)
        if (button != null) TextButton(onClick) { Text(button) }
    }
