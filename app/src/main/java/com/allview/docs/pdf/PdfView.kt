package com.allview.docs.pdf

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.LruCache
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 직접 그리는 PDF 뷰.
 *
 * - 기본 렌더: 화면 폭 해상도의 페이지 비트맵 (LRU 캐시, 비트맵 재사용 풀)
 * - 확대 시: 확대가 멈추면 "보이는 영역만" 화면 해상도로 렌더한 고해상도 패치를 덧그림
 *   → 8배 확대에서도 메모리는 화면 1장 분량
 * - 렌더 요청은 한 번에 1개만 진행, 실행 직전에 아직 보이는 페이지인지 확인 → 빠른 스크롤에도 큐가 쌓이지 않음
 */
class PdfView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {

    interface Listener {
        fun onPageChanged(page: Int, count: Int)
        fun onTap()
    }

    private class Patch(val page: Int, val zoom: Float, val rect: RectF, val bmp: Bitmap)

    private val density = resources.displayMetrics.density
    private val gap = 8 * density
    private val main = Handler(Looper.getMainLooper())

    private var engine: PdfEngine? = null
    private var n = 0
    private var tops = FloatArray(1)

    private var zoom = 1f
    private var sx = 0f
    private var sy = 0f
    private val minZoom = 1f
    private val maxZoom = 8f

    var listener: Listener? = null
    private var lastReportedPage = -1
    private var pendingPage = -1

    // 렌더 상태
    private val pool = BitmapPool()
    private val cache: LruCache<Int, Bitmap>
    private val patches = ArrayList<Patch>()
    private var inFlight = false
    private var generation = 0
    @Volatile private var wantFirst = 0
    @Volatile private var wantLast = -1
    private var visFirst = 0
    private var visLast = -1

    // 입력 상태
    private val scroller = OverScroller(ctx)
    private var touching = false
    private var scaling = false
    private var zoomAnim: ValueAnimator? = null
    private var draggingBar = false
    private var barGrab = 0f
    private var barAlpha = 0f
    private val hideBar = Runnable { barAlpha = 0f; invalidate() }
    private val idleRender = Runnable { scheduleRender() }

    // 그리기 도구
    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val pagePaint = Paint().apply { color = 0xFFFFFFFF.toInt() }
    private val borderPaint = Paint().apply { color = 0x22000000; style = Paint.Style.STROKE; strokeWidth = 1f }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC3D5AFE.toInt() }
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xD9303040.toInt() }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); textSize = 13 * density }
    private val dst = RectF()
    private val tmpRect = RectF()
    var backgroundColorInt = 0xFFE4E6EB.toInt()

    var nightMode = false
        set(v) {
            field = v
            val f = if (v) ColorMatrixColorFilter(
                ColorMatrix(floatArrayOf(-1f, 0f, 0f, 0f, 255f, 0f, -1f, 0f, 0f, 255f, 0f, 0f, -1f, 0f, 255f, 0f, 0f, 0f, 1f, 0f))
            ) else null
            bmpPaint.colorFilter = f
            pagePaint.color = if (v) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
            invalidate()
        }

    init {
        val maxMem = Runtime.getRuntime().maxMemory()
        val budget = min(maxMem / 4, 192L * 1024 * 1024).toInt()
        cache = object : LruCache<Int, Bitmap>(budget) {
            override fun sizeOf(key: Int, value: Bitmap) = value.allocationByteCount
            override fun entryRemoved(evicted: Boolean, key: Int, old: Bitmap, new: Bitmap?) {
                if (old !== new) pool.put(old)
            }
        }
    }

    fun setEngine(e: PdfEngine, startPage: Int) {
        engine = e
        n = e.pageCount
        pendingPage = startPage
        relayout(keepPosition = false)
        e.scanSizes { _, _ -> relayout(keepPosition = true) }
        invalidate()
    }

    fun release() {
        generation++
        engine = null
        cache.evictAll()
        clearPatches()
        pool.clear()
    }

    val pageCount get() = n

    fun currentPage(): Int = if (n == 0) 0 else pageAt((sy + height / 3f) / zoom)

    fun goToPage(p: Int) {
        if (n == 0) return
        if (width == 0) { pendingPage = p; return }
        val i = p.coerceIn(0, n - 1)
        scroller.forceFinished(true)
        sy = (tops[i] - gap / 2) * zoom
        clampScroll()
        clearPatches()
        invalidate()
        onIdle()
    }

    // ───────────────────────── 레이아웃 ─────────────────────────

    private fun pageHeight(i: Int): Float = tops[i + 1] - tops[i] - gap

    private fun relayout(keepPosition: Boolean) {
        val e = engine ?: return
        val w = width.toFloat()
        if (w <= 0f || n == 0) return
        // 기준점 유지: 현재 페이지와 페이지 내 비율
        var anchorPage = 0
        var anchorFrac = 0f
        if (keepPosition && tops.size == n + 1) {
            val baseY = sy / zoom
            anchorPage = pageAt(baseY)
            val ph = pageHeight(anchorPage)
            anchorFrac = if (ph > 0) (baseY - tops[anchorPage]) / ph else 0f
        }
        if (tops.size != n + 1) tops = FloatArray(n + 1)
        var y = gap
        for (i in 0 until n) {
            tops[i] = y
            y += w * e.pageH[i] / e.pageW[i] + gap
        }
        tops[n] = y
        if (keepPosition) {
            sy = (tops[anchorPage] + anchorFrac * pageHeight(anchorPage)) * zoom
        }
        if (pendingPage >= 0) {
            val p = pendingPage.coerceIn(0, n - 1)
            pendingPage = -1
            sy = (tops[p] - gap / 2) * zoom
        }
        clampScroll()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        clearPatches()
        relayout(keepPosition = oldw > 0)
    }

    private fun maxScrollX() = max(0f, width * zoom - width)
    private fun maxScrollY() = max(0f, tops[n.coerceAtMost(tops.size - 1)] * zoom - height)

    private fun clampScroll() {
        sx = sx.coerceIn(0f, maxScrollX())
        sy = sy.coerceIn(0f, maxScrollY())
    }

    /** 기준 좌표 y 가 속한 페이지 (이진 탐색) */
    private fun pageAt(baseY: Float): Int {
        if (n == 0) return 0
        var lo = 0
        var hi = n - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (tops[mid] - gap <= baseY) lo = mid else hi = mid - 1
        }
        return lo
    }

    // ───────────────────────── 그리기 ─────────────────────────

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(if (nightMode) 0xFF101114.toInt() else backgroundColorInt)
        if (n == 0 || width == 0 || tops.size != n + 1) return
        val top = sy / zoom
        val bottom = (sy + height) / zoom
        var i = pageAt(top)
        val first = i
        while (i < n && tops[i] < bottom) {
            dst.set(-sx, tops[i] * zoom - sy, width * zoom - sx, (tops[i] + pageHeight(i)) * zoom - sy)
            val bmp = cache.get(i)
            if (bmp != null && !bmp.isRecycled) canvas.drawBitmap(bmp, null, dst, bmpPaint)
            else canvas.drawRect(dst, pagePaint)
            for (p in patches) {
                if (p.page == i && p.zoom == zoom) {
                    tmpRect.set(p.rect.left * zoom - sx, p.rect.top * zoom - sy, p.rect.right * zoom - sx, p.rect.bottom * zoom - sy)
                    canvas.drawBitmap(p.bmp, null, tmpRect, bmpPaint)
                }
            }
            canvas.drawRect(dst, borderPaint)
            i++
        }
        visFirst = first
        visLast = i - 1
        wantFirst = first - 1
        wantLast = i + 1

        val cur = currentPage()
        if (cur != lastReportedPage) {
            lastReportedPage = cur
            listener?.onPageChanged(cur, n)
        }
        drawScrollbar(canvas, cur)
        scheduleRender()
    }

    private fun barHeight() = 48 * density
    private fun barTop(): Float {
        val my = maxScrollY()
        return if (my <= 0f) 0f else sy / my * (height - barHeight())
    }

    private fun drawScrollbar(canvas: Canvas, cur: Int) {
        if (barAlpha <= 0f && !draggingBar) return
        val t = barTop()
        tmpRect.set(width - 10 * density, t, width - 4 * density, t + barHeight())
        canvas.drawRoundRect(tmpRect, 3 * density, 3 * density, barPaint)
        val label = "${cur + 1} / $n"
        val tw = textPaint.measureText(label)
        val ph = 28 * density
        val cy = if (draggingBar) (t + barHeight() / 2).coerceIn(ph / 2, height - ph / 2) else 12 * density + ph / 2
        val right = if (draggingBar) width - 24 * density else width - 16 * density
        tmpRect.set(right - tw - 24 * density, cy - ph / 2, right, cy + ph / 2)
        canvas.drawRoundRect(tmpRect, ph / 2, ph / 2, pillPaint)
        canvas.drawText(label, tmpRect.left + 12 * density, cy + textPaint.textSize / 3, textPaint)
    }

    private fun showBar() {
        barAlpha = 1f
        removeCallbacks(hideBar)
        if (!draggingBar) postDelayed(hideBar, 1500)
    }

    // ───────────────────────── 렌더 스케줄링 ─────────────────────────

    private fun isMoving() = touching || scaling || !scroller.isFinished || zoomAnim?.isRunning == true

    private fun renderWidth() = min(width, 2048)

    private fun scheduleRender() {
        val e = engine ?: return
        if (inFlight || width == 0 || n == 0 || e.closed) return
        val tw = renderWidth()
        // 1) 보이는 페이지 → 2) 위아래 이웃 페이지 기본 렌더
        for (p in visFirst..visLast + 1) if (needsBase(p, tw)) { startBase(e, p, tw); return }
        if (needsBase(visFirst - 1, tw)) { startBase(e, visFirst - 1, tw); return }
        // 3) 확대 상태에서 멈춰 있으면 고해상도 패치
        if (zoom > 1.05f && !isMoving()) {
            patches.removeAll { p ->
                val stale = p.page < visFirst || p.page > visLast || p.zoom != zoom
                if (stale) pool.put(p.bmp)
                stale
            }
            for (p in visFirst..visLast) if (needsPatch(p)) { startPatch(e, p); return }
        }
    }

    private fun needsBase(p: Int, tw: Int): Boolean {
        if (p < 0 || p >= n) return false
        val b = cache.get(p) ?: return true
        return b.width != tw
    }

    private fun visibleBaseRect(p: Int, out: RectF): Boolean {
        val l = max(0f, -sx)
        val t = max(0f, tops[p] * zoom - sy)
        val r = min(width.toFloat(), width * zoom - sx)
        val b = min(height.toFloat(), (tops[p] + pageHeight(p)) * zoom - sy)
        if (r - l < 1f || b - t < 1f) return false
        out.set((l + sx) / zoom, (t + sy) / zoom, (r + sx) / zoom, (b + sy) / zoom)
        return true
    }

    private fun needsPatch(p: Int): Boolean {
        if (!visibleBaseRect(p, tmpRect)) return false
        val tol = 1f / zoom
        return patches.none { it.page == p && it.zoom == zoom &&
            it.rect.left <= tmpRect.left + tol && it.rect.top <= tmpRect.top + tol &&
            it.rect.right >= tmpRect.right - tol && it.rect.bottom >= tmpRect.bottom - tol }
    }

    private fun startBase(e: PdfEngine, p: Int, w: Int) {
        inFlight = true
        val gen = generation
        val h = (w * e.pageH[p] / e.pageW[p]).roundToInt().coerceIn(1, 8192)
        val m = Matrix().apply { setScale(w / e.pageW[p], h / e.pageH[p]) }
        e.handler.post {
            var bmp: Bitmap? = null
            if (p in wantFirst..wantLast && gen == generation) {
                try {
                    bmp = pool.obtain(w, h)
                    e.renderOnThread(p, bmp, m)
                } catch (oom: OutOfMemoryError) {
                    bmp?.let { pool.put(it) }; bmp = null
                    main.post { cache.trimToSize(cache.size() / 2) }
                } catch (ex: Exception) {
                    bmp?.let { pool.put(it) }; bmp = null
                }
            }
            main.post {
                inFlight = false
                if (bmp != null) {
                    if (gen == generation && engine != null) cache.put(p, bmp) else pool.put(bmp)
                    invalidate()
                } else scheduleRender()
            }
        }
    }

    private fun startPatch(e: PdfEngine, p: Int) {
        val l = floor(max(0f, -sx)).toInt()
        val t = floor(max(0f, tops[p] * zoom - sy)).toInt()
        val r = ceil(min(width.toFloat(), width * zoom - sx)).toInt()
        val b = ceil(min(height.toFloat(), (tops[p] + pageHeight(p)) * zoom - sy)).toInt()
        val pw = r - l
        val ph = b - t
        if (pw < 1 || ph < 1) return
        inFlight = true
        val gen = generation
        val z = zoom
        val pageLeft = -sx
        val pageTop = tops[p] * zoom - sy
        val scale = width * zoom / e.pageW[p]
        val m = Matrix().apply { setScale(scale, scale); postTranslate(pageLeft - l, pageTop - t) }
        val rect = RectF((l + sx) / zoom, (t + sy) / zoom, (r + sx) / zoom, (b + sy) / zoom)
        e.handler.post {
            var bmp: Bitmap? = null
            if (gen == generation) {
                try {
                    bmp = pool.obtain(pw, ph)
                    e.renderOnThread(p, bmp, m)
                } catch (_: Throwable) {
                    bmp?.let { pool.put(it) }; bmp = null
                }
            }
            main.post {
                inFlight = false
                if (bmp != null && gen == generation && zoom == z) {
                    patches.removeAll { old -> (old.page == p).also { if (it) pool.put(old.bmp) } }
                    patches.add(Patch(p, z, rect, bmp))
                    invalidate()
                } else {
                    bmp?.let { pool.put(it) }
                    scheduleRender()
                }
            }
        }
    }

    private fun clearPatches() {
        for (p in patches) pool.put(p.bmp)
        patches.clear()
    }

    private fun onIdle() {
        removeCallbacks(idleRender)
        postDelayed(idleRender, 120)
    }

    // ───────────────────────── 입력 ─────────────────────────

    private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            scroller.forceFinished(true)
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (scaling) return false
            sx += dx; sy += dy
            clampScroll()
            showBar()
            invalidate()
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (scaling) return false
            scroller.fling(
                sx.roundToInt(), sy.roundToInt(), -vx.roundToInt(), -vy.roundToInt(),
                0, maxScrollX().roundToInt(), 0, maxScrollY().roundToInt()
            )
            postInvalidateOnAnimation()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            animateZoom(if (zoom < 1.6f) 2.5f else 1f, e.x, e.y)
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            listener?.onTap()
            return true
        }
    })

    private val scaleDetector = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            scaling = true
            scroller.forceFinished(true)
            return true
        }

        override fun onScale(d: ScaleGestureDetector): Boolean {
            setZoom(zoom * d.scaleFactor, d.focusX, d.focusY)
            return true
        }

        override fun onScaleEnd(d: ScaleGestureDetector) {
            scaling = false
            onIdle()
        }
    }).apply { isQuickScaleEnabled = false }

    private fun setZoom(z: Float, fx: Float, fy: Float) {
        val nz = z.coerceIn(minZoom, maxZoom)
        if (nz == zoom) return
        val docX = (sx + fx) / zoom
        val docY = (sy + fy) / zoom
        zoom = nz
        sx = docX * nz - fx
        sy = docY * nz - fy
        clampScroll()
        clearPatches()
        invalidate()
    }

    private fun animateZoom(target: Float, fx: Float, fy: Float) {
        zoomAnim?.cancel()
        zoomAnim = ValueAnimator.ofFloat(zoom, target).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener { setZoom(it.animatedValue as Float, fx, fy) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) = onIdle()
            })
            start()
        }
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            sx = scroller.currX.toFloat()
            sy = scroller.currY.toFloat()
            clampScroll()
            showBar()
            postInvalidateOnAnimation()
            if (scroller.isFinished) onIdle()
        }
    }

    private fun handleBarTouch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val t = barTop()
                if (barAlpha > 0f && maxScrollY() > height && e.x > width - 40 * density &&
                    e.y > t - 20 * density && e.y < t + barHeight() + 20 * density
                ) {
                    draggingBar = true
                    barGrab = e.y - t
                    scroller.forceFinished(true)
                    parent?.requestDisallowInterceptTouchEvent(true)
                    removeCallbacks(hideBar)
                    invalidate()
                    return true
                }
            }
            MotionEvent.ACTION_MOVE -> if (draggingBar) {
                val f = ((e.y - barGrab) / (height - barHeight())).coerceIn(0f, 1f)
                sy = f * maxScrollY()
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (draggingBar) {
                draggingBar = false
                showBar()
                onIdle()
                return true
            }
        }
        return draggingBar
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (handleBarTouch(e)) return true
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { touching = true; zoomAnim?.cancel() }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> touching = false
        }
        scaleDetector.onTouchEvent(e)
        gestures.onTouchEvent(e)
        if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
            if (scroller.isFinished) onIdle()
        }
        return true
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(idleRender)
        removeCallbacks(hideBar)
        zoomAnim?.cancel()
    }

    /** 비트맵 재사용 풀: reconfigure 로 할당을 피해 GC 멈춤을 줄인다. */
    private class BitmapPool {
        private val list = ArrayList<Bitmap>()

        @Synchronized
        fun obtain(w: Int, h: Int): Bitmap {
            val need = w.toLong() * h * 4
            var best = -1
            for (i in list.indices) {
                val b = list[i]
                if (b.allocationByteCount >= need && (best < 0 || b.allocationByteCount < list[best].allocationByteCount)) best = i
            }
            if (best >= 0) {
                val b = list.removeAt(best)
                try {
                    b.reconfigure(w, h, Bitmap.Config.ARGB_8888)
                    return b
                } catch (_: Exception) {
                    b.recycle()
                }
            }
            return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        }

        @Synchronized
        fun put(b: Bitmap) {
            if (b.isRecycled || !b.isMutable) return
            if (list.size >= 6) {
                // 가장 작은 것을 버린다
                var min = 0
                for (i in list.indices) if (list[i].allocationByteCount < list[min].allocationByteCount) min = i
                list.removeAt(min).recycle()
            }
            list.add(b)
        }

        @Synchronized
        fun clear() {
            list.forEach { it.recycle() }
            list.clear()
        }
    }
}
