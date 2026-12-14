package ren.onekb.openuu

import androidx.compose.ui.geometry.Offset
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
        input.move(Offset(20f, -10f), IntSize(200, 100))
        input.release()
        input.release()
        assertEquals(listOf(listOf(0, 0, 0), listOf(1, 0, 1), listOf(3, 0, 1), listOf(2, 0, 1)), events)
        assertEquals(.635f, positions.single().x, .0001f)
        assertEquals(.365f, positions.single().y, .0001f)
        assertTrue(input.press(1))
        input.release()
        assertEquals(listOf(listOf(0, 1, 0), listOf(1, 1, 1), listOf(2, 1, 1)), events.takeLast(3))
    }

    @Test
    fun relativeMotionAccumulatesThenFollowsExternalCursorUpdates() {
        input.move(Offset(2f, 0f), IntSize.Zero)
        assertTrue(events.isEmpty())
        repeat(2) {
            input.move(Offset(10f, 0f), IntSize(100, 100))
            input.sync(center)
        }
        assertEquals(.77f, positions.last().x, .0001f)
        input.sync(Offset(.3f, .7f))
        input.move(Offset(0f, 10f), IntSize(100, 100))
        assertEquals(.3f, positions.last().x, .0001f)
        assertEquals(.835f, positions.last().y, .0001f)
        input.move(Offset(500f, -500f), IntSize(100, 100))
        assertEquals(Offset(1f, 0f), positions.last())
        assertTrue(events.all { it == listOf(0, 0, 0) })
    }

    @Test
    fun wheelGestureKeepsItsOriginalAnchorAndSendsOneEndPhase() {
        input.wheel(35f)
        input.sync(Offset(.1f, .2f))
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
        local.move(Offset(10f, 0f), IntSize(100, 100))
        local.release(1_180L)
        assertEquals(listOf(
            listOf(1, 0, 1), listOf(2, 0, 1),
            listOf(1, 0, 2), listOf(3, 0, 2), listOf(2, 0, 2)
        ), events.filter { it.first() != 0 })

        events.clear()
        assertTrue(local.press(1, 1_200L))
        local.move(Offset(10f, 0f), IntSize(100, 100))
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
    fun delayedRecompositionCannotUndoTrackpadMotion() {
        input.move(Offset(10f, 0f), IntSize(100, 100))
        input.sync(center)
        input.move(Offset(10f, 0f), IntSize(100, 100))
        assertEquals(.77f, positions.last().x, .0001f)
        input.sync(Offset(.77f, .5f))
        input.move(Offset(10f, 0f), IntSize(100, 100))
        assertEquals(.905f, positions.last().x, .0001f)
    }
}
