package ren.onekb.openuu

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.ui.geometry.Rect
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import kotlin.math.roundToInt

private const val MOVE = 0
private const val DOWN = 1
private const val UP = 2
private const val DRAG = 3

/** One instance per target window. A second finger on the lower pad can move a held button. */
internal class MousePadInput(
    initialCursor: Offset,
    private val onCursorMoved: (Offset) -> Unit,
    private val onMouse: (Offset, Int, Int, Int) -> Unit,
    private val onScroll: (Offset, Float, Float, Int, Int) -> Unit
) {
    private var cursor = initialCursor
    private var lastClickPosition = Offset.Unspecified
    private var lastClickTime = 0L
    private var lastClickButton = -1
    private var heldClickCount = 1
    private var dragged = false
    var held by mutableStateOf<Int?>(null)
        private set
    private var scrollAnchor: Offset? = null

    // The visible tip is authoritative. A direct touch elsewhere must not
    // redirect the next virtual click, drag or wheel event.
    fun aim(next: Offset, force: Boolean = false) {
        if (!force && cursor == next) return
        cursor = next
        onCursorMoved(cursor)
        val button = held
        if (button == null) onMouse(cursor, MOVE, 0, 0)
        else {
            dragged = true
            onMouse(cursor, DRAG, button, heldClickCount)
        }
    }

    private fun clickCount(button: Int, now: Long): Int =
        if (button == lastClickButton && cursor == lastClickPosition && now - lastClickTime in 0..420L) 2 else 1
    fun press(button: Int, now: Long = System.currentTimeMillis()): Boolean {
        if (held != null) return false
        held = button
        dragged = false
        heldClickCount = clickCount(button, now)
        onMouse(cursor, MOVE, button, 0)
        onMouse(cursor, DOWN, button, heldClickCount)
        return true
    }

    fun click(button: Int, now: Long = System.currentTimeMillis()): Boolean {
        if (!press(button, now)) return false
        release(now)
        return true
    }

    fun release(now: Long = System.currentTimeMillis()) {
        val button = held ?: return
        held = null
        onMouse(cursor, UP, button, heldClickCount)
        lastClickButton = if (dragged) -1 else button
        lastClickPosition = cursor
        dragged = false
        lastClickTime = now
        heldClickCount = 1
    }

    fun wheel(dy: Float) {
        if (dy == 0f) return
        val phase = if (scrollAnchor == null) 1 else 2
        val anchor = scrollAnchor ?: cursor
        scrollAnchor = anchor
        onScroll(anchor, 0f, dy, phase, 0)
    }

    fun finishScroll() {
        val anchor = scrollAnchor ?: return
        scrollAnchor = null
        onScroll(anchor, 0f, 0f, 4, 0)
    }
}

internal fun mousePadAnchor(fraction: Float, delta: Float, travel: Float): Float =
    if (travel > 0f) (fraction + delta / travel).coerceIn(0f, 1f) else fraction

/** Video bounds include fit, zoom and user pan. Blank bars are never clickable targets. */
internal data class MousePadGeometry(val video: Rect, val viewport: IntSize, val bodyPx: Float) {
    private val left = maxOf(video.left, 0f)
    private val top = maxOf(video.top, 0f)
    val width = (minOf(video.right, viewport.width.toFloat()) - left).coerceAtLeast(1f)
    val height = (minOf(video.bottom, viewport.height.toFloat()) - top).coerceAtLeast(1f)
    val gap = IntOffset((bodyPx * .12f).roundToInt(), (bodyPx * .18f).roundToInt())
    private val maxX = (viewport.width - gap.x - bodyPx * 1.32f).coerceAtLeast(0f)
    private val maxY = (viewport.height - gap.y - bodyPx * 1.1f).coerceAtLeast(0f)

    fun place(x: Float, y: Float): MousePadPlacement {
        val raw = Offset(left + width * x, top + height * y)
        val tip = IntOffset(minOf(raw.x, maxX).roundToInt(), minOf(raw.y, maxY).roundToInt())
        // Slide the video under the tip near the bottom and right edges. Both
        // buttons stay on screen while the tip can reach the final desktop pixel.
        val edge = Offset(minOf(0f, maxX - raw.x), minOf(0f, maxY - raw.y))
        val normalized = Offset(
            ((raw.x - video.left) / video.width.coerceAtLeast(1f)).coerceIn(0f, 1f),
            ((raw.y - video.top) / video.height.coerceAtLeast(1f)).coerceIn(0f, 1f)
        )
        return MousePadPlacement(tip, normalized, edge)
    }

    fun initialAnchor(ball: Offset) = Offset(
        ((minOf(ball.x - bodyPx * .5f - gap.x, maxX - bodyPx * .15f) - left) / width).coerceIn(0f, 1f),
        ((minOf(ball.y - bodyPx * .55f - gap.y, maxY - bodyPx * .15f) - top) / height).coerceIn(0f, 1f)
    )
}

internal data class MousePadPlacement(val tip: IntOffset, val normalized: Offset, val edgePan: Offset)

@Composable
internal fun RemoteMousePad(
    activeWindowId: Int,
    videoBounds: Rect,
    onCursorMoved: (Offset) -> Unit,
    onMouse: (Offset, Int, Int, Int) -> Unit,
    onScroll: (Offset, Float, Float, Int, Int) -> Unit,
    onExpandedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    visible: Boolean = true,
    onEdgePan: (Offset) -> Unit = {}
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var tipX by rememberSaveable { mutableFloatStateOf(.5f) }
    var tipY by rememberSaveable { mutableFloatStateOf(.5f) }
    var anchorX by rememberSaveable { mutableFloatStateOf(1f) }
    var anchorY by rememberSaveable { mutableFloatStateOf(0.53f) }
    val notifyExpanded by rememberUpdatedState(onExpandedChange)
    val updateEdge by rememberUpdatedState(onEdgePan)
    if (!visible || activeWindowId == 0) return
    DisposableEffect(expanded, activeWindowId) {
        notifyExpanded(expanded)
        onDispose {
            if (expanded) {
                notifyExpanded(false)
                updateEdge(Offset.Zero)
            }
        }
    }

    // Only the actual controls have pointer handlers. Empty space passes through to the video.
    BoxWithConstraints(modifier) {
        val density = LocalDensity.current
        val viewport = IntSize(constraints.maxWidth, constraints.maxHeight)
        val inset = minOf(18.dp, maxWidth / 4, maxHeight / 4)
        val body = minOf(120.dp, (maxWidth - inset * 2) / 1.44f, (maxHeight - inset * 2) / 1.28f)
        val geometry = MousePadGeometry(videoBounds, viewport, with(density) { body.toPx() })
        val ball = minOf(48.dp, maxWidth - inset * 2, maxHeight - inset * 2)
        val width = if (expanded) body * 1.32f else ball
        val height = if (expanded) body * 1.1f else ball
        val travelX = with(density) { (maxWidth - width - inset * 2).toPx().coerceAtLeast(0f) }
        val travelY = with(density) { (maxHeight - height - inset * 2).toPx().coerceAtLeast(0f) }
        val shiftBall: (Offset) -> Unit = { delta ->
            anchorX = mousePadAnchor(anchorX, delta.x, travelX)
            anchorY = mousePadAnchor(anchorY, delta.y, travelY)
        }
        val position = Modifier.absoluteOffset {
            IntOffset((inset.toPx() + travelX * anchorX).roundToInt(),
                (inset.toPx() + travelY * anchorY).roundToInt())
        }
        if (!expanded) {
            Box(position.size(ball), contentAlignment = Alignment.Center) {
                Canvas(Modifier.size(ball * 0.78f)) {
                    val d = size.width
                    drawCircle(Color(0xA6000000))
                    drawRoundRect(Color.White, Offset(d * .25f, d * .19f),
                        Size(d * .50f, d * .62f), CornerRadius(d * .21f))
                    drawRoundRect(Color(0xFF55585C), Offset(d * .47f, d * .28f),
                        Size(d * .06f, d * .13f), CornerRadius(d * .03f))
                }
                MouseArea("mouse.expand", Modifier.matchParentSize(), shiftBall, {
                    val base = with(density) { (inset + ball / 2).toPx() }
                    val start = geometry.initialAnchor(Offset(base + travelX * anchorX, base + travelY * anchorY))
                    tipX = start.x
                    tipY = start.y
                    expanded = true
                })
            }
            return@BoxWithConstraints
        }

        key(activeWindowId) {
            // Scope updated callbacks to this window so disposal uses the outgoing target.
            val move by rememberUpdatedState(onCursorMoved)
            val mouse by rememberUpdatedState(onMouse)
            val scroll by rememberUpdatedState(onScroll)
            fun placement() = geometry.place(tipX, tipY)
            val input = remember {
                MousePadInput(placement().normalized, { move(it) }, { n, e, b, c -> mouse(n, e, b, c) },
                    { n, x, y, p, m -> scroll(n, x, y, p, m) })
            }
            LaunchedEffect(geometry) {
                val p = placement()
                updateEdge(p.edgePan)
                input.aim(p.normalized, force = true)
            }
            DisposableEffect(input) {
                onDispose {
                    input.release()
                    input.finishScroll()
                }
            }
            val shift: (Offset) -> Unit = { delta ->
                tipX = mousePadAnchor(tipX, delta.x, geometry.width)
                tipY = mousePadAnchor(tipY, delta.y, geometry.height)
                val p = placement()
                updateEdge(p.edgePan)
                input.aim(p.normalized)
            }
            val moveLabel = tr("mouse.move")
            Box(Modifier.absoluteOffset { placement().tip + geometry.gap }.size(width, height)) {
                val shape = RoundedCornerShape(body * .37f, body * .37f, body * .28f, body * .28f)
                Box(Modifier.size(body, height).clip(shape).background(Color(0xF7DFEBFF))
                    .border(body * .018f, Color(0xFF8B939B), shape)
                    .semantics { contentDescription = moveLabel }) {
                    for (button in 0..1) {
                        val label = if (button == 0) "mouse.left" else "mouse.right"
                        MouseArea(
                            label,
                            Modifier.absoluteOffset(x = body * .5f * button)
                                .size(body * .5f, body * .635f)
                                .background(if (input.held == button) Color(0xFFABCFFB) else Color.Transparent),
                            shift,
                            onStart = { input.press(button) }, onFinish = input::release
                        )
                    }
                    MouseArea("mouse.trackpad", Modifier.absoluteOffset(y = body * .635f)
                        .size(body, body * .465f), shift,
                        onTap = { input.click(0) })
                    MousePanelLines(Modifier.matchParentSize())
                    MouseArea("mouse.wheel", Modifier.absoluteOffset(body * .37f, body * .1f)
                        .size(body * .26f, body * .34f),
                        onDrag = { input.wheel(-it.y / density.density * 2f) },
                        onTap = { upper -> input.wheel(if (upper) 35f else -35f) },
                        onFinish = input::finishScroll)
                    MouseArea("mouse.grip", Modifier.absoluteOffset(body * .37f, body * .505f)
                        .size(body * .26f), shift)
                }
                MousePadCursor(body, geometry.gap)
                Box(Modifier.absoluteOffset(body, 0.dp).size(body * .32f).clip(CircleShape)
                    .clickable { expanded = false }, contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.Close, tr("mouse.collapse"),
                        Modifier.size(body * .24f).background(Color(0x50000000), CircleShape),
                        tint = Color.White)
                }
            }
        }
    }
}

@Composable
private fun MousePadCursor(width: Dp, gap: IntOffset) {
    Canvas(Modifier.absoluteOffset { IntOffset(-gap.x, -gap.y) }.size(width * .28f)) {
        val path = Path().apply {
            moveTo(0f, 0f)
            lineTo(0f, size.height * .9f)
            lineTo(size.width * .27f, size.height * .68f)
            lineTo(size.width * .48f, size.height)
            lineTo(size.width * .64f, size.height * .9f)
            lineTo(size.width * .42f, size.height * .60f)
            lineTo(size.width * .79f, size.height * .56f)
            close()
        }
        drawPath(path, Color.White)
        drawPath(path, Color(0xFF30343A), style = Stroke(size.width * .045f))
    }
}

@Composable
private fun MouseArea(
    labelKey: String,
    modifier: Modifier,
    onDrag: (Offset) -> Unit,
    onTap: ((Boolean) -> Unit)? = null,
    onStart: () -> Boolean = { true },
    onFinish: () -> Unit = {}
) {
    val label = tr(labelKey)
    val start by rememberUpdatedState(onStart)
    val drag by rememberUpdatedState(onDrag)
    val tap by rememberUpdatedState(onTap)
    val finish by rememberUpdatedState(onFinish)
    Box(modifier.clearAndSetSemantics {
        contentDescription = label
        if (onTap != null || labelKey == "mouse.left" || labelKey == "mouse.right") {
            role = Role.Button
            onClick {
                if (tap != null) tap?.invoke(true)
                else if (start()) finish()
                true
            }
        }
    }.pointerInput(labelKey) {
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            if (!start()) return@awaitEachGesture
            var pending = Offset.Zero
            var moving = false
            try {
                while (true) {
                    val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                    if (change.isConsumed) break
                    pending += change.positionChange()
                    change.consume()
                    if (!moving && pending.getDistance() > viewConfiguration.touchSlop) moving = true
                    if (moving && pending != Offset.Zero) {
                        drag(pending)
                        pending = Offset.Zero
                    }
                    if (!change.pressed) {
                        if (!moving) tap?.invoke(down.position.y < size.height * .5f)
                        break
                    }
                }
            } finally {
                finish()
            }
        }
    })
}

@Composable
private fun MousePanelLines(modifier: Modifier) {
    Canvas(modifier) {
        val d = size.width
        val stroke = d * .018f
        val edge = Color(0xFF8B939B)
        val fill = Color(0xFFDFEBFF)
        val lineY = d * .635f
        val cx = d * .5f
        drawLine(edge, Offset(cx, 0f), Offset(cx, lineY), stroke)
        drawLine(edge, Offset(0f, lineY), Offset(d, lineY), stroke)
        fun key(top: Float, h: Float) {
            val origin = Offset(d * .38f, d * top)
            val extent = Size(d * .24f, d * h)
            drawRoundRect(fill, origin, extent, CornerRadius(d * .068f))
            drawRoundRect(edge, origin, extent, CornerRadius(d * .068f), style = Stroke(stroke))
        }
        key(.11f, .31f)
        key(.515f, .24f)
        for (sign in listOf(-1f, 1f)) {
            val y = d * (.265f + sign * .058f)
            val arrow = Path().apply {
                moveTo(cx, y + d * sign * .025f)
                lineTo(cx - d * .033f, y - d * sign * .018f)
                lineTo(cx + d * .033f, y - d * sign * .018f)
                close()
            }
            drawPath(arrow, edge)
            val gripY = lineY + d * sign * .036f
            drawLine(edge, Offset(d * .455f, gripY), Offset(d * .545f, gripY), stroke, StrokeCap.Round)
        }
    }
}
