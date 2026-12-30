/*
 * SPDX-FileCopyrightText: 2026 AlphaDroid
 * SPDX-License-Identifier: Apache-2.0
 */

package com.libremobileos.freeform.server.ui

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/*
 * How a freeform window looks and moves, without any Android types so the host tests can check
 * it. Lengths are px, times ms unless named otherwise; `d` is the density.
 */

/** Where a window is on screen. */
data class CardRect(val left: Float, val top: Float, val width: Float, val height: Float) {
    val right get() = left + width
    val bottom get() = top + height
    val centerX get() = left + width / 2f
}

private const val OPEN_WIDTH = 0.72f
private const val OPEN_HEIGHT = 0.50f
private const val OPEN_TOP = 0.114f
private const val LANDSCAPE_HEIGHT = 0.76f

/** Nearest a window at rest comes to the sides, the top and the bottom of the screen, dp. */
private const val SIDE_MARGIN = 8f
private const val TOP_MARGIN = 46f
private const val BOTTOM_MARGIN = 14f

/** What is typed has to stay readable. */
private const val SMALLEST_FOR_KEYBOARD = 0.7f

private const val MIN_WIDTH = 0.52f
private const val MAX_WIDTH = 0.905f

private const val MINI_SIDE = 198f
private const val MINI_MARGIN = 14f
private const val MINI_TOP = 58f

const val WINDOW_CORNER = 26f
const val MINI_CORNER = 20f
/** Corner of a window about to become the pill, as the island rounds it. */
private const val LANDING_CORNER = 36f

/** Where a window opens. */
fun openBounds(d: Float, screenWidth: Float, screenHeight: Float): CardRect {
    if (screenWidth <= screenHeight) {
        val width = screenWidth * OPEN_WIDTH
        return CardRect((screenWidth - width) / 2f, screenHeight * OPEN_TOP, width, screenHeight * OPEN_HEIGHT)
    }
    // The shape it has upright, as tall as fits, by the left edge.
    val height = screenHeight * LANDSCAPE_HEIGHT
    val width = height * (screenHeight * OPEN_WIDTH) / (screenWidth * OPEN_HEIGHT)
    return CardRect(MINI_MARGIN * d * 2, (screenHeight - height) / 2f, width, height)
}

/** [rect] moved back on screen, whole. */
fun fit(rect: CardRect, d: Float, screenWidth: Float, screenHeight: Float): CardRect {
    val top = min(TOP_MARGIN * d, max(0f, screenHeight - BOTTOM_MARGIN * d - rect.height))
    return rect.copy(
        left = rect.left.within(SIDE_MARGIN * d, screenWidth - SIDE_MARGIN * d - rect.width),
        top = rect.top.within(top, screenHeight - BOTTOM_MARGIN * d - rect.height),
    )
}

/** [rect] for an app that is [landscape] or not: its sides swapped, as large as fits. */
fun turned(rect: CardRect, landscape: Boolean, d: Float, screenWidth: Float, screenHeight: Float): CardRect {
    if (landscape == rect.width > rect.height) return rect
    val scale = min(
        1f,
        min(
            (screenWidth - 2 * SIDE_MARGIN * d) / rect.height,
            (screenHeight - (TOP_MARGIN + BOTTOM_MARGIN) * d) / rect.width,
        ),
    )
    val width = rect.height * scale
    return fit(
        CardRect(rect.centerX - width / 2f, rect.top, width, rect.width * scale),
        d, screenWidth, screenHeight,
    )
}

/** [rect] moved up from behind a keyboard whose top edge is at [keyboard], smaller if it must. */
fun above(keyboard: Float, rect: CardRect, d: Float): CardRect {
    val lowest = keyboard - SIDE_MARGIN * d
    if (rect.bottom <= lowest) return rect
    val scale = ((lowest - TOP_MARGIN * d) / rect.height).within(SMALLEST_FOR_KEYBOARD, 1f)
    val width = rect.width * scale
    val height = rect.height * scale
    return CardRect(rect.centerX - width / 2f, max(TOP_MARGIN * d, lowest - height), width, height)
}

/** The mini form of [window], in the top [right] or left corner. */
fun miniBounds(d: Float, screenWidth: Float, screenHeight: Float, window: CardRect, right: Boolean): CardRect {
    val scale = min(MINI_SIDE * d, screenHeight * 0.4f) / max(window.width, window.height)
    val width = window.width * scale
    val left = if (right) screenWidth - MINI_MARGIN * d - width else MINI_MARGIN * d
    return CardRect(left, MINI_TOP * d, width, window.height * scale)
}

private fun Float.within(low: Float, high: Float) = max(low, min(this, high))

/** A damped spring. */
class CardSpring(var value: Float) {
    var target = value
        private set
    var velocity = 0f
        private set
    private var stiffness = 300f
    private var damping = 1f

    val atRest get() = value == target && velocity == 0f

    fun aim(to: Float, stiffness: Float, damping: Float) {
        target = to
        this.stiffness = stiffness
        this.damping = damping
    }

    fun snap(to: Float) {
        value = to
        target = to
        velocity = 0f
    }

    /** [rest] is the distance that no longer shows. */
    fun step(seconds: Float, rest: Float = 0.3f) {
        if (atRest) return
        val steps = max(1, ceil(seconds / MAX_STEP).toInt())
        val h = seconds / steps
        repeat(steps) {
            velocity += (stiffness * (target - value) - 2f * damping * sqrt(stiffness) * velocity) * h
            value += velocity * h
        }
        if (abs(target - value) < rest && abs(velocity) < rest * 20f) snap(target)
    }

    private companion object {
        const val MAX_STEP = 0.004f
    }
}

/** What a finger is on. */
enum class Handle { NONE, CONTENT, DOTS, LINE, RESIZE_LEFT, RESIZE_RIGHT, MINI }

/** What letting go of it asks for. */
enum class CardAction { NONE, MENU, MAXIMIZE, CLOSE }

/** What the island needs to draw the pill along a landing window's path. */
data class CardLanding(
    val from: CardRect,
    val velocityX: Float,
    val velocityY: Float,
    val stiffnessX: Float = 160f,
    val stiffnessY: Float = 120f,
    val stiffnessSize: Float = 190f,
)

/**
 * One window: a card that follows the finger by its handles and springs between its forms. The
 * owner calls [step] every frame while it answers true, and draws [rect], [corner], [alpha],
 * [chrome], [shade] and [cornerHint].
 */
class CardModel(
    private val d: Float,
    private var screenWidth: Float,
    private var screenHeight: Float,
    /** Where the window is, or comes back to from its mini form. */
    window: CardRect,
    private val screenCorner: Float = 0f,
) {
    private enum class State { HIDDEN, WINDOW, MINI, FULL, FADING, LANDING }

    var window = window
        private set

    private var state = State.HIDDEN
    private var onRight = true

    private val x = CardSpring(window.left)
    private val y = CardSpring(window.top)
    private val w = CardSpring(window.width)
    private val h = CardSpring(window.height)
    private val r = CardSpring(WINDOW_CORNER * d)
    private val fade = CardSpring(0f)
    private val controls = CardSpring(0f)
    private val hint = CardSpring(0f)
    private val rects = listOf(x, y, w, h, r)
    private val alphas = listOf(fade, controls, hint)

    private var keyboard: Float? = null
    private var landing: CardLanding? = null
    private var dock = CardRect(0f, 0f, 0f, 0f)
    private var landingSeconds = 0f

    val isMini get() = state == State.MINI
    /** Where it stays once it stops moving; null when it is not there to stay. */
    val restingRect
        get() = if (!hidden && (state == State.WINDOW || state == State.MINI)) target() else null

    /** Out of sight for now, where it is. */
    var hidden = false
        set(value) {
            field = value
            if (state == State.WINDOW || state == State.MINI) fade.aim(if (value) 0f else 1f, 500f, 1f)
        }

    val rect: CardRect
        get() {
            val from = landing?.from ?: return CardRect(x.value, y.value, max(1f, w.value), max(1f, h.value))
            val progress = landingProgress()
            val width = from.width + (dock.width - from.width) * progress
            val height = from.height + (dock.height - from.height) * progress
            val centerX = settle(from.centerX, dock.centerX, landing!!.velocityX, landing!!.stiffnessX)
            val top = settle(from.top, dock.top, landing!!.velocityY, landing!!.stiffnessY)
            return CardRect(centerX - width / 2f, max(0f, top), width, height)
        }

    val corner: Float
        get() {
            val now = rect
            val wanted = if (landing == null) r.value
                else r.value + (LANDING_CORNER * d - r.value) * landingProgress()
            return min(max(0f, wanted), min(now.width, now.height) / 2f)
        }

    /** On its way to fill the screen, where the app itself already is. */
    private var isFilling = false

    /** Fading over the app itself: without the black behind it, which would darken both. */
    val isBare get() = isFilling && state == State.FADING

    /** The scale of an app that draws at [width] by [height], from the middle of the top edge. */
    fun appScale(width: Float, height: Float): Float {
        val now = rect
        // Over the app itself it has to end up as large as that.
        return if (isFilling) now.width / width else max(now.width / width, now.height / height)
    }

    /** The whole window's opacity. */
    val alpha: Float
        get() = if (landing != null) 1f - ramp(landingProgress(), 0.70f, 0.90f) else fade.value.unit()

    /** The dots', the line's and the corner arcs' opacity. */
    val chrome get() = controls.value.unit()

    /** How far the content has turned black on its way into the island. */
    val shade get() = if (landing != null) ramp(landingProgress(), 0.20f, 0.60f) else 0f

    /** How clearly the corner a mini window would go to is shown. */
    val cornerHint get() = hint.value.unit()
    val cornerBounds get() = miniBounds(d, screenWidth, screenHeight, window, onRight)

    /** Appears where it is, at once: whoever opened it covers it until then. */
    fun show() {
        state = State.WINDOW
        rest()
        fade.snap(1f)
        controls.aim(1f, 120f, 1f)
    }

    /** Appears in the corner, at once, as the mini window an app has been pulled into. */
    fun showMini() {
        state = State.MINI
        rest()
        hold(cornerBounds)
        r.snap(MINI_CORNER * d)
        fade.snap(1f)
        controls.snap(0f)
    }

    /** Appears by itself, growing a little. */
    fun popIn() {
        show()
        val scale = 0.86f
        x.value = window.left + window.width * (1 - scale) / 2f
        y.value = window.top + window.height * (1 - scale) / 2f
        w.value = window.width * scale
        h.value = window.height * scale
        fade.value = 0f
        fade.aim(1f, 500f, 1f)
    }

    /** Puts the open window at its place, e.g. after its app has turned. */
    fun setWindow(bounds: CardRect) {
        window = bounds
        rest()
    }

    /** The top edge of the keyboard the app in the window is typed into with, or null. */
    fun setKeyboard(top: Float?) {
        if (keyboard == top) return
        keyboard = top
        if (state == State.WINDOW && held == Handle.NONE) rest()
    }

    fun toggleMini() {
        if (state != State.WINDOW && state != State.MINI) return
        state = if (state == State.MINI) State.WINDOW else State.MINI
        rest()
    }

    /** Going full screen came to nothing. */
    fun backToWindow() {
        if (state != State.FULL) return
        state = State.WINDOW
        isFilling = false
        rest()
    }

    /** Fills the screen; the owner then hands the app over to it. */
    fun maximize() {
        state = State.FULL
        isFilling = true
        rest()
    }

    /** Fades away where it is. */
    fun fadeOut() {
        if (state == State.LANDING) return
        fade.aim(0f, 900f, 1f)
        controls.aim(0f, 900f, 1f)
        val wasFull = state == State.FULL
        state = State.FADING
        // Its app is right behind it, at that very place.
        if (wasFull) return
        val now = rect
        val scale = 0.88f
        aim(CardRect(now.left + now.width * (1 - scale) / 2f, now.top + now.height * (1 - scale) / 2f,
            now.width * scale, now.height * scale), r.value, 420f, 1f)
    }

    /** Shrinks into the island's pill, [pill], going on at the speed the finger gave it. */
    fun land(pill: CardRect): CardLanding {
        val from = rect
        val vx = launchVelocity(x.velocity + w.velocity / 2f, from.centerX - pill.centerX, 160f)
        val vy = launchVelocity(y.velocity, from.top - pill.top, 120f)
        state = State.LANDING
        dock = pill
        landingSeconds = 0f
        controls.aim(0f, 900f, 1f)
        return CardLanding(from, vx, vy).also { landing = it }
    }

    fun onScreenChanged(width: Float, height: Float) {
        if (width == screenWidth && height == screenHeight) return
        val landscapeApp = window.width > window.height
        screenWidth = width
        screenHeight = height
        window = turned(openBounds(d, width, height), landscapeApp, d, width, height)
        if (state == State.WINDOW || state == State.MINI) rest()
    }

    /** Moves everything on by a frame, and tells whether another one is needed. */
    fun step(seconds: Float): Boolean {
        landingSeconds += seconds
        rects.forEach { it.step(seconds) }
        alphas.forEach { it.step(seconds, 0.004f) }
        if (landing != null) return landingProgress() < LANDED
        if (state == State.FADING && fade.value <= 0.01f) {
            fade.snap(0f)
            return false
        }
        return rects.any { !it.atRest } || alphas.any { !it.atRest }
    }

    // ---- The finger ----

    private var held = Handle.NONE
    private var start = CardRect(0f, 0f, 0f, 0f)
    private var downX = 0f
    private var downY = 0f
    private var lastY = 0f
    private var lastTime = 0L
    private var speedY = 0f
    private var isMoved = false
    /** Whether a finger is moving it. */
    val isHeld get() = held != Handle.NONE && isMoved
    private var toCorner = false

    fun handleAt(px: Float, py: Float): Handle {
        val c = rect
        val inside = px in c.left..c.right && py in c.top..c.bottom
        if (state == State.MINI) return if (inside) Handle.MINI else Handle.NONE
        if (state != State.WINDOW) return Handle.NONE
        val reach = CORNER_REACH * d
        if (abs(py - c.bottom) <= reach) {
            if (abs(px - c.left) <= reach) return Handle.RESIZE_LEFT
            if (abs(px - c.right) <= reach) return Handle.RESIZE_RIGHT
        }
        val aside = abs(px - c.centerX)
        if (aside <= LINE_HALF_WIDTH * d && py in c.bottom - LINE_INSIDE * d..c.bottom + LINE_OUTSIDE * d) {
            return Handle.LINE
        }
        if (aside <= DOTS_HALF_WIDTH * d && py in c.top - 4 * d..c.top + DOTS_INSIDE * d) return Handle.DOTS
        return if (inside) Handle.CONTENT else Handle.NONE
    }

    /** Whether the finger is on one of the window's own handles rather than the app. */
    fun down(px: Float, py: Float, time: Long): Handle {
        val handle = handleAt(px, py)
        // A touch in the app is the app's: it says nothing here when it ends.
        held = if (handle == Handle.CONTENT) Handle.NONE else handle
        start = rect
        downX = px
        downY = py
        lastY = py
        lastTime = time
        speedY = 0f
        isMoved = false
        toCorner = false
        return handle
    }

    fun move(px: Float, py: Float, time: Long) {
        if (time > lastTime) {
            speedY = 0.6f * speedY + 0.4f * (py - lastY) * 1000f / (time - lastTime)
            lastTime = time
            lastY = py
        }
        val dx = px - downX
        val dy = py - downY
        if (!isMoved && hypot(dx, dy) < SLOP * d) return
        if (!isMoved) {
            isMoved = true
            if (held == Handle.RESIZE_LEFT || held == Handle.RESIZE_RIGHT) {
                // From here on, not with a jump over the way it took to get moving.
                downX = px
                downY = py
                return
            }
        }
        when (held) {
            Handle.DOTS -> {
                follow(start.copy(left = start.left + dx, top = max(8 * d, start.top + dy)))
                toCorner = start.top + dy < CORNER_TOP * d && (px > screenWidth * 0.72f || px < screenWidth * 0.28f)
                if (toCorner) onRight = px > screenWidth / 2f
                hint.aim(if (toCorner) 1f else 0f, 300f, 1f)
            }
            Handle.MINI -> follow(start.copy(left = start.left + dx, top = max(6 * d, start.top + dy)))
            Handle.RESIZE_LEFT, Handle.RESIZE_RIGHT -> {
                val isRight = held == Handle.RESIZE_RIGHT
                val shape = start.height / start.width
                val short = min(screenWidth, screenHeight)
                val limit = min(screenWidth - 2 * SIDE_MARGIN * d,
                    (screenHeight - (TOP_MARGIN + BOTTOM_MARGIN) * d) / shape)
                val largest = min(limit, max(start.width, short * MAX_WIDTH))
                val smallest = min(largest, short * MIN_WIDTH * if (shape < 1f) 1.2f else 1f)
                // The point of the corner's own path that is nearest to the finger.
                val width = (start.width + ((if (isRight) dx else -dx) + dy * shape) / (1f + shape * shape))
                    .within(smallest, largest)
                hold(CardRect(if (isRight) start.left else start.right - width, start.top, width, width * shape))
            }
            Handle.LINE -> {
                val up = min(0f, dy)
                val down = max(0f, dy)
                val scale = max(0.5f, 1f + up / (900f * d))
                val width = start.width * scale + min(60f * d, down * 0.5f)
                val wider = start.copy(
                    left = start.left + (start.width - width) / 2f,
                    top = max(0f, start.top + up * 0.55f),
                    width = min(width, screenWidth),
                    height = start.height * scale + down,
                )
                follow(if (down > 0f) wider.copy(left = wider.left.within(0f, screenWidth - wider.width)) else wider)
            }
            else -> {}
        }
    }

    fun up(time: Long): CardAction {
        val handle = held
        held = Handle.NONE
        hint.aim(0f, 300f, 1f)
        if (time - lastTime > 80) speedY = 0f
        if (!isMoved) {
            if (handle == Handle.MINI) toggleMini()
            return if (handle == Handle.DOTS) CardAction.MENU else CardAction.NONE
        }
        val dy = lastY - downY
        when (handle) {
            Handle.DOTS -> if (toCorner) toggleMini() else settleAt(target())
            Handle.RESIZE_LEFT, Handle.RESIZE_RIGHT -> settleAt(target())
            Handle.MINI -> {
                onRight = target().centerX > screenWidth / 2f
                rest()
            }
            Handle.LINE -> when {
                dy < -CLOSE_DISTANCE * d || speedY < -CLOSE_SPEED * d -> return CardAction.CLOSE
                dy > FULL_DISTANCE * d || speedY > FULL_SPEED * d -> {
                    maximize()
                    return CardAction.MAXIMIZE
                }
                else -> rest()
            }
            else -> {}
        }
        return CardAction.NONE
    }

    /** The system took the finger away: back to where it was. */
    fun cancel() {
        held = Handle.NONE
        hint.aim(0f, 300f, 1f)
        if (state == State.WINDOW || state == State.MINI) rest()
    }

    private fun target() = CardRect(x.target, y.target, w.target, h.target)

    private fun settleAt(bounds: CardRect) {
        window = fit(bounds, d, screenWidth, screenHeight)
        rest()
    }

    /** Right there, for the finger to feel the edge it holds. */
    private fun hold(at: CardRect) {
        x.snap(at.left)
        y.snap(at.top)
        w.snap(at.width)
        h.snap(at.height)
    }

    private fun follow(to: CardRect) = aim(to, r.value, 1600f, 1f)

    private fun rest() {
        when (state) {
            State.WINDOW -> {
                aim(keyboard?.let { above(it, window, d) } ?: window, WINDOW_CORNER * d, 240f, 0.8f)
                controls.aim(1f, 120f, 1f)
            }
            State.MINI -> {
                aim(cornerBounds, MINI_CORNER * d, 260f, 0.8f)
                controls.aim(0f, 900f, 1f)
            }
            State.FULL -> {
                aim(CardRect(0f, 0f, screenWidth, screenHeight), screenCorner, 260f, 1f)
                controls.aim(0f, 600f, 1f)
            }
            else -> {}
        }
    }

    private fun aim(to: CardRect, corner: Float, stiffness: Float, damping: Float) {
        x.aim(to.left, stiffness, damping)
        y.aim(to.top, stiffness, damping)
        w.aim(to.width, stiffness, damping)
        h.aim(to.height, stiffness, damping)
        r.aim(corner, stiffness, 1f)
    }

    // ---- Landing in the island: the same functions of time the island draws its pill by ----

    private fun settle(from: Float, to: Float, velocity: Float, stiffness: Float): Float {
        val omega = sqrt(stiffness)
        val away = from - to
        return to + (away + (velocity + omega * away) * landingSeconds) * exp(-omega * landingSeconds)
    }

    private fun landingProgress() = settle(0f, 1f, 0f, landing?.stiffnessSize ?: 1f)

    /** The finger's speed, but never so much that the window would shoot past the pill. */
    private fun launchVelocity(velocity: Float, away: Float, stiffness: Float): Float {
        val most = 0.9f * sqrt(stiffness) * abs(away)
        return if (velocity * away > 0f) 0f else velocity.within(-most, most)
    }

    private fun ramp(value: Float, from: Float, to: Float) = ((value - from) / (to - from)).unit()

    private fun Float.unit() = within(0f, 1f)

    companion object {
        private const val SLOP = 6f
        const val CORNER_REACH = 24f
        const val LINE_HALF_WIDTH = 70f
        private const val LINE_INSIDE = 18f
        const val LINE_OUTSIDE = 16f
        private const val DOTS_HALF_WIDTH = 56f
        private const val DOTS_INSIDE = 24f
        private const val CORNER_TOP = 74f
        private const val CLOSE_DISTANCE = 46f
        private const val CLOSE_SPEED = 500f
        private const val FULL_DISTANCE = 64f
        private const val FULL_SPEED = 600f
        /** Size progress of a landing window that has faded out for good. */
        private const val LANDED = 0.92f
    }
}
