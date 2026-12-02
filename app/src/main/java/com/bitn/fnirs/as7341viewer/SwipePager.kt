package com.bitn.fnirs.as7341viewer

import android.annotation.SuppressLint
import android.content.Context
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import kotlin.math.abs

/**
 * 좌우 스와이프로 넘기는 탭 페이지 (androidx 없이 FrameLayout 으로 구현).
 * - 가로로 확실히 끄는 동작만 가로챈다 (세로 스크롤·SeekBar 드래그는 자식이 먼저 가져감).
 * - 화면 폭의 20% 이상 끌거나 빠르게 넘기면 옆 페이지로 이동.
 */
class SwipePager(ctx: Context) : FrameLayout(ctx) {
    private val pages = mutableListOf<View>()
    var current = 0
        private set
    var onPageChanged: ((Int) -> Unit)? = null

    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var dragging = false

    fun addPage(v: View) {
        pages += v
        addView(v, LayoutParams(-1, -1))
        v.visibility = if (pages.size - 1 == current) View.VISIBLE else View.GONE
    }

    fun show(index: Int) {
        if (index == current || index !in pages.indices) return
        val from = pages[current]
        val to = pages[index]
        val dir = if (index > current) 1 else -1
        val w = width.toFloat().coerceAtLeast(1f)
        to.translationX = from.translationX + dir * w   // 끌던 위치에 이어서 옆에서 들어온다
        to.visibility = View.VISIBLE
        to.animate().translationX(0f).setDuration(220).start()
        from.animate().translationX(-dir * w).setDuration(220).withEndAction {
            from.visibility = View.GONE
            from.translationX = 0f
        }.start()
        current = index
        onPageChanged?.invoke(index)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x; downY = ev.y; downTime = ev.eventTime; dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.x - downX
                val dy = ev.y - downY
                if (!dragging && abs(dx) > slop * 2 && abs(dx) > abs(dy) * 1.5f) {
                    dragging = true
                    return true
                }
            }
        }
        return false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        val page = pages.getOrNull(current) ?: return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = ev.x; downY = ev.y; downTime = ev.eventTime }
            MotionEvent.ACTION_MOVE -> if (dragging) {
                var dx = ev.x - downX
                // 첫/마지막 페이지에서 바깥쪽으로 끌면 저항감만 준다
                if ((dx > 0 && current == 0) || (dx < 0 && current == pages.lastIndex)) dx *= 0.25f
                page.translationX = dx
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) {
                dragging = false
                val dx = ev.x - downX
                val fast = abs(dx) > slop * 4 && ev.eventTime - downTime < 250
                val target = when {
                    (dx < -width * 0.2f || (fast && dx < 0)) && current < pages.lastIndex -> current + 1
                    (dx > width * 0.2f || (fast && dx > 0)) && current > 0 -> current - 1
                    else -> current
                }
                if (target == current) page.animate().translationX(0f).setDuration(160).start() else show(target)
            }
        }
        return true
    }
}
