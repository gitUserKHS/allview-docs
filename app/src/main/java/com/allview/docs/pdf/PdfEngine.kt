package com.allview.docs.pdf

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.LoadParams
import android.graphics.pdf.PdfRenderer
import android.graphics.pdf.PdfRendererPreV
import android.graphics.pdf.RenderParams
import android.os.Build
import android.os.ext.SdkExtensions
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
    private val renderer: Backend,
) : Closeable {
    /** 플랫폼 렌더러 차이(암호 지원 여부)를 감추는 얇은 추상화 */
    private interface Backend {
        val pageCount: Int
        fun size(page: Int): Pair<Int, Int>
        fun render(page: Int, bmp: Bitmap, m: Matrix)
        fun close()
    }

    private class Legacy(val r: PdfRenderer) : Backend {
        override val pageCount get() = r.pageCount
        override fun size(page: Int) = r.openPage(page).use { it.width to it.height }
        override fun render(page: Int, bmp: Bitmap, m: Matrix) =
            r.openPage(page).use { it.render(bmp, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) }
        override fun close() = r.close()
    }

    @androidx.annotation.RequiresExtension(extension = Build.VERSION_CODES.S, version = 13)
    private class PreV(val r: PdfRendererPreV) : Backend {
        private val params = RenderParams.Builder(RenderParams.RENDER_MODE_FOR_DISPLAY).build()
        override val pageCount get() = r.pageCount
        override fun size(page: Int) = r.openPage(page).use { it.width to it.height }
        override fun render(page: Int, bmp: Bitmap, m: Matrix) = r.openPage(page).use { it.render(bmp, null, m, params) }
        override fun close() = r.close()
    }

    /** 암호가 걸린 PDF. [wrong] 이면 입력한 비밀번호가 틀린 것 */
    class PasswordRequired(val wrong: Boolean) : Exception(if (wrong) "비밀번호가 올바르지 않습니다" else "암호로 보호된 PDF 입니다")

    /** 이 기기에서 암호 PDF 를 열 수 없음 (Android 15 미만이고 시스템 업데이트로도 지원되지 않음) */
    class PasswordUnsupported : Exception("이 기기에서는 암호로 보호된 PDF 를 열 수 없습니다.\nAndroid 15 이상 또는 최신 Google Play 시스템 업데이트가 필요합니다.")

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
        /** 비밀번호 PDF 지원 여부: Android 15+ 는 PdfRenderer, 12~14 는 SDK 확장 13 의 PdfRendererPreV */
        val passwordSupported: Boolean
            get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= 13)

        fun open(pfd: ParcelFileDescriptor, password: String? = null): PdfEngine {
            val r: Backend = try {
                openBackend(pfd, password)
            } catch (e: SecurityException) {
                pfd.close()
                if (!passwordSupported) throw PasswordUnsupported()
                throw PasswordRequired(wrong = password != null)
            } catch (e: Exception) {
                pfd.close(); throw e
            }
            val e = PdfEngine(pfd, r)
            if (e.pageCount > 0) {
                val (w0, h0) = r.size(0)
                e.pageW.fill(w0.toFloat().coerceAtLeast(1f)); e.pageH.fill(h0.toFloat().coerceAtLeast(1f))
            }
            return e
        }

        @Suppress("NewApi")
        private fun openBackend(pfd: ParcelFileDescriptor, password: String?): Backend {
            if (password == null) return Legacy(PdfRenderer(pfd))
            val lp = LoadParams.Builder().setPassword(password).build()
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) Legacy(PdfRenderer(pfd, lp))
            else PreV(PdfRendererPreV(pfd, lp))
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
                val (pw, ph) = renderer.size(i)
                w[i - from] = pw.toFloat().coerceAtLeast(1f)
                h[i - from] = ph.toFloat().coerceAtLeast(1f)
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
        bmp.eraseColor(Color.WHITE)
        renderer.render(page, bmp, m)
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
