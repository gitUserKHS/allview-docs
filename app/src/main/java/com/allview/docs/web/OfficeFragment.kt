package com.allview.docs.web

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.MenuProvider
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.allview.docs.BookmarkTarget
import com.allview.docs.Bookmarks
import com.allview.docs.DocViewModel
import com.allview.docs.R
import com.allview.docs.ViewerHost
import com.allview.docs.office.OfficeConverter
import com.allview.docs.office.PasswordRequiredException
import com.allview.docs.ui.askPassword
import com.allview.docs.ui.dp
import com.allview.docs.ui.visible
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** 오피스/한글 문서: 백그라운드에서 HTML 로 변환 후 WebView 로 표시 (읽기 전용). */
/** 스크롤 범위를 노출하는 WebView (책갈피 위치 비율 계산용) */
class DocWebView(ctx: android.content.Context) : WebView(ctx) {
    val maxScroll: Int get() = (computeVerticalScrollRange() - height).coerceAtLeast(0)
}

class OfficeFragment : Fragment(), MenuProvider, BookmarkTarget {
    private val vm: DocViewModel by activityViewModels()
    private var web: DocWebView? = null
    private var pageReady = false
    private var pendingFraction = -1.0
    private lateinit var progress: View
    private lateinit var message: TextView

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        val root = FrameLayout(ctx)
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(ProgressBar(ctx), LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(48)))
            message = TextView(ctx).apply {
                text = "문서를 변환하는 중…"
                gravity = Gravity.CENTER
                setPadding(ctx.dp(24), ctx.dp(12), ctx.dp(24), 0)
                setTextColor(ctx.getColor(R.color.text_sub))
            }
            addView(message)
        }
        progress = box
        root.addView(box, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        requireActivity().addMenuProvider(this, viewLifecycleOwner, Lifecycle.State.RESUMED)
        vm.officeDir?.let { show(it); return }
        convert(vm.password)
    }

    private fun convert(password: String?) {
        val src = vm.source ?: return
        val type = vm.type
        (progress as LinearLayout).getChildAt(0).visible(true)
        message.text = if (password != null) "복호화하는 중…" else "문서를 변환하는 중…"
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val r = withContext(Dispatchers.IO) { OfficeConverter.convert(requireContext().applicationContext, src, type, password) }
                vm.officeDir = r.dir
                vm.officeTemp = r.temporary
                if (r.temporary) vm.password = password
                show(r.dir)
            } catch (e: PasswordRequiredException) {
                (progress as LinearLayout).getChildAt(0).visible(false)
                message.text = "암호로 보호된 문서입니다."
                requireContext().askPassword(src.name, e.wrong, onOk = { convert(it) },
                    onCancel = { message.text = "암호로 보호된 문서입니다.\n비밀번호를 입력해야 열 수 있습니다." })
            } catch (e: Throwable) {
                (progress as LinearLayout).getChildAt(0).visible(false)
                message.text = "문서를 표시할 수 없습니다.\n\n${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun show(dir: File) {
        val ctx = requireContext()
        val w = DocWebView(ctx)
        pageReady = false
        web = w
        w.settings.apply {
            javaScriptEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            builtInZoomControls = true
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = false
            textZoom = 100
        }
        w.setBackgroundColor(0xFFE6E8EC.toInt())
        val canonicalRoot = dir.canonicalPath
        w.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val u = request.url
                if (u.host != "doc.local") return WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), "".byteInputStream())
                val path = (u.path ?: "/").trimStart('/').ifEmpty { "index.html" }
                val f = File(dir, path)
                if (!f.canonicalPath.startsWith(canonicalRoot) || !f.isFile) {
                    return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), "".byteInputStream())
                }
                val ext = f.extension.lowercase()
                val mime = when (ext) {
                    "html" -> "text/html"
                    "svg" -> "image/svg+xml"
                    else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
                }
                return WebResourceResponse(mime, if (ext == "html") "utf-8" else null, f.inputStream().buffered(1 shl 16))
            }

            override fun onPageFinished(view: WebView, url: String?) {
                // 레이아웃이 실제로 그려진 뒤에 위치 복원
                view.postVisualStateCallback(1, object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) {
                        if (web !== view) return
                        pageReady = true
                        if (pendingFraction >= 0) { scrollToFraction(pendingFraction); pendingFraction = -1.0 }
                        (activity as? ViewerHost)?.onDocumentReady()
                    }
                })
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (request.url.host == "doc.local") return false
                try { startActivity(Intent(Intent.ACTION_VIEW, request.url)) } catch (_: Exception) {}
                return true
            }
        }
        (view as FrameLayout).addView(w, 0, FrameLayout.LayoutParams(-1, -1))
        progress.visible(false)
        w.loadUrl("https://doc.local/index.html")
        (activity as? ViewerHost)?.setSubtitle("${vm.type.label} · 읽기 전용")
    }

    override fun currentMark(): Bookmarks.Mark? {
        val w = web ?: return null
        if (!pageReady) return null
        val max = w.maxScroll
        val f = if (max <= 0) 0.0 else (w.scrollY.toDouble() / max).coerceIn(0.0, 1.0)
        return Bookmarks.Mark(f, "약 ${(f * 100).toInt()}% 위치", System.currentTimeMillis())
    }

    override fun goToMark(mark: Bookmarks.Mark) {
        if (!pageReady) { pendingFraction = mark.pos; return }
        scrollToFraction(mark.pos)
    }

    private fun scrollToFraction(f: Double) {
        val w = web ?: return
        w.scrollTo(0, (w.maxScroll * f.coerceIn(0.0, 1.0)).toInt())
    }

    override fun onDestroyView() {
        web?.destroy()
        web = null
        super.onDestroyView()
    }

    override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
        menu.add(0, 1, 1, "글자 크게")
        menu.add(0, 2, 2, "글자 작게")
        menu.add(0, 3, 3, "다시 변환")
    }

    override fun onMenuItemSelected(item: MenuItem): Boolean {
        val w = web
        when (item.itemId) {
            1 -> w?.settings?.let { it.textZoom = (it.textZoom + 10).coerceAtMost(250) }
            2 -> w?.settings?.let { it.textZoom = (it.textZoom - 10).coerceAtLeast(50) }
            3 -> {
                vm.officeDir?.deleteRecursively()
                vm.officeDir = null
                vm.officeTemp = false
                parentFragmentManager.beginTransaction().replace(id, OfficeFragment()).commit()
            }
            else -> return false
        }
        return true
    }
}
