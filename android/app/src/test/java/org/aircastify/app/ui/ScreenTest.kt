package org.aircastify.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.aircastify.app.CasterState
import org.aircastify.app.Demo
import org.aircastify.app.Demo.casting
import org.aircastify.app.Demo.ready
import org.aircastify.app.DemoCaster
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [30, 36], qualifiers = "w412dp-h892dp-xhdpi")
class ScreenTest {
    @get:Rule val screen = createAndroidComposeRule<ComponentActivity>()
    private lateinit var caster: DemoCaster
    private var casts = 0

    private fun show(state: CasterState) {
        caster = DemoCaster(state, nearby = emptyList())
        screen.setContent { AirCastifyScreen(caster) { casts++ } }
    }

    private fun tap(label: String) = screen.onNodeWithContentDescription(label).performClick()
    private fun tapText(text: String) = screen.onNodeWithText(text).performClick()
    private fun called() = screen.runOnIdle { caster.calls.toList() }

    // The height that a phone of 851 dp leaves between its bars
    @Test @Config(qualifiers = "w393dp-h776dp-xhdpi") fun `the start screen shows a missing Wi-Fi without scrolling`() {
        show(Demo.empty.copy(offline = true))
        val notice = screen.onNodeWithText("Waiting for Wi-Fi", substring = true).fetchSemanticsNode()
        val height = screen.onRoot().fetchSemanticsNode().size.height
        assertTrue("it ends at ${notice.positionInRoot.y + notice.size.height} of $height", notice.positionInRoot.y + notice.size.height < height)
    }

    @Test fun `play sends the selected video to the TV`() {
        show(ready)
        tap("Play on TV")
        assertEquals(listOf("play Evening Sail", "cast"), called())
        assertEquals(1, casts)
    }

    @Test fun `play without a TV asks for one and then plays`() {
        show(ready.copy(television = null))
        tap("Play on TV")
        assertFalse("cast" in called())
        tapText("Samsung 7 Series (55)")
        assertEquals(listOf("choose Samsung 7 Series (55)", "play Evening Sail", "cast"), called().takeLast(3))
    }

    @Test fun `the video waiting for a TV survives turning the phone`() {
        caster = DemoCaster(ready.copy(television = null), nearby = emptyList())
        val phone = StateRestorationTester(screen)
        phone.setContent { AirCastifyScreen(caster) { casts++ } }
        tap("Play on TV")
        phone.emulateSavedInstanceStateRestore()
        tapText("Samsung 7 Series (55)")
        assertEquals(listOf("choose Samsung 7 Series (55)", "play Evening Sail", "cast"), called().takeLast(3))
        assertEquals(1, casts)
    }

    @Test fun `choosing a TV alone plays nothing`() {
        show(ready)
        tapText("Living Room")
        tapText("Samsung 7 Series (55)")
        assertEquals(listOf("choose Samsung 7 Series (55)"), called())
    }

    @Test fun `the TV can't be changed while it plays`() {
        show(casting)
        tapText("Living Room")
        screen.onNodeWithText("Samsung 7 Series (55)").assertIsNotEnabled()
        tapText("Stop playing")
        assertEquals(listOf("stop"), called())
    }

    @Test fun `scrubbing seeks once, on release`() {
        show(casting)
        val bar = screen.onNodeWithContentDescription("Position")
        bar.performTouchInput { down(Offset(10f, centerY)); moveTo(Offset(width * .3f, centerY)); moveTo(Offset(width * .5f, centerY)) }
        screen.onNodeWithText("Let go to jump here", useUnmergedTree = true).assertExists()
        assertEquals(emptyList<String>(), called())
        bar.performTouchInput { up() }
        assertEquals(listOf("seek 1260"), called())
    }

    @Test fun `TalkBack hears a time and can move the timeline`() {
        show(casting.copy(paused = true))
        val bar = screen.onNodeWithContentDescription("Position")
        bar.assert(hasStateDescription("14 minutes 33 seconds of 42 minutes"))
        bar.performSemanticsAction(SemanticsActions.SetProgress) { it(.25f) }
        assertEquals(listOf("seek 630"), called())
    }

    @Test fun `tapping a queued video plays it and the one on the TV is left alone`() {
        show(casting)
        screen.onNodeWithText("Before the Storm").performScrollTo().performClick()
        assertEquals("play Before the Storm", called()[1])
    }

    @Test fun `removing a video`() {
        show(ready)
        screen.onNodeWithContentDescription("Remove Before the Storm").performScrollTo().performClick()
        assertEquals(listOf("remove Before the Storm"), called())
        screen.onNodeWithText("Before the Storm").assertDoesNotExist()
    }

    @Test fun `changed sound can be applied`() {
        show(casting)
        tapText("Sound and subtitles")
        tapText("Speakers")
        tapText("Stereo")
        assertTrue(caster.state.value.options.stereo)
        screen.onAllNodesWithText("Apply").onLast().performClick() // the one in the sheet, not the one behind it
        assertEquals("cast", called().last())
    }

    @Test fun `errors can be dismissed`() {
        show(ready.copy(error = "Lost contact with the TV."))
        tapText("OK")
        screen.onNodeWithText("Lost contact with the TV.").assertDoesNotExist()
    }

    @Test fun `everything that can be tapped has a name and is big enough`() {
        show(casting.copy(options = ready.options.copy(stereo = true)))
        screen.onAllNodes(hasClickAction()).fetchSemanticsNodes().forEach { node ->
            val name = node.config.getOrNull(SemanticsProperties.ContentDescription) ?: node.config.getOrNull(SemanticsProperties.Text)
            assertTrue("$node has no name", !name.isNullOrEmpty())
            val least = with(screen.density) { 48.dp.toPx() }
            // Material makes the area that takes a touch bigger than small buttons look
            val area = node.touchBoundsInRoot
            assertTrue("$name is too small", maxOf(area.height, node.size.height.toFloat()) >= least && maxOf(area.width, node.size.width.toFloat()) >= least)
        }
    }
}
