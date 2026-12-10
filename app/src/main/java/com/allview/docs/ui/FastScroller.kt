package com.allview.docs.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * 대용량 리스트용 빠른 스크롤 핸들. 항목 높이가 제각각이어도 "항목 번호" 기준으로 위치를 계산하므로
 * 수만 개의 청크도 즉시 이동할 수 있다. RecyclerView 위에 겹쳐 두며, 손잡이 영역 밖 터치는 통과시킨다.
 */
class FastScroller @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private val d = resources.displayMetrics.density
    private val thumbW = 6 * d
    private val thumbH = 52 * d
    private val touchW = 36 * d
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF3D5AFE.toInt() }
    private val bubblePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE6303040.toInt() }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 14 * d }
    private val rect = RectF()

    private var rv: RecyclerView? = null
    private var label: ((Int) -> String)? = null
    private var fraction = 0f
    private var dragging = false
    private var grabOffset = 0f
    private var visibleAlpha = 0f
    private val hide = Runnable { animateAlpha(0f) }

    fun attach(recycler: RecyclerView, labelFor: (Int) -> String) {
        rv = recycler
        label = labelFor
        recycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dragging) return
                update()
                if (dy != 0) show()
            }
        })
    }

    private fun update() {
        val r = rv ?: return
        val lm = r.layoutManager as? LinearLayoutManager ?: return
        val count = r.adapter?.itemCount ?: 0
        if (count <= 1) { fraction = 0f; invalidate(); return }
        val first = lm.findFirstVisibleItemPosition()
        if (first < 0) return
        val v = lm.findViewByPosition(first)
        val inner = if (v != null && v.height > 0) (-v.top).toFloat() / v.height else 0f
        val last = lm.findLastCompletelyVisibleItemPosition()
        fraction = if (last == count - 1 && !r.canScrollVertically(1)) 1f
        else ((first + inner) / (count - 1).coerceAtLeast(1)).coerceIn(0f, 1f)
        invalidate()
    }

    private fun show() {
        removeCallbacks(hide)
        if (visibleAlpha < 1f) animateAlpha(1f)
        postDelayed(hide, 1400)
    }

    private fun animateAlpha(target: Float) {
        visibleAlpha = target
        invalidate()
    }

    private fun thumbTop() = fraction * (height - thumbH)

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val r = rv ?: return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val top = thumbTop()
                if (visibleAlpha > 0f && e.x >= width - touchW && e.y >= top - 16 * d && e.y <= top + thumbH + 16 * d) {
                    dragging = true
                    grabOffset = e.y - top
                    r.stopScroll()
                    parent.requestDisallowInterceptTouchEvent(true)
                    removeCallbacks(hide)
                    return true
                }
                return false
            }
            MotionEvent.ACTION_MOVE -> if (dragging) {
                fraction = ((e.y - grabOffset) / (height - thumbH)).coerceIn(0f, 1f)
                val count = r.adapter?.itemCount ?: 0
                if (count > 0) {
                    val pos = (fraction * (count - 1)).toInt()
                    (r.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(pos, 0)
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) {
                dragging = false
                postDelayed(hide, 1400)
                invalidate()
                return true
            }
        }
        return dragging
    }

    override fun onDraw(canvas: Canvas) {
        if (visibleAlpha <= 0f && !dragging) return
        val top = thumbTop()
        rect.set(width - thumbW - 4 * d, top, width - 4 * d, top + thumbH)
        canvas.drawRoundRect(rect, thumbW, thumbW, thumbPaint)
        if (dragging) {
            val count = rv?.adapter?.itemCount ?: 0
            val pos = (fraction * (count - 1).coerceAtLeast(0)).toInt()
            val text = label?.invoke(pos) ?: return
            val tw = textPaint.measureText(text)
            val bw = tw + 28 * d
            val bh = 36 * d
            val cy = (top + thumbH / 2).coerceIn(bh / 2, height - bh / 2)
            rect.set(width - touchW - bw, cy - bh / 2, width - touchW, cy + bh / 2)
            canvas.drawRoundRect(rect, bh / 2, bh / 2, bubblePaint)
            canvas.drawText(text, rect.left + 14 * d, cy + textPaint.textSize / 3, textPaint)
        }
    }
}
