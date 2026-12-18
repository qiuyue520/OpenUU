package ren.onekb.openuu

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteMousePadTest {
    private val events = mutableListOf<List<Int>>()
    private val positions = mutableListOf<Offset>()
    private val wheel = mutableListOf<Pair<Float, Int>>()
    private val anchors = mutableListOf<Offset>()
    private val center = Offset(.5f, .5f)
    private val input = MousePadInput(
        center, { positions.add(it) },
        { _, type, button, count -> events.add(listOf(type, button, count)) },
        { position, _, dy, phase, _ ->
            anchors.add(position)
            wheel.add(dy to phase)
        }
    )

    @Test
    fun anchorStaysOnScreenAndSurvivesZeroTravel() {
        assertEquals(.75f, mousePadAnchor(.5f, 25f, 100f), .0001f)
        assertEquals(1f, mousePadAnchor(.95f, 50f, 100f), .0001f)
        assertEquals(0f, mousePadAnchor(.05f, -50f, 100f), .0001f)
        assertEquals(.8f, mousePadAnchor(.8f, 20f, 0f), .0001f)
    }

    @Test
    fun dragPinsTheButtonAndReleasesExactlyOnceOnCancellation() {
        assertTrue(input.press(0))
        assertFalse(input.press(1))
        input.aim(Offset(.6f, .4f))
        input.release()
        input.release()
        assertEquals(listOf(listOf(0, 0, 0), listOf(1, 0, 1), listOf(3, 0, 1), listOf(2, 0, 1)), events)
        assertEquals(.6f, positions.single().x, .0001f)
        assertEquals(.4f, positions.single().y, .0001f)
        assertTrue(input.press(1))
        input.release()
        assertEquals(listOf(listOf(0, 1, 0), listOf(1, 1, 1), listOf(2, 1, 1)), events.takeLast(3))
    }

    @Test
    fun letterboxAndZoomUseTheVisibleTipAsTheClickTarget() {
        val phone = IntSize(800, 360)
        val fit = MousePadGeometry(Rect(80f, 0f, 720f, 360f), phone, 120f)
        val tip = fit.place(.25f, .4f)
        assertEquals(240, tip.tip.x)
        assertEquals(144, tip.tip.y)
        assertEquals(Offset(.25f, .4f), tip.normalized)
        assertEquals(Offset.Zero, tip.edgePan)
        val zoom = MousePadGeometry(Rect(-200f, -100f, 1000f, 500f), phone, 120f)
        val p = zoom.place(.5f, .5f)
        assertEquals(.5f, p.normalized.x, .0001f)
        assertEquals(280f / 600f, p.normalized.y, .0001f)
    }

    @Test
    fun allCornersKeepMouseButtonsInsideAndTipOverTarget() {
        val video = Rect(0f, 0f, 800f, 360f)
        val geometry = MousePadGeometry(video, IntSize(800, 360), 120f)
        for (x in listOf(0f, .5f, 1f)) for (y in listOf(0f, .5f, 1f)) {
            val p = geometry.place(x, y)
            assertEquals(Offset(x, y), p.normalized)
            assertEquals(x * 800f + p.edgePan.x, p.tip.x.toFloat(), .51f)
            assertEquals(y * 360f + p.edgePan.y, p.tip.y.toFloat(), .51f)
            assertTrue(p.tip.x + geometry.gap.x + 159 <= 801)
            assertTrue(p.tip.y + geometry.gap.y + 132 <= 360)
        }
    }

    @Test
    fun wheelGestureKeepsItsOriginalAnchorAndSendsOneEndPhase() {
        input.wheel(35f)
        input.aim(Offset(.1f, .2f))
        input.wheel(-12f)
        input.finishScroll()
        input.finishScroll()
        assertEquals(listOf(35f to 1, -12f to 2, 0f to 4), wheel)
        assertEquals(listOf(center, center, center), anchors)
    }

    @Test
    fun repeatedClicksProduceDoubleClicksAndRightClicks() {
        var now = 1_000L
        val local = MousePadInput(center, {}, { _, type, button, count -> events.add(listOf(type, button, count)) },
        { _, _, _, _, _ -> })
        local.click(0, now)
        now += 120
        local.click(0, now)
        assertEquals(listOf(listOf(1, 0, 1), listOf(2, 0, 1),
            listOf(1, 0, 2), listOf(2, 0, 2)), events.filter { it.first() != 0 })
        local.click(1, now + 1)
        assertEquals(listOf(listOf(0, 1, 0), listOf(1, 1, 1), listOf(2, 1, 1)), events.takeLast(3))
        assertEquals(listOf(2, 0, 1), events[2])
        assertEquals(listOf(2, 0, 2), events[5])
    }

    @Test
    fun secondPressDragAndReleaseKeepTheDoubleClickCount() {
        val local = MousePadInput(center, {}, { _, type, button, count -> events.add(listOf(type, button, count)) },
            { _, _, _, _, _ -> })
        assertTrue(local.press(0, 1_000L))
        local.release(1_020L)
        assertTrue(local.press(0, 1_120L))
        local.aim(Offset(.6f, .5f))
        local.release(1_180L)
        assertEquals(listOf(
            listOf(1, 0, 1), listOf(2, 0, 1),
            listOf(1, 0, 2), listOf(3, 0, 2), listOf(2, 0, 2)
        ), events.filter { it.first() != 0 })

        events.clear()
        assertTrue(local.press(1, 1_200L))
        local.aim(Offset(.7f, .5f))
        local.release(1_220L)
        assertEquals(listOf(listOf(1, 1, 1), listOf(3, 1, 1), listOf(2, 1, 1)),
            events.filter { it.first() != 0 })
    }

    @Test
    fun aSlowSecondPressIsANewSingleClick() {
        assertTrue(input.press(0, 1_000L))
        input.release(1_020L)
        assertTrue(input.press(0, 1_600L))
        input.release(1_620L)
        assertEquals(listOf(1, 1, 1, 1), events.filter { it.first() == 1 || it.first() == 2 }
            .map { it.last() })
    }

    @Test
    fun bothButtonsAndWheelUseTheSamePinnedTipAfterMoving() {
        val hits = mutableListOf<Offset>()
        val local = MousePadInput(center, {}, { at, _, _, _ -> hits.add(at) },
            { at, _, _, _, _ -> hits.add(at) })
        val first = Offset(.2f, .3f)
        val end = Offset(.7f, .8f)
        local.aim(first)
        local.click(0)
        local.press(1)
        local.aim(end)
        local.release()
        local.wheel(12f)
        local.finishScroll()
        local.click(0)
        assertEquals(List(6) { first } + List(7) { end }, hits)
    }

    @Test
    fun dragAndMovingBetweenClicksDoNotCountAsDoubleClick() {
        input.press(0, 100L)
        input.aim(Offset(.1f, .2f))
        input.release(120L)
        input.click(0, 140L)
        input.aim(center)
        input.click(0, 160L)
        assertTrue(events.filter { it.first() == 1 }.all { it.last() == 1 })
    }
}
