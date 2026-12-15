package org.hermesmobile.app

import androidx.compose.ui.unit.IntSize
import org.hermesmobile.app.ui.PictureZoom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class MessengerPictureTest {
    private val square = IntSize(320, 320)

    @Test fun fittedWideAndTallPicturesCannotPanIntoTheirLetterbox() {
        val wide = PictureZoom().move(IntSize(1600, 400), square, 2f, 999f, -999f)
        assertEquals(160f, wide.x, .001f)
        assertEquals(0f, wide.y, .001f)
        val tall = PictureZoom().move(IntSize(400, 1600), square, 2f, 999f, -999f)
        assertEquals(0f, tall.x, .001f)
        assertEquals(-160f, tall.y, .001f)
    }

    @Test fun pinchKeepsTheFocusPointAndClampsPanAtTheActualScale() {
        val zoom = PictureZoom().move(square, square, 2f, focusX = 60f, focusY = -35f)
        assertEquals(PictureZoom(2f, -60f, 35f), zoom)
        val closer = zoom.move(square, square, 8f, 5f, -5f, 60f, -35f)
        assertEquals(PictureZoom(4f, -175f, 100f), closer)
        val edge = closer.move(square, square, 1f, 1000f, -1000f)
        assertEquals(PictureZoom(4f, 480f, -480f), edge)
        assertEquals(PictureZoom(), edge.move(square, square, .15f))
    }

    @Test fun missingViewportOrNonFiniteGestureCannotPoisonTheNextTransform() {
        val zoom = PictureZoom(2f, 5f, 7f)
        assertSame(zoom, zoom.move(square, IntSize.Zero, 2f))
        assertSame(zoom, zoom.move(IntSize.Zero, square, 2f))
        for (factor in listOf(0f, -1f, Float.POSITIVE_INFINITY, Float.NaN))
            assertSame(zoom, zoom.move(square, square, factor))
        assertSame(zoom, zoom.move(square, square, 2f, dx = Float.NaN))
        assertSame(zoom, zoom.move(square, square, 1f, focusY = Float.NEGATIVE_INFINITY))
        assertEquals(PictureZoom(2f, 4f, 8f), zoom.move(square, square, 1f, -1f, 1f))
    }
}
