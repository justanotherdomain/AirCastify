package org.aircastify.app.ui

import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.aircastify.app.CastOptions
import org.aircastify.app.CasterActions
import org.aircastify.app.CasterState
import org.aircastify.app.R
import org.aircastify.app.SubtitleChoice
import org.aircastify.app.cast.Television

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BottomSheet(title: String, onClose: () -> Unit, content: @Composable ColumnScope.() -> Unit) =
    ModalBottomSheet(onClose, sheetState = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded)), containerColor = Brand.Raised) {
        ClearNavigationBar()
        Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 20.dp)) {
            Text(title, Modifier.padding(bottom = 12.dp).semantics { heading() }, Brand.Text, style = MaterialTheme.typography.titleLarge)
            content()
        }
    }

/** Otherwise Android 10 and later darken the strip behind the three buttons, as if the sheet ended above it. */
@Composable
private fun ClearNavigationBar() {
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window
    if (Build.VERSION.SDK_INT >= 29) SideEffect { window?.isNavigationBarContrastEnforced = false }
}

@Composable
fun TelevisionSheet(state: CasterState, caster: CasterActions, onClose: () -> Unit, onChoose: (Television) -> Unit) = BottomSheet("Play on", onClose) {
    LaunchedEffect(Unit) { if (state.televisions.isEmpty() && !state.searching) caster.search() }
    val busy = state.casting || state.preparing
    state.televisions.forEach { tv ->
        val chosen = tv == state.television
        Row(
            Modifier.padding(vertical = 3.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(if (chosen) Brand.Teal.copy(alpha = .16f) else Brand.High.copy(alpha = .5f))
                .clickable(!busy, role = Role.RadioButton) { onChoose(tv) }.semantics { selected = chosen }.heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 10.dp),
            Arrangement.spacedBy(14.dp), Alignment.CenterVertically,
        ) {
            val color = if (chosen) Brand.Teal else if (busy) Brand.Quiet else Brand.Text
            Icon(Icons.Tv, null, tint = color)
            Text(tv.name, Modifier.weight(1f), color, style = MaterialTheme.typography.titleMedium)
            if (chosen) Icon(Icons.Check, null, tint = Brand.Teal)
        }
    }
    when {
        busy -> {
            Text("To use another TV, stop this video first.", Modifier.padding(top = 12.dp, bottom = 8.dp), Brand.Quiet, style = MaterialTheme.typography.bodyMedium)
            FilledTonalButton(caster::stop, Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("Stop playing") }
        }
        state.searching -> Row(Modifier.fillMaxWidth().padding(vertical = 20.dp).semantics { liveRegion = LiveRegionMode.Polite }, Arrangement.spacedBy(14.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp)
            Text(if (state.offline) "Waiting for Wi-Fi…" else "Looking for TVs on your Wi-Fi…", color = Brand.Text, style = MaterialTheme.typography.bodyLarge)
        }
        else -> {
            if (state.televisions.isEmpty()) Column(Modifier.padding(bottom = 16.dp).semantics { liveRegion = LiveRegionMode.Polite }) {
                Text("No TV found", color = Brand.Text, style = MaterialTheme.typography.titleMedium)
                Text("Three things to check:", Modifier.padding(top = 4.dp, bottom = 8.dp), Brand.Quiet, style = MaterialTheme.typography.bodyLarge)
                listOf(
                    "The TV is on, not in standby.",
                    "This phone and the TV use the same Wi-Fi, not a guest network.",
                    "Any VPN on this phone is off.",
                ).forEachIndexed { i, text ->
                    Row(Modifier.padding(vertical = 4.dp), Arrangement.spacedBy(12.dp)) {
                        Text("${i + 1}", color = Brand.Teal, style = MaterialTheme.typography.titleMedium)
                        Text(text, color = Brand.Text, style = MaterialTheme.typography.bodyLarge)
                    }
                }
                Text("Works with Samsung, LG, Sony and other DLNA TVs. Chromecast and AirPlay aren't supported.", Modifier.padding(top = 8.dp), Brand.Quiet, style = MaterialTheme.typography.bodyMedium)
            }
            FilledTonalButton(caster::search, Modifier.padding(top = 8.dp).fillMaxWidth().heightIn(min = 52.dp)) { Text("Search again") }
        }
    }
}

@Composable
fun SoundSheet(state: CasterState, caster: CasterActions, onClose: () -> Unit, onPickSubtitles: () -> Unit) = BottomSheet("Sound and subtitles", onClose) {
    val media = state.media ?: return@BottomSheet
    val options = state.options
    fun set(new: CastOptions) = caster.setOptions(new)

    if (state.hasNewOptions) Box(Modifier.padding(bottom = 12.dp)) { NewOptions { caster.cast(); onClose() } }
    Section("Sound") {
        Picker("Language", options.audio, media.audio.map { it to it.label }.ifEmpty { listOf(null to "No audio") }) { set(options.copy(audio = it)) }
        Line()
        Picker("Speakers", options.stereo, listOf(false to "Original", true to "Stereo")) { set(options.copy(stereo = it)) }
        Line()
        Picker("Volume", options.volume, listOf(1.0 to "Normal", 1.5 to "Louder (150%)", 2.0 to "Loudest (200%)")) { set(options.copy(volume = it)) }
        Line()
        Delay("Sound", options.audioDelay) { set(options.copy(audioDelay = it)) }
    }
    Section("Subtitles") {
        val file = options.subtitles as? SubtitleChoice.File
        val choices = listOfNotNull(SubtitleChoice.None to "Off", file?.let { it to it.name }) + media.subtitles.map { SubtitleChoice.Embedded(it) to it.label }
        Picker("Language", options.subtitles, choices) { set(options.copy(subtitles = it)) }
        if (options.subtitles != SubtitleChoice.None) {
            Line()
            Delay("Subtitle", options.subtitleDelay) { set(options.copy(subtitleDelay = it)) }
        }
        Line()
        TextButton(onPickSubtitles, Modifier.padding(horizontal = 4.dp).heightIn(min = 52.dp)) { Text("Use a subtitle file…") }
    }
    Text("The picture is sent in original quality, never converted.", color = Brand.Quiet, style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Text(title, Modifier.padding(bottom = 8.dp).semantics { heading() }, Brand.Teal, style = MaterialTheme.typography.labelLarge)
    Column(Modifier.padding(bottom = 20.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Brand.High.copy(alpha = .5f)), content = content)
}

@Composable
private fun Line() = HorizontalDivider(Modifier.padding(start = 16.dp), color = Brand.High)

@Composable
private fun <T> Picker(label: String, value: T, choices: List<Pair<T, String>>, onChoose: (T) -> Unit) = Box {
    var open by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.DropdownList) { open = true }.heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 8.dp),
        Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, color = Brand.Quiet, style = MaterialTheme.typography.labelMedium)
            Text(choices.firstOrNull { it.first == value }?.second ?: "", color = Brand.Text, style = MaterialTheme.typography.bodyLarge)
        }
        Icon(Icons.Down, null, tint = Brand.Quiet)
    }
    DropdownMenu(open, { open = false }, shape = RoundedCornerShape(16.dp)) {
        choices.forEach { (choice, text) ->
            DropdownMenuItem(
                { Text(text, style = MaterialTheme.typography.bodyLarge) }, { open = false; onChoose(choice) }, Modifier.semantics { selected = choice == value },
                trailingIcon = { if (choice == value) Icon(Icons.Check, null, tint = Brand.Teal) },
            )
        }
    }
}

@Composable
private fun Delay(what: String, value: Double, onChange: (Double) -> Unit) =
    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(vertical = 8.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
            Text("Delay", color = Brand.Quiet, style = MaterialTheme.typography.labelMedium)
            Text(delay(value), color = Brand.Text, style = MaterialTheme.typography.bodyLarge)
        }
        IconButton({ onChange(value - .5) }, Modifier.size(52.dp), value > -60) { Icon(Icons.Minus, "$what half a second earlier") }
        IconButton({ onChange(value + .5) }, Modifier.size(52.dp), value < 60) { Icon(Icons.Add, "$what half a second later") }
    }

private const val PEERS_SEE_YOU = "Other people in the torrent can see your IP address."

/** [start] is what the field holds at first. */
@Composable
fun LinkDialog(start: String, onAdd: (String) -> Unit, onClose: () -> Unit) {
    var link by rememberSaveable { mutableStateOf(start) }
    TorrentDialog("Paste torrent link", link.isNotBlank(), { onAdd(link) }, onClose) {
        Text("Paste a magnet link or the web address of a .torrent file. $PEERS_SEE_YOU")
        OutlinedTextField(link, { link = it }, Modifier.fillMaxWidth(), label = { Text("Link") }, placeholder = { Text("magnet:?xt=…") }, maxLines = 4)
    }
}

@Composable
fun TorrentFileDialog(uri: String, onAdd: (String) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val name by produceState("", uri) { value = withContext(Dispatchers.IO) { fileName(context, uri.toUri()) }.orEmpty() }
    TorrentDialog("Add torrent file", true, { onAdd(uri) }, onClose) {
        if (name.isNotEmpty()) Text(name, color = Brand.Text, maxLines = 3, overflow = TextOverflow.Ellipsis)
        Text(PEERS_SEE_YOU)
    }
}

@Composable
private fun TorrentDialog(title: String, ready: Boolean, onAdd: () -> Unit, onClose: () -> Unit, content: @Composable ColumnScope.() -> Unit) = AlertDialog(
    onDismissRequest = onClose,
    confirmButton = { TextButton({ onAdd(); onClose() }, enabled = ready) { Text("Add") } },
    dismissButton = { TextButton(onClose) { Text("Cancel") } },
    title = { Text(title) },
    text = { Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(16.dp), content = content) },
)

@Composable
fun AboutSheet(onClose: () -> Unit) {
    val context = LocalContext.current
    var reading by rememberSaveable { mutableStateOf<String?>(null) }
    reading?.let { file ->
        return LicenceSheet(file.removeSuffix(".txt"), context.assets.open("licenses/$file").bufferedReader().readText()) { reading = null }
    }
    BottomSheet("About", onClose) {
        Row(Modifier.padding(bottom = 12.dp), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
            Box(Modifier.size(68.dp).clip(RoundedCornerShape(18.dp)).background(Brand.Sea), Alignment.Center) {
                Image(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.size(96.dp))
            }
            Column {
                Text("AirCastify", color = Brand.Text, style = MaterialTheme.typography.titleLarge)
                Text("Version ${context.packageManager.getPackageInfo(context.packageName, 0).versionName}", color = Brand.Quiet, style = MaterialTheme.typography.bodyMedium)
            }
        }
        Text("No account, no ads, no tracking, nothing to unlock.", Modifier.padding(bottom = 12.dp), Brand.Text, style = MaterialTheme.typography.bodyLarge)
        FilledTonalButton({ runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, "https://github.com/justanotherdomain/AirCastify".toUri())) } },
            Modifier.padding(bottom = 20.dp).fillMaxWidth().heightIn(min = 52.dp)) { Text("AirCastify on GitHub") }
        Text("If casting stops when the screen is off, set AirCastify to “Don't optimise” in the battery settings.", color = Brand.Quiet, style = MaterialTheme.typography.bodyMedium)
        TextButton({ runCatching { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } },
            Modifier.padding(bottom = 12.dp).heightIn(min = 48.dp), contentPadding = PaddingValues(0.dp)) { Text("Open battery settings") }
        Section("Licences") {
            context.assets.list("licenses").orEmpty().forEachIndexed { i, file ->
                if (i > 0) Line()
                Text(file.removeSuffix(".txt"), Modifier.fillMaxWidth().clickable(role = Role.Button) { reading = file }.padding(16.dp), Brand.Text, style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

/** Some licence files run to thousands of lines, so only those on screen are laid out. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LicenceSheet(title: String, text: String, onBack: () -> Unit) =
    ModalBottomSheet(onBack, sheetState = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded)), containerColor = Brand.Raised) {
        ClearNavigationBar()
        BackHandler(onBack = onBack)
        val paragraphs = remember(text) { text.split(Regex("\n\\s*\n")) }
        LazyColumn(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { Text(title, Modifier.semantics { heading() }, Brand.Text, style = MaterialTheme.typography.titleLarge) }
            items(paragraphs) { Text(it.trim('\n'), color = Brand.Quiet, style = MaterialTheme.typography.bodyMedium) }
        }
    }
