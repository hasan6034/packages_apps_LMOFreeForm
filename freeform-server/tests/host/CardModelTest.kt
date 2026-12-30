/*
 * SPDX-FileCopyrightText: 2026 AlphaDroid
 * SPDX-License-Identifier: Apache-2.0
 */

import com.libremobileos.freeform.server.ui.*
import kotlin.math.abs
import kotlin.math.roundToInt

private const val D = 3.5f
private const val W = 1440f
private const val H = 3200f
private var failed = 0

private fun check(name: String, ok: Boolean, detail: Any? = null) {
    if (ok) return
    failed++
    println("FAIL $name ${detail ?: ""}")
}

private fun near(a: Float, b: Float, by: Float = 2f) = abs(a - b) <= by

/** A window at rest where it opens, and a finger that moves in 60 Hz steps. */
private class Rig(var m: CardModel = CardModel(D, W, H, openBounds(D, W, H))) {
    var now = 1000L

    init {
        m.show()
        run(1.5f)
    }

    fun run(seconds: Float) = repeat((seconds * 60).roundToInt()) { m.step(1 / 60f) }

    fun drag(x: Float, y: Float, toX: Float, toY: Float, seconds: Float = 0.4f, settle: Float = 1.5f): CardAction {
        m.down(x * D, y * D, now)
        val n = (seconds * 60).roundToInt()
        for (i in 1..n) {
            now += 16
            m.move((x + (toX - x) * i / n) * D, (y + (toY - y) * i / n) * D, now)
            m.step(1 / 60f)
        }
        return m.up(now).also { run(settle) }
    }

    fun tap(x: Float, y: Float): CardAction {
        m.down(x * D, y * D, now)
        now += 40
        return m.up(now).also { run(1.5f) }
    }

    val r get() = m.rect
    val cx get() = r.centerX / D
    val top get() = r.top / D
    val bottom get() = r.bottom / D
    val left get() = r.left / D
    val right get() = r.right / D
}

private fun geometry() {
    val open = openBounds(D, W, H)
    check("opens 72% wide, half as tall as the screen",
        near(open.width, W * .72f) && near(open.height, H * .5f), open)
    check("opens centred", near(open.centerX, W / 2))
    check("opens below the status bar", near(open.top, H * .114f), open.top)

    val side = openBounds(D, H, W)
    check("landscape: fits the screen", side.top >= 0 && side.bottom <= W && side.left >= 0, side)

    val wide = turned(open, landscape = true, D, W, H)
    check("a landscape app gets a wide window that fits", wide.width > wide.height && wide.width <= W - 16 * D + 1, wide)
    check("turned and back keeps the shape", near(turned(wide, false, D, W, H).let { it.height / it.width },
        wide.width / wide.height, .01f))
    check("already that way round: unchanged", turned(open, false, D, W, H) == open)

    val mini = miniBounds(D, W, H, open, right = true)
    check("mini keeps the shape", near(mini.width / mini.height, open.width / open.height, .01f))
    check("mini's longer side is 198dp", near(mini.height, 198 * D), mini)
    check("mini sits in the corner", near(mini.right, W - 14 * D) && near(mini.top, 58 * D), mini)
    check("mini on the left", near(miniBounds(D, W, H, open, false).left, 14 * D))
}

private fun springs() {
    val s = CardSpring(0f)
    s.aim(100f, 300f, .82f)
    var peak = 0f
    repeat(120) { s.step(1 / 60f); peak = maxOf(peak, s.value) }
    check("a spring arrives", s.atRest && s.value == 100f, s.value)
    check("a spring barely overshoots", peak in 100f..103f, peak)
    s.aim(0f, 1600f, 1f)
    s.step(.5f)
    check("a long frame does not blow a stiff spring up", s.value in -5f..105f, s.value)
}

private fun handles() {
    val g = Rig()
    fun at(x: Float, y: Float) = g.m.handleAt(x * D, y * D)
    check("middle is the app's", at(g.cx, 300f) == Handle.CONTENT)
    check("dots", at(g.cx, g.top + 12) == Handle.DOTS)
    check("beside the dots is the app's", at(g.left + 30, g.top + 14) == Handle.CONTENT)
    check("line", at(g.cx, g.bottom - 6) == Handle.LINE)
    check("just below the line", at(g.cx, g.bottom + 8) == Handle.LINE)
    check("beside the line is the app's", at(g.cx + 100, g.bottom - 24) == Handle.CONTENT)
    check("left corner", at(g.left - 4, g.bottom + 4) == Handle.RESIZE_LEFT)
    check("right corner", at(g.right + 4, g.bottom + 4) == Handle.RESIZE_RIGHT)
    check("outside is nobody's", at(g.cx, g.bottom + 60) == Handle.NONE)
}

private fun gestures() {
    var g = Rig()
    check("tap on the dots opens the menu", g.tap(g.cx, g.top + 12) == CardAction.MENU)
    val before = g.r
    check("tap in the app changes nothing", g.tap(g.cx, 300f) == CardAction.NONE && g.r == before)

    g.drag(g.cx, g.top + 12, g.cx, 600f)
    check("moved low it stays on screen whole", near(g.bottom, H / D - 14, 1f), g.bottom)
    g.drag(g.cx, g.top + 12, g.cx - 300, 400f)
    check("moved aside it keeps a margin", near(g.left, 8f, 1f), g.left)

    g = Rig()
    val shape = g.r.height / g.r.width
    g.drag(g.right, g.bottom, 900f, 1500f)
    check("largest size", g.r.width / D <= 373 && g.right <= W / D - 7 && g.bottom <= H / D - 13, g.r)
    check("resizing keeps the shape", near(g.r.height / g.r.width, shape, .01f))
    g.drag(g.right, g.bottom, 20f, 200f)
    check("smallest size", near(g.r.width / D, 214f, 1f), g.r.width / D)
    g = Rig()
    val right = g.right
    g.drag(g.left, g.bottom, g.left + 40, g.bottom - 40)
    check("the left corner holds the right side still", near(g.right, right, 1f) && g.r.width < W * .7f, g.r)

    g = Rig()
    val from = g.r
    g.m.down(g.r.right, g.r.bottom, 0L)
    for (i in 1..20) {
        g.m.move(from.right - 10f * i, from.bottom - 10f * i * shape, 16L * i)
        g.m.step(1 / 60f)
        if (i == 2) check("resizing starts without a jump", from.right - g.r.right < 12f, from.right - g.r.right)
    }
    check("the corner stays under the finger", near(g.r.right, from.right - 200, 7 * D) &&
        near(g.r.bottom, from.bottom - 200 * shape, 7 * D * shape), g.r)
    val held = g.r
    g.run(.2f)
    check("and does not trail behind it", near(g.r.right, held.right, 1f), held.right - g.r.right)
    g.m.up(400L)

    g = Rig()
    check("a short pull on the line does nothing",
        g.drag(g.cx, g.bottom - 6, g.cx, g.bottom + 20) == CardAction.NONE && near(g.r.width, W * .72f), g.r)
    check("the line pulled down goes full screen",
        g.drag(g.cx, g.bottom - 6, g.cx, g.bottom + 110) == CardAction.MAXIMIZE)
    check("full screen covers it", near(g.r.width, W) && near(g.r.height, H) && near(g.r.top, 0f), g.r)
    g.m.fadeOut()
    g.run(.1f)
    check("and gives way to its app without moving", near(g.r.width, W) && g.m.alpha < .6f, g.r)
    g = Rig()
    check("the line pushed up closes", g.drag(g.cx, g.bottom - 6, g.cx, g.bottom - 200, settle = 0f) == CardAction.CLOSE)
    g = Rig()
    check("a flick up closes", g.drag(g.cx, g.bottom - 6, g.cx, g.bottom - 44, .05f, 0f) == CardAction.CLOSE)
}

private fun mini() {
    val g = Rig()
    val before = g.r
    g.drag(g.cx, g.top + 12, 370f, 30f)
    check("dropped in the corner it turns mini", g.m.isMini && near(g.r.height, 198 * D, 3f), g.r)
    check("in the right corner", near(g.right, W / D - 14, 1f))
    check("all of a mini window is its handle", g.m.handleAt(g.r.centerX, g.r.top + 300) == Handle.MINI)
    g.drag(g.cx, g.top + 60, 40f, 300f)
    check("moves over to the other side", g.m.isMini && near(g.left, 14f, 1f), g.left)
    g.tap(g.cx, g.top + 60)
    check("a tap brings the window back as it was", !g.m.isMini && near(g.r.width, before.width) && near(g.r.top, before.top), g.r)
}

private fun pulledIn() {
    val m = CardModel(D, W, H, openBounds(D, W, H))
    m.showMini()
    val mini = miniBounds(D, W, H, openBounds(D, W, H), right = true)
    check("an app pulled into the corner is there at once", m.isMini && m.rect == mini, m.rect)
    check("to be seen", m.alpha == 1f && near(m.corner, MINI_CORNER * D, .1f))
    check("without the controls of a window", m.chrome == 0f)
    check("and takes touches there", m.restingRect == mini, m.restingRect)
    m.toggleMini()
    repeat(90) { m.step(1 / 60f) }
    check("a tap makes it a window", !m.isMini && near(m.rect.width, W * .72f), m.rect)
}

private fun landing() {
    val g = Rig()
    val pill = CardRect(560f, 10f, 320f, 126f)
    g.drag(g.cx, g.bottom - 6, g.cx, g.bottom - 160, settle = 0f)
    val from = g.r
    val v = g.m.land(pill)
    check("landing starts where the finger left it", near(v.from.top, from.top) && near(v.from.width, from.width), v)
    g.run(.05f)
    check("no jump at the start", abs(g.r.top - from.top) < 200, g.r.top - from.top)
    var frames = 0
    while (g.m.step(1 / 60f) && frames < 200) frames++
    check("it ends", frames < 90, frames)
    check("in the pill", near(g.r.width, pill.width, 90f) && near(g.r.top, pill.top, 90f), g.r)
    check("and is gone by then", g.m.alpha < .05f, g.m.alpha)

    val f = Rig()
    f.m.fadeOut()
    frames = 0
    while (f.m.step(1 / 60f) && frames < 200) frames++
    check("without an island it fades in place", f.m.alpha == 0f && frames < 30, frames)
    check("taps on a closing window do nothing", f.m.handleAt(f.r.centerX, f.r.top + 300) == Handle.NONE)
}

private fun screen() {
    val g = Rig()
    g.m.onScreenChanged(H, W)
    g.run(1.5f)
    check("turned sideways it is on screen", g.r.left >= 0 && g.r.right <= H && g.r.top >= 0 && g.r.bottom <= W, g.r)
    g.m.onScreenChanged(W, H)
    g.run(1.5f)
    check("and back", near(g.r.width, W * .72f), g.r)
}

private fun fullScreen() {
    val g = Rig()
    val appW = W
    val appH = W * g.r.height / g.r.width
    check("the app fills its window", near(g.m.appScale(appW, appH), g.r.width / W, .01f), g.m.appScale(appW, appH))
    g.m.maximize()
    g.run(1.5f)
    check("full screen the app has its real size", near(g.m.appScale(appW, appH), 1f, .01f), g.m.appScale(appW, appH))
    g.m.fadeOut()
    g.m.step(1 / 60f)
    check("also as it goes", near(g.m.appScale(appW, appH), 1f, .01f))
    val b = Rig()
    b.m.maximize(); b.m.backToWindow(); b.run(1.5f)
    check("back in the window it fills that", near(b.m.appScale(appW, appH), b.r.width / W, .01f), b.m.appScale(appW, appH))
}

private fun keyboard() {
    val top = H * .63f
    val g = Rig()
    val open = g.r
    g.m.setKeyboard(top); g.run(1.5f)
    check("above the keyboard already: stays", near(g.r.top, open.top, 1f) && near(g.r.height, open.height, 1f), g.r)

    g.m.setKeyboard(null); g.run(1f)
    val low = open.copy(top = H * .4f)
    g.m.setWindow(low); g.run(1.5f)
    g.m.setKeyboard(top); g.run(1.5f)
    check("a low window moves above the keyboard", g.r.bottom <= top && g.r.bottom > top - 20 * D, g.r)
    check("without changing its size", near(g.r.height, low.height, 1f), g.r)
    check("its touches go along", g.m.restingRect!!.bottom <= top, g.m.restingRect!!)
    g.m.setKeyboard(null); g.run(1.5f)
    g.m.down(g.r.centerX, g.r.top + g.r.height / 2f, 0L)
    g.m.setKeyboard(top); g.run(1.5f)
    check("also when a touch in the app brought it up", g.r.bottom <= top, g.r)
    g.m.setKeyboard(null); g.run(1.5f)
    check("and back down after it", near(g.r.top, low.top, 1f), g.r)

    val big = CardRect(8 * D, H * .2f, W * .9f, H * .625f)
    g.m.setWindow(big); g.m.setKeyboard(top); g.run(1.5f)
    check("one too tall gets smaller", g.r.bottom <= top && g.r.top >= 45 * D, g.r)
    check("in its shape", near(g.r.height / g.r.width, big.height / big.width, .01f))
    g.m.setKeyboard(null); g.run(1.5f)
    check("until the keyboard is gone", near(g.r.width, big.width, 1f), g.r)

    g.m.toggleMini(); g.run(1.5f)
    val mini = g.r
    g.m.setKeyboard(top); g.run(1.5f)
    check("a mini window stays", near(g.r.top, mini.top, 1f))
}

fun main() {
    pulledIn(); keyboard(); fullScreen(); geometry(); springs(); handles(); gestures(); mini(); landing(); screen()
    if (failed > 0) { println("$failed failed"); kotlin.system.exitProcess(1) }
    println("CardModelTest: all passed")
}
