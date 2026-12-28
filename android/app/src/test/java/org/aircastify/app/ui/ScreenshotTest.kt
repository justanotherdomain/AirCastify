package org.aircastify.app.ui

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureScreenRoboImage
import org.aircastify.app.CasterState
import org.aircastify.app.Demo
import org.aircastify.app.Demo.casting
import org.aircastify.app.Demo.ready
import org.aircastify.app.DemoCaster
import org.aircastify.app.TorrentStatus
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

private const val PHONE = "w412dp-h892dp-xhdpi"

/** Pictures of every main state, for people to look at. They land in the folder of the "shots" property. */
@OptIn(ExperimentalRoborazziApi::class, ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [30, 36], qualifiers = PHONE)
class ScreenshotTest {
    /** Robolectric can keep room for system bars, but hides the class that does it. */
    @get:Rule(order = 0) val bars = object : ExternalResource() {
        override fun before() {
            // Older phones mostly have the three buttons, which need more room than the gesture line
            val navigation = if (RuntimeEnvironment.getApiLevel() == 30) "THREE_BUTTON_NAVIGATION" else "GESTURAL_NAVIGATION"
            val ui = Class.forName("org.robolectric.shadows.SystemUi")
            val display = ui.getDeclaredMethod("systemUiForDefaultDisplay").apply { isAccessible = true }(null)
            for ((method, constant) in listOf("setStatusBarBehavior" to "STANDARD_STATUS_BAR", "setNavigationBarBehavior" to navigation))
                ui.declaredMethods.first { it.name == method }.apply { isAccessible = true }(display, ui.getDeclaredField(constant).apply { isAccessible = true }[null])
        }
    }

    @get:Rule(order = 1) val screen = createAndroidComposeRule<ComponentActivity>()

    private fun show(name: String, state: CasterState, picture: Boolean = state.selected?.isTorrent == false && state.media != null, settle: Boolean = true, offered: String? = null, act: () -> Unit = {}) {
        screen.runOnUiThread { screen.activity.enableEdgeToEdge(SystemBarStyle.dark(0), SystemBarStyle.dark(0)) } // as MainActivity does
        val caster = DemoCaster(state, nearby = emptyList())
        screen.setContent { AirCastifyScreen(caster, offered) }
        if (picture) screen.waitUntilExactlyOneExists(hasTestTag("picture"), 10_000)
        act()
        if (settle) screen.waitForIdle() else repeat(60) {
            screen.mainClock.advanceTimeByFrame()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        }
        captureScreenRoboImage("${System.getProperty("shots")}/api${RuntimeEnvironment.getApiLevel()}/$name.png")
    }

    private fun tapText(text: String) = screen.onNodeWithText(text).performClick()

    @Test fun empty() = show("01-empty", Demo.empty)
    @Test @Config(qualifiers = "w393dp-h851dp-xhdpi") fun emptyOffline() = show("01-empty-offline", Demo.empty.copy(televisions = emptyList(), television = null, offline = true))
    @Test fun ready() = show("02-ready", ready)
    @Test fun casting() = show("03-casting", casting)

    @Test fun scrubbing() = show("04-scrubbing", casting) {
        screen.onNodeWithContentDescription("Position").performTouchInput {
            down(Offset(width * .35f, centerY)); moveBy(Offset(60f, 0f)); moveTo(Offset(width * .72f, centerY))
        }
        repeat(30) { Thread.sleep(50); screen.waitForIdle() } // the frame is drawn on another thread
    }

    @Test fun tvFound() = show("05-tv-found", ready) { tapText("Living Room") }
    @Test fun tvNone() = show("06-tv-none", ready.copy(televisions = emptyList(), television = null)) { tapText("Choose a TV") }
    @Test fun tvSearching() = show("07-tv-searching", ready.copy(televisions = emptyList(), television = null, searching = true)) { tapText("Searching…") }
    @Test fun sound() = show("08-sound", casting.copy(options = ready.options.copy(stereo = true))) { tapText("Sound and subtitles") }
    @Test fun notice() = show("09-notice", casting.copy(options = ready.options.copy(stereo = true)))
    @Test fun preparing() = show("10-preparing", ready.copy(preparing = true))
    @Test fun error() = show("11-error", ready.copy(error = "Lost contact with the TV."))
    @Test fun torrent() = show("12-torrent-offline", ready.copy(selected = Demo.storm, torrent = TorrentStatus(34, 100, 12), offline = true, openingTorrents = 1))
    @Test fun longName() = show("13-long-name", casting.copy(selected = Demo.harbour, paused = true))
    @Test fun about() = show("14-about", ready) { screen.onNodeWithContentDescription("About AirCastify").performClick() }
    @Test fun add() = show("15-add-menu", ready) { tapText("Add") }
    // Under Robolectric any text field in a dialog keeps the screen busy for ever
    @Test fun link() = show("16-paste-link", Demo.empty, settle = false) { tapText("Paste torrent link") }

    @Test fun torrentFromOutside() {
        Robolectric.setupContentProvider(OpenTest.Files::class.java, "files")
        show("17-torrent-from-outside", ready, offered = "content://files/Harbour.at.Dawn.S01.torrent") { repeat(10) { Thread.sleep(50); screen.waitForIdle() } }
    }

    @Test @Config(qualifiers = "w892dp-h412dp-land-xhdpi") fun landscape() = show("20-landscape", casting)
    @Test @Config(qualifiers = "w892dp-h412dp-land-xhdpi") fun landscapeEmpty() = show("21-landscape-empty", Demo.empty)
    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi") fun small() = show("22-small-phone", casting)
    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi") fun smallEmpty() = show("23-small-phone-empty", Demo.empty)
    @Test @Config(qualifiers = "w1280dp-h800dp-land-hdpi") fun tablet() = show("24-tablet", casting)
    @Test @Config(qualifiers = "w800dp-h1280dp-port-hdpi") fun tabletUpright() = show("25-tablet-upright", casting)

    @Test @Config(fontScale = 2f) fun largeText() = show("30-large-text", casting.copy(selected = Demo.harbour))
    @Test @Config(fontScale = 2f) fun largeTextEmpty() = show("31-large-text-empty", Demo.empty)
    @Test @Config(fontScale = 2f) fun largeTextSound() = show("32-large-text-sound", ready) { screen.onNodeWithText("Sound and subtitles").performScrollTo().performClick() }
}
