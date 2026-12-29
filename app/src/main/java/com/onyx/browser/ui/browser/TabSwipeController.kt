package com.onyx.browser.ui.browser

import android.graphics.Rect
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import com.onyx.browser.data.model.TabItem
import kotlin.math.abs

/**
 * Swipe sideways on the address bar to move to the next / previous tab, like Brave: the bar follows the finger, slides out when the
 * swipe is long or fast enough, the new tab's bar slides in from the other side and the page behind it eases in the same direction.
 * A short or slow swipe springs back. At the first / last tab the bar resists and springs back.
 *
 * The activity feeds every touch to [onTouch] before the views see it; the controller only takes a gesture over once it is clearly
 * horizontal and started on the bar, so taps, long-presses and text selection in the address field keep working.
 */
class TabSwipeController(
    private val bar: View,
    private val content: () -> View?,
    private val tabs: () -> List<TabItem>,
    private val activeTabId: () -> String?,
    private val select: (TabItem) -> Unit,
    private val blocked: () -> Boolean
) {
    enum class Result { IGNORED, STARTED, CONSUMED }

    private val slop = ViewConfiguration.get(bar.context).scaledTouchSlop
    private val minFling = 700f * bar.resources.displayMetrics.density
    private var tracking = false
    private var dragging = false
    private var animating = false
    private var downX = 0f
    private var downY = 0f
    private var velocity: VelocityTracker? = null

    private fun neighbour(direction: Int): TabItem? {
        val list = tabs()
        val i = list.indexOfFirst { it.id == activeTabId() }
        return if (i < 0) null else list.getOrNull(i + direction)
    }

    private fun onBar(ev: MotionEvent): Boolean {
        if (bar.visibility != View.VISIBLE || bar.width == 0) return false
        val r = Rect(); val loc = IntArray(2)
        bar.getLocationOnScreen(loc)
        r.set(loc[0], loc[1], loc[0] + bar.width, loc[1] + bar.height)
        return r.contains(ev.rawX.toInt(), ev.rawY.toInt())
    }

    private fun finish() {
        tracking = false; dragging = false
        velocity?.recycle(); velocity = null
    }

    fun onTouch(ev: MotionEvent): Result {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                finish()
                if (animating || blocked() || tabs().size < 2 || !onBar(ev)) return Result.IGNORED
                tracking = true; downX = ev.rawX; downY = ev.rawY
                velocity = VelocityTracker.obtain().also { it.addMovement(ev) }
                return Result.IGNORED
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (dragging) { springBack(); finish(); return Result.CONSUMED }
                finish(); return Result.IGNORED
            }
            MotionEvent.ACTION_MOVE -> {
                if (!tracking) return Result.IGNORED
                velocity?.addMovement(ev)
                val dx = ev.rawX - downX; val dy = ev.rawY - downY
                if (!dragging) {
                    if (abs(dy) > slop && abs(dy) > abs(dx)) { finish(); return Result.IGNORED }   // a vertical gesture is not ours
                    if (abs(dx) < slop || abs(dx) < abs(dy) * 1.5f) return Result.IGNORED
                    dragging = true
                    drag(dx)
                    return Result.STARTED
                }
                drag(dx)
                return Result.CONSUMED
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!dragging) { finish(); return Result.IGNORED }
                velocity?.addMovement(ev)
                velocity?.computeCurrentVelocity(1000)
                val vx = velocity?.xVelocity ?: 0f
                val dx = ev.rawX - downX
                val cancelled = ev.actionMasked == MotionEvent.ACTION_CANCEL
                finish()
                val direction = if (dx < 0) 1 else -1            // swipe left = the next tab
                val far = abs(dx) > bar.width * 0.3f
                val fast = abs(vx) > minFling && (vx < 0) == (dx < 0)
                val target = if (!cancelled && (far || fast)) neighbour(direction) else null
                if (target != null) switchTo(target, direction) else springBack()
                return Result.CONSUMED
            }
        }
        return Result.IGNORED
    }

    private fun drag(dx: Float) {
        val direction = if (dx < 0) 1 else -1
        val shown = if (neighbour(direction) == null) dx * 0.25f else dx   // no tab on that side: the bar resists
        bar.translationX = shown
        bar.alpha = 1f - (abs(shown) / bar.width).coerceAtMost(1f) * 0.5f
    }

    private fun springBack() {
        animating = true
        bar.animate().translationX(0f).alpha(1f).setDuration(180).setInterpolator(DecelerateInterpolator())
            .withEndAction { animating = false }.start()
    }

    private fun switchTo(target: TabItem, direction: Int) {
        animating = true
        val w = bar.width.toFloat()
        val out = -direction * w
        bar.animate().translationX(out).alpha(0f).setDuration(120).withEndAction {
            select(target)
            // the new tab's bar comes in from the side the swipe was heading to; the page behind it eases in the same way
            bar.translationX = -out; bar.alpha = 0f
            // the page (or the home page) of the tab that is now showing: read after the switch, it can be either
            val page = content()
            page?.let { it.translationX = -out * 0.25f; it.alpha = 0.6f }
            bar.animate().translationX(0f).alpha(1f).setDuration(200).setInterpolator(DecelerateInterpolator())
                .withEndAction { animating = false }.start()
            page?.animate()?.translationX(0f)?.alpha(1f)?.setDuration(200)?.setInterpolator(DecelerateInterpolator())?.start()
        }.start()
    }
}
