package org.aircastify.app.ui

import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathNode
import androidx.compose.ui.graphics.vector.VectorGroup
import androidx.compose.ui.graphics.vector.VectorNode
import androidx.compose.ui.graphics.vector.VectorPath
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IconsTest {
    private fun VectorNode.paths(): List<VectorPath> = if (this is VectorGroup) flatMap { it.paths() } else listOf(this as VectorPath)

    /** Android 11 draws such a move in the wrong place. Robolectric doesn't, so a screenshot can't catch it. */
    @Test fun `no icon makes a relative move after closing a shape`() {
        val icons = Icons::class.java.declaredMethods.filter { it.returnType == ImageVector::class.java && it.parameterCount == 0 }
        assertTrue("found only ${icons.size} icons", icons.size > 15)
        for (icon in icons) for (path in (icon(Icons) as ImageVector).root.paths())
            assertFalse(icon.name, path.pathData.zipWithNext().any { (a, b) -> a == PathNode.Close && b is PathNode.RelativeMoveTo })
    }
}
