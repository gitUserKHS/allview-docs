package com.allview.docs.pdf

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import java.io.Closeable

/**
 * PdfRenderer 래퍼. PdfRenderer 는 스레드 안전하지 않고 한 번에 한 페이지만 열 수 있으므로
 * 모든 접근을 전용 렌더 스레드 하나로 직렬화한다.
 */
class PdfEngine private constructor(
    private val pfd: ParcelFileDescriptor,
    private val renderer: PdfRenderer,
) : Closeable {
    val pageCount = renderer.pageCount
    /** 페이지 크기 (pt). 처음엔 첫 페이지 크기로 채우고 백그라운드에서 점진적으로 갱신 */
    val pageW = FloatArray(pageCount)
    val pageH = FloatArray(pageCount)

    private val thread = HandlerThread("pdf-render", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    @Volatile var closed = false; private set
    @Volatile var sizesComplete = false; private set
    private var sizeListener: ((Int, Int) -> Unit)? = null

    companion object {
        /** 백그라운드 스레드에서 호출할 것 (xref 파싱에 시간이 걸릴 수 있음) */
        fun open(pfd: ParcelFileDescriptor): PdfEngine {
            val r = try { PdfRenderer(pfd) } catch (e: Exception) { pfd.close(); throw e }
            val e = PdfEngine(pfd, r)
            if (e.pageCount > 0) {
                val p = r.openPage(0)
                val w = p.width.toFloat().coerceAtLeast(1f)
                val h = p.height.toFloat().coerceAtLeast(1f)
                p.close()
                e.pageW.fill(w); e.pageH.fill(h)
            }
            return e
        }
    }

    /** 페이지 크기 스캔: 64페이지씩 끊어서 렌더 요청 사이사이에 끼워 넣는다. */
    fun scanSizes(listener: (from: Int, to: Int) -> Unit) {
        sizeListener = listener
        if (sizesComplete) return
        handler.post { scanBatch(1) }
    }

    private fun scanBatch(from: Int) {
        if (closed) return
        val to = minOf(pageCount, from + 64)
        var changed = false
        val w = FloatArray(to - from)
        val h = FloatArray(to - from)
        for (i in from until to) {
            try {
                val p = renderer.openPage(i)
                w[i - from] = p.width.toFloat().coerceAtLeast(1f)
                h[i - from] = p.height.toFloat().coerceAtLeast(1f)
                p.close()
            } catch (_: Exception) {
                w[i - from] = pageW[i]; h[i - from] = pageH[i]
            }
        }
        main.post {
            for (i in from until to) {
                if (pageW[i] != w[i - from] || pageH[i] != h[i - from]) {
                    pageW[i] = w[i - from]; pageH[i] = h[i - from]; changed = true
                }
            }
            if (to >= pageCount) sizesComplete = true
            if (changed || to >= pageCount) sizeListener?.invoke(from, to)
        }
        if (to < pageCount) handler.post { scanBatch(to) }
    }

    /** 렌더 스레드에서만 호출 */
    fun renderOnThread(page: Int, bmp: Bitmap, m: Matrix) {
        if (closed) return
        val p = renderer.openPage(page)
        try {
            bmp.eraseColor(Color.WHITE)
            p.render(bmp, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        } finally {
            p.close()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        sizeListener = null
        handler.removeCallbacksAndMessages(null)
        handler.post {
            try { renderer.close() } catch (_: Exception) {}
            try { pfd.close() } catch (_: Exception) {}
        }
        thread.quitSafely()
    }
}
