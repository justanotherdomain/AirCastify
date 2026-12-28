package org.aircastify.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.aircastify.app.CasterState
import org.aircastify.app.QueueItem
import org.aircastify.app.R

@Composable
fun QueueHeader(desk: Desk, above: Dp) = Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = above, bottom = 4.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
    var adding by remember { mutableStateOf(false) }
    Text("Up Next", Modifier.semantics { heading() }, Brand.Text, style = MaterialTheme.typography.titleLarge)
    Box {
        FilledTonalButton({ adding = true }, Modifier.heightIn(min = 48.dp), contentPadding = ButtonDefaults.ButtonWithIconContentPadding) {
            Icon(Icons.Add, null, Modifier.padding(end = 8.dp).size(20.dp))
            Text("Add")
        }
        DropdownMenu(adding, { adding = false }, shape = RoundedCornerShape(16.dp)) {
            @Composable
            fun choice(text: String, icon: ImageVector, action: () -> Unit) =
                DropdownMenuItem({ Text(text, style = MaterialTheme.typography.bodyLarge) }, { adding = false; action() }, leadingIcon = { Icon(icon, null) })
            choice("Videos…", Icons.Film, desk.addVideos)
            HorizontalDivider(color = Brand.Quiet.copy(alpha = .25f))
            choice("Torrent file…", Icons.File, desk.addTorrent)
            choice("Paste torrent link…", Icons.Link) { desk.open(Sheet.Link) }
        }
    }
}

@Composable
fun QueueRow(item: QueueItem, state: CasterState, desk: Desk, modifier: Modifier = Modifier) {
    val selected = item == state.selected
    val onTv = state.casting && item == (state.playing ?: state.selected)
    Row(
        modifier.padding(horizontal = 12.dp, vertical = 2.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp))
            .background(if (selected) Brand.Raised else Color.Transparent),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Tapping what is already on the TV does nothing, rather than starting it again
        Row(
            Modifier.weight(1f).clickable(!onTv, onClickLabel = "Play on TV", role = Role.Button) { desk.play(item) }.heightIn(min = 56.dp).padding(start = 12.dp, top = 8.dp, bottom = 8.dp),
            Arrangement.spacedBy(14.dp), Alignment.CenterVertically,
        ) {
            Icon(if (onTv) Icons.Tv else Icons.Film, if (onTv) "On the TV" else null, tint = if (selected) Brand.Teal else Brand.Quiet)
            Column(Modifier.weight(1f)) {
                Text(item.name, color = Brand.Text, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = if (selected) FontWeight.SemiBold else null)
                if (item.isTorrent) Text("Torrent", color = Brand.Quiet, style = MaterialTheme.typography.labelMedium)
            }
        }
        IconButton({ desk.caster.remove(item) }, Modifier.size(52.dp)) { Icon(Icons.Close, "Remove ${item.name}", Modifier.size(20.dp), tint = Brand.Quiet) }
    }
}

/** What someone sees first: what the app is for and the one thing to do next. */
@Composable
fun Welcome(state: CasterState, desk: Desk) = BoxWithConstraints(Modifier.fillMaxSize().background(Brand.Sea).windowInsetsPadding(WindowInsets.safeDrawing)) {
    val height = maxHeight
    val low = maxHeight < 480.dp
    val art = @Composable { size: Int -> Image(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.size(size.dp)) }
    val content = @Composable {
        Text("Play any video\non your TV", Modifier.semantics { heading() }, Brand.Text, style = MaterialTheme.typography.headlineMedium)
        Text("Add a video from this phone, choose your TV and press play. The picture arrives in original quality.",
            Modifier.padding(top = 10.dp, bottom = 24.dp), Brand.Text.copy(alpha = .88f), style = MaterialTheme.typography.bodyLarge)
        Row(
            Modifier.fillMaxWidth().clip(CircleShape).background(Brand.Sail).clickable(role = Role.Button, onClick = desk.addVideos).heightIn(min = 60.dp).padding(horizontal = 20.dp, vertical = 12.dp),
            Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally), Alignment.CenterVertically,
        ) {
            Icon(Icons.Add, null, tint = Brand.Navy)
            Text("Add videos", color = Brand.Navy, style = MaterialTheme.typography.titleMedium)
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), Arrangement.SpaceEvenly) {
            TextButton(desk.addTorrent, Modifier.heightIn(min = 48.dp)) { Text("Torrent file") }
            TextButton({ desk.open(Sheet.Link) }, Modifier.heightIn(min = 48.dp)) { Text("Paste torrent link") }
        }
        Column(Modifier.clip(RoundedCornerShape(20.dp)).background(Brand.Raised)) { TelevisionRow(state, desk) }
        Notices(state, desk)
    }
    Row(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterVertically) {
        if (low) Box(Modifier.weight(.7f), Alignment.Center) { art(360) }
        // The art takes whatever height the words, buttons and notices leave
        val notices = listOf(state.offline, state.openingTorrents > 0).count { it }
        Column(
            Modifier.weight(1f, fill = false).widthIn(max = 480.dp).verticalScroll(rememberScrollState()).heightIn(min = height).padding(horizontal = 24.dp, vertical = 16.dp),
            if (low) Arrangement.Center else Arrangement.SpaceBetween,
        ) {
            if (!low) Box(Modifier.fillMaxWidth(), Alignment.Center) { art((height - (410 + 84 * notices).dp * LocalDensity.current.fontScale).value.toInt().coerceIn(140, 420)) }
            Column { content() }
        }
    }
    AboutButton(desk, Modifier.align(Alignment.TopEnd))
}
