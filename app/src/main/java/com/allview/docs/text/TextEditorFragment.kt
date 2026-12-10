package com.allview.docs.text

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.Layout
import android.text.Spannable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextWatcher
import android.text.method.LinkMovementMethod
import android.text.style.BackgroundColorSpan
import android.util.LruCache
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.os.bundleOf
import androidx.core.text.PrecomputedTextCompat
import androidx.core.view.MenuProvider
import androidx.core.view.doOnLayout
import androidx.core.widget.TextViewCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.allview.docs.BookmarkTarget
import com.allview.docs.Bookmarks
import com.allview.docs.DocViewModel
import com.allview.docs.R
import com.allview.docs.RecentFiles
import com.allview.docs.ViewerHost
import com.allview.docs.io.DocSource
import com.allview.docs.ui.FastScroller
import com.allview.docs.ui.ProgressDialogHandle
import com.allview.docs.ui.dp
import com.allview.docs.ui.formatSize
import com.allview.docs.ui.prefs
import com.allview.docs.ui.toast
import com.allview.docs.ui.visible
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.noties.markwon.Markwon
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin
import io.noties.markwon.ext.tables.TablePlugin
import io.noties.markwon.ext.tables.TableRowSpan
import io.noties.markwon.ext.tasklist.TaskListPlugin
import io.noties.markwon.linkify.LinkifyPlugin
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.charset.Charset
import kotlin.concurrent.thread

/**
 * 텍스트 / 마크다운 / HTML 공용 뷰어·에디터.
 *
 * 성능 포인트
 * - 문서를 청크 단위 RecyclerView 로 가상화 → 1GB 파일도 메모리 수 MB
 * - 청크 디코딩 + 마크다운 렌더 + 텍스트 측정(PrecomputedText)을 백그라운드에서 수행
 * - 스크롤 방향으로 다음 청크를 미리 렌더(prefetch)
 */
class TextEditorFragment : Fragment(), MenuProvider, BookmarkTarget {

    companion object {
        fun newInstance(kind: TextKind, startEdit: Boolean) = TextEditorFragment().apply {
            arguments = bundleOf("kind" to kind.name, "edit" to startEdit)
        }

        private const val M_EDIT = 1
        private const val M_DONE = 2
        private const val M_UNDO = 3
        private const val M_REDO = 4
        private const val M_SAVE = 5
        private const val M_SEARCH = 6
        private const val M_PREVIEW = 7
        private const val M_SOURCE = 8
        private const val M_GOTO = 9
        private const val M_SAVE_AS = 10
        private const val M_ENCODING = 11
        private const val M_FONT_UP = 12
        private const val M_FONT_DOWN = 13
        private const val M_MONO = 14
        private const val M_JS = 15
        private const val M_INFO = 16
        private const val M_REPLACE = 17
    }

    private enum class Mode { VIEW, EDIT, PREVIEW }

    private val vm: DocViewModel by activityViewModels()
    private lateinit var kind: TextKind
    private var mode = Mode.VIEW

    private lateinit var recycler: RecyclerView
    private lateinit var lm: LinearLayoutManager
    private lateinit var scroller: FastScroller
    private lateinit var loading: View
    private lateinit var loadingText: TextView
    private lateinit var searchBar: View
    private lateinit var searchInput: EditText
    private lateinit var searchCase: CheckBox
    private lateinit var replaceRow: View
    private lateinit var replaceInput: EditText
    private lateinit var searchStatus: TextView
    private lateinit var webContainer: FrameLayout
    private var web: WebView? = null

    private val adapter = ChunkAdapter()
    private var markwon: Markwon? = null

    private var textSizeSp = 16f
    private var mono = false
    private var styleGen = 0
    private var params: PrecomputedTextCompat.Params? = null
    private var textColor = 0
    private var hitColor = 0
    private var hitCurColor = 0

    /** 렌더 결과 캐시 (청크 → 측정 완료된 텍스트) */
    private val renderCache = LruCache<Int, CharSequence>(48)
    private val jobs = HashMap<Int, Job>()
    private var renderGen = 0

    @OptIn(ExperimentalCoroutinesApi::class)
    private val renderDispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(2)

    private var pxPerByte = 0f
    private var heightSamples = 0

    private var highlight: TextDocument.Match? = null
    private var searchQuery: String = ""
    private var pendingReveal: Pair<Int, Int>? = null // chunk, char offset
    /** 대상 줄을 화면 맨 위에 둘지 (책갈피) 아니면 1/3 지점에 둘지 (검색·이동) */
    private var revealAtTop = false
    /** 0 이상이면 offset 대신 렌더된 텍스트 길이 대비 비율로 위치 지정 (마크다운 미리보기) */
    private var revealFraction = -1f
    private var searchJob: Job? = null
    private var applyingHistory = false

    private lateinit var backCallback: OnBackPressedCallback
    private val saveAsLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) saveAs(uri)
    }

    private val host get() = activity as? ViewerHost

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        kind = TextKind.valueOf(requireArguments().getString("kind") ?: TextKind.PLAIN.name)
        val p = requireContext().prefs()
        textSizeSp = p.getFloat("text_size", 16f)
        mono = p.getBoolean("mono", false)
        mode = when {
            savedInstanceState != null -> Mode.values()[savedInstanceState.getInt("mode")]
            requireArguments().getBoolean("edit") -> Mode.EDIT
            kind == TextKind.PLAIN -> Mode.VIEW
            else -> Mode.PREVIEW
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("mode", mode.ordinal)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_text, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val ctx = requireContext()
        textColor = ContextCompat.getColor(ctx, R.color.text_main)
        hitColor = ContextCompat.getColor(ctx, R.color.search_hit)
        hitCurColor = ContextCompat.getColor(ctx, R.color.search_hit_current)

        recycler = view.findViewById(R.id.list)
        scroller = view.findViewById(R.id.scroller)
        loading = view.findViewById(R.id.loading)
        loadingText = view.findViewById(R.id.loadingText)
        searchBar = view.findViewById(R.id.searchBar)
        searchInput = view.findViewById(R.id.searchInput)
        searchCase = view.findViewById(R.id.searchCase)
        replaceRow = view.findViewById(R.id.replaceRow)
        replaceInput = view.findViewById(R.id.replaceInput)
        searchStatus = view.findViewById(R.id.searchStatus)
        webContainer = view.findViewById(R.id.webContainer)

        lm = LinearLayoutManager(ctx)
        recycler.layoutManager = lm
        recycler.itemAnimator = null
        recycler.setItemViewCacheSize(4)
        recycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) = prefetch(dy)
        })
        scroller.attach(recycler) { pos -> "줄 ${"%,d".format((vm.textDoc?.firstLineOf(pos) ?: 0) + 1)}" }

        setupSearch(view)
        rebuildStyle()

        backCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() = confirmDiscard { requireActivity().finish() }
        }
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, backCallback)
        requireActivity().addMenuProvider(this, viewLifecycleOwner, Lifecycle.State.RESUMED)

        if (vm.textDoc == null) load(null) else attach()
    }

    override fun onDestroyView() {
        rememberScroll()
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        web?.destroy()
        web = null
        super.onDestroyView()
    }

    override fun onPause() {
        super.onPause()
        rememberScroll()
    }

    private fun rememberScroll() {
        if (!this::lm.isInitialized) return
        val first = lm.findFirstVisibleItemPosition()
        if (first >= 0) {
            vm.textScrollPos = first
            vm.textScrollOffset = lm.findViewByPosition(first)?.top ?: 0
        }
    }

    // ───────────────────────── 로딩 ─────────────────────────

    private fun workDir() = File(requireContext().cacheDir, "textwork")

    private fun load(forced: Charset?) {
        val src = vm.source ?: return
        loading.visible(true)
        loadingText.text = "문서 색인 중…"
        recycler.adapter = null
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val dir = workDir()
                val doc = withContext(Dispatchers.IO) {
                    val bs = src.openByteSource()
                    try {
                        TextDocument.open(bs, dir, kind, forced) { p ->
                            activity?.runOnUiThread { loadingText.text = "문서 색인 중… ${(p * 100).toInt()}%" }
                        }
                    } catch (e: Throwable) {
                        bs.close(); throw e
                    }
                }
                vm.replaceTextDoc(doc)
                attach()
            } catch (e: Exception) {
                loading.visible(false)
                showError("문서를 열 수 없습니다\n${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun attach() {
        loading.visible(false)
        renderGen++
        renderCache.evictAll()
        recycler.adapter = adapter
        adapter.notifyDataSetChanged()
        lm.scrollToPositionWithOffset(vm.textScrollPos.coerceAtMost(adapter.itemCount - 1).coerceAtLeast(0), vm.textScrollOffset)
        applyMode()
        updateStatus()
        host?.onDocumentReady()
    }

    private fun showError(msg: String) {
        MaterialAlertDialogBuilder(requireContext())
            .setMessage(msg)
            .setPositiveButton("확인") { _, _ -> }
            .show()
    }

    // ───────────────────────── 스타일 / 렌더 ─────────────────────────

    private fun styleTextView(tv: TextView, forPreview: Boolean) {
        val ctx = tv.context
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
        tv.setTextColor(textColor)
        tv.setLineSpacing(0f, 1.2f)
        val h = ctx.dp(14)
        tv.setPadding(h, 0, h, 0)
        tv.typeface = if (mono && !forPreview) Typeface.MONOSPACE else Typeface.DEFAULT
        tv.breakStrategy = Layout.BREAK_STRATEGY_SIMPLE // HIGH_QUALITY 보다 측정 비용이 훨씬 적음
        tv.hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
    }

    private fun rebuildStyle() {
        styleGen++
        val template = TextView(requireContext())
        styleTextView(template, mode == Mode.PREVIEW)
        params = TextViewCompat.getTextMetricsParams(template)
        renderGen++
        renderCache.evictAll()
    }

    private fun markwon(): Markwon {
        markwon?.let { return it }
        val ctx = requireContext()
        return Markwon.builder(ctx)
            .usePlugin(StrikethroughPlugin.create())
            .usePlugin(TablePlugin.create(ctx))
            .usePlugin(TaskListPlugin.create(ctx))
            .usePlugin(LinkifyPlugin.create())
            .textSetter { textView, markdown, bufferType, onComplete ->
                if (markdown is PrecomputedTextCompat) {
                    try { TextViewCompat.setPrecomputedText(textView, markdown) } catch (_: Exception) { textView.text = markdown }
                } else textView.setText(markdown, bufferType)
                onComplete.run()
            }
            .build().also { markwon = it }
    }

    private fun estimateHeight(pos: Int): Int {
        val bytes = vm.textDoc?.chunkBytes(pos) ?: 0
        val ppb = if (pxPerByte > 0) pxPerByte else textSizeSp * resources.displayMetrics.scaledDensity * 1.2f / 70f
        return (bytes * ppb).toInt().coerceIn(0, 200_000)
    }

    private fun learnHeight(tv: TextView, pos: Int) {
        tv.post {
            val bytes = vm.textDoc?.chunkBytes(pos) ?: return@post
            if (tv.height <= 0 || bytes < 2000) return@post
            val sample = tv.height.toFloat() / bytes
            heightSamples = (heightSamples + 1).coerceAtMost(30)
            pxPerByte = if (pxPerByte == 0f) sample else pxPerByte + (sample - pxPerByte) / heightSamples
        }
    }

    private fun requestRender(pos: Int) {
        val doc = vm.textDoc ?: return
        if (pos < 0 || pos >= doc.chunkCount) return
        if (renderCache.get(pos) != null) return
        if (jobs[pos]?.isActive == true) return
        val gen = renderGen
        val m = mode
        val p = params
        val hl = highlight?.takeIf { it.chunk == pos }
        val q = searchQuery
        val ic = !searchCase.isChecked
        val showHits = q.isNotEmpty() && (hl != null || searchBar.isShown)
        val md = if (m == Mode.PREVIEW && kind == TextKind.MARKDOWN) markwon() else null
        val job = viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(renderDispatcher) {
                val text = doc.getText(pos)
                var cs: CharSequence = md?.toMarkdown(text) ?: text
                ensureActive()
                if (showHits) cs = applyHighlights(cs, q, ic, if (md == null) hl else null)
                // 표(TableRowSpan)는 열 너비를 안 뒤에 높이를 다시 계산하므로 사전 측정하면 행 높이가 틀어진다
                val hasTable = md != null && cs is Spanned &&
                    (cs as Spanned).getSpans(0, cs.length, TableRowSpan::class.java).isNotEmpty()
                if (p != null && !hasTable && cs.length < 400_000) {
                    try { cs = PrecomputedTextCompat.create(cs, p) } catch (_: Exception) {}
                }
                cs
            }
            if (gen != renderGen) return@launch
            renderCache.put(pos, result)
            val h = recycler.findViewHolderForAdapterPosition(pos) as? TextHolder
            if (h != null && h.pos == pos) applyRendered(h, result)
        }
        jobs[pos] = job
        job.invokeOnCompletion { if (jobs[pos] === job) jobs.remove(pos) }
    }

    private fun applyHighlights(src: CharSequence, q: String, ic: Boolean, current: TextDocument.Match?): CharSequence {
        val sp: Spannable = if (src is Spannable) src else SpannableString(src)
        val s = sp.toString()
        var i = s.indexOf(q, 0, ic)
        var guard = 0
        while (i >= 0 && guard++ < 2000) {
            val isCur = current != null && current.start == i
            sp.setSpan(BackgroundColorSpan(if (isCur) hitCurColor else hitColor), i, i + q.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            i = s.indexOf(q, i + q.length, ic)
        }
        return sp
    }

    private fun applyRendered(h: TextHolder, cs: CharSequence) {
        val tv = h.tv
        if (mode == Mode.PREVIEW && kind == TextKind.MARKDOWN && cs is Spanned) {
            markwon().setParsedMarkdown(tv, cs)
        } else if (cs is PrecomputedTextCompat) {
            try { TextViewCompat.setPrecomputedText(tv, cs) } catch (_: Exception) { tv.text = cs }
        } else tv.text = cs
        tv.minHeight = 0
        learnHeight(tv, h.pos)
        val pr = pendingReveal
        if (pr != null && pr.first == h.pos) revealInView(tv, pr.first, pr.second)
    }

    private fun prefetch(dy: Int) {
        if (mode == Mode.EDIT || jobs.size > 8) return
        val first = lm.findFirstVisibleItemPosition()
        val last = lm.findLastVisibleItemPosition()
        if (first < 0) return
        if (dy >= 0) for (k in 1..3) requestRender(last + k) else for (k in 1..3) requestRender(first - k)
    }

    // ───────────────────────── 어댑터 ─────────────────────────

    private inner class TextHolder(val tv: TextView) : RecyclerView.ViewHolder(tv) {
        var pos = -1
        var style = -1
    }

    private inner class EditHolder(val et: EditText) : RecyclerView.ViewHolder(et), TextWatcher {
        var pos = -1
        var style = -1
        private var removed = ""

        init { et.addTextChangedListener(this) }

        override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {
            if (pos >= 0 && !applyingHistory) removed = s.subSequence(start, start + count).toString()
        }

        override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {
            val p = pos
            if (p < 0) return
            val doc = vm.textDoc ?: return
            if (!applyingHistory) vm.history.record(p, start, removed, s.subSequence(start, start + count).toString())
            doc.setText(p, s.toString())
            renderCache.remove(p)
            onDirtyChanged()
        }

        override fun afterTextChanged(s: Editable) {}
    }

    private inner class ChunkAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = vm.textDoc?.chunkCount ?: 0
        override fun getItemViewType(position: Int) = mode.ordinal

        @SuppressLint("ClickableViewAccessibility")
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val ctx = parent.context
            val lp = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            return if (viewType == Mode.EDIT.ordinal) {
                val et = EditText(ctx).apply {
                    layoutParams = lp
                    background = null
                    gravity = android.view.Gravity.TOP or android.view.Gravity.START
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
                    setHorizontallyScrolling(false)
                    isVerticalScrollBarEnabled = false
                    minHeight = ctx.dp(24)
                    importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                }
                EditHolder(et)
            } else {
                val tv = TextView(ctx).apply {
                    layoutParams = lp
                    setTextIsSelectable(true)
                    if (viewType == Mode.PREVIEW.ordinal) movementMethod = LinkMovementMethod.getInstance()
                }
                TextHolder(tv)
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val doc = vm.textDoc ?: return
            when (holder) {
                is TextHolder -> {
                    if (holder.style != styleGen) { styleTextView(holder.tv, mode == Mode.PREVIEW); holder.style = styleGen }
                    holder.pos = position
                    val cached = renderCache.get(position)
                    if (cached != null) applyRendered(holder, cached)
                    else {
                        holder.tv.text = ""
                        holder.tv.minHeight = estimateHeight(position)
                        requestRender(position)
                    }
                }
                is EditHolder -> {
                    if (holder.style != styleGen) { styleTextView(holder.et, false); holder.style = styleGen }
                    holder.pos = -1
                    holder.et.setText(doc.getText(position))
                    holder.pos = position
                    val hl = highlight
                    if (hl != null && hl.chunk == position && hl.end <= holder.et.length()) holder.et.setSelection(hl.start, hl.end)
                    val pr = pendingReveal
                    if (pr != null && pr.first == position) holder.et.post { revealInView(holder.et, position, pr.second) }
                }
            }
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            when (holder) {
                is TextHolder -> { holder.pos = -1 }
                is EditHolder -> { holder.pos = -1 }
            }
        }

        override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
            // RecyclerView 재사용 후 텍스트 선택이 동작하지 않는 플랫폼 버그 우회
            if (holder is TextHolder) { holder.tv.isEnabled = false; holder.tv.isEnabled = true }
        }
    }

    // ───────────────────────── 모드 ─────────────────────────

    private fun setMode(m: Mode) {
        if (m == mode) return
        rememberScroll()
        if (mode == Mode.EDIT) hideKeyboard()
        mode = m
        applyMode()
    }

    private fun applyMode() {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        rebuildStyle()
        val htmlPreview = mode == Mode.PREVIEW && kind == TextKind.HTML
        webContainer.visible(htmlPreview)
        recycler.visible(!htmlPreview)
        scroller.visible(!htmlPreview)
        if (htmlPreview) loadHtmlPreview()
        else {
            adapter.notifyDataSetChanged()
            lm.scrollToPositionWithOffset(vm.textScrollPos, vm.textScrollOffset)
        }
        replaceRow.visible(mode == Mode.EDIT && searchBar.isShown)
        requireActivity().invalidateMenu()
        updateStatus()
    }

    // ───────────────────────── HTML 미리보기 ─────────────────────────

    @SuppressLint("SetJavaScriptEnabled")
    private fun loadHtmlPreview() {
        val w = web ?: WebView(requireContext()).also { wv ->
            web = wv
            webContainer.addView(wv, FrameLayout.LayoutParams(-1, -1))
            wv.settings.apply {
                allowFileAccess = false
                allowContentAccess = false
                builtInZoomControls = true
                displayZoomControls = false
                useWideViewPort = true
                loadWithOverviewMode = true
                domStorageEnabled = false
            }
            wv.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    val u = request.url
                    // 문서 미리보기는 오프라인: 외부 리소스(이미지·스크립트·추적기 등) 요청 차단
                    if (u.host != "doc.local") return WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), "".byteInputStream())
                    if (u.path == "/index.html") {
                        val doc = vm.textDoc ?: return null
                        val pin = PipedInputStream(1 shl 16)
                        val pout = PipedOutputStream(pin)
                        thread(name = "html-pipe") {
                            try { pout.use { doc.writeTo(it) } } catch (_: IOException) {}
                        }
                        return WebResourceResponse("text/html", doc.charset.name(), pin)
                    }
                    return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), "".byteInputStream())
                }

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    if (request.url.host == "doc.local") return false
                    try { startActivity(Intent(Intent.ACTION_VIEW, request.url)) } catch (_: Exception) {}
                    return true
                }
            }
        }
        w.settings.javaScriptEnabled = requireContext().prefs().getBoolean("html_js", false)
        w.loadUrl("https://doc.local/index.html")
    }

    // ───────────────────────── 검색 / 바꾸기 ─────────────────────────

    private fun setupSearch(v: View) {
        searchInput.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_SEARCH) { runSearch(true); true } else false
        }
        v.findViewById<ImageButton>(R.id.searchNext).setOnClickListener { runSearch(true) }
        v.findViewById<ImageButton>(R.id.searchPrev).setOnClickListener { runSearch(false) }
        v.findViewById<ImageButton>(R.id.searchClose).setOnClickListener { closeSearch() }
        v.findViewById<Button>(R.id.replaceOne).setOnClickListener { replaceCurrent() }
        v.findViewById<Button>(R.id.replaceAll).setOnClickListener { confirmReplaceAll() }
    }

    private fun openSearch(replace: Boolean) {
        searchBar.visible(true)
        replaceRow.visible(replace || mode == Mode.EDIT)
        searchInput.requestFocus()
        val imm = requireContext().getSystemService(InputMethodManager::class.java)
        imm.showSoftInput(searchInput, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun closeSearch() {
        searchJob?.cancel()
        searchBar.visible(false)
        val old = highlight
        highlight = null
        searchQuery = ""
        searchStatus.text = ""
        hideKeyboard()
        if (old != null) refreshChunk(old.chunk)
        invalidateRendered()
    }

    private fun invalidateRendered() {
        renderGen++
        renderCache.evictAll()
        if (mode != Mode.EDIT) adapter.notifyItemRangeChanged(0, adapter.itemCount)
    }

    private fun refreshChunk(c: Int) {
        renderCache.remove(c)
        if (c in 0 until adapter.itemCount) adapter.notifyItemChanged(c)
    }

    private fun runSearch(forward: Boolean) {
        val doc = vm.textDoc ?: return
        val q = searchInput.text.toString()
        if (q.isEmpty()) return
        if (mode == Mode.PREVIEW && kind == TextKind.HTML) setMode(Mode.VIEW)
        val ic = !searchCase.isChecked
        val queryChanged = q != searchQuery
        searchQuery = q
        // 시작 위치: 현재 하이라이트 / 편집 커서 / 화면 첫 청크
        var fromChunk: Int
        var fromOff: Int
        val hl = highlight
        val focused = recycler.focusedChild?.let { recycler.getChildViewHolder(it) } as? EditHolder
        when {
            hl != null && !queryChanged -> { fromChunk = hl.chunk; fromOff = if (forward) hl.end else hl.start }
            focused != null && focused.pos >= 0 -> { fromChunk = focused.pos; fromOff = focused.et.selectionEnd }
            else -> { fromChunk = lm.findFirstVisibleItemPosition().coerceAtLeast(0); fromOff = if (forward) 0 else Int.MAX_VALUE / 2 }
        }
        if (!forward && fromOff == Int.MAX_VALUE / 2) fromOff = doc.getText(fromChunk).length
        searchJob?.cancel()
        searchStatus.text = "검색 중…"
        searchJob = viewLifecycleOwner.lifecycleScope.launch {
            val job = coroutineContext[Job]
            val m = withContext(Dispatchers.Default) {
                doc.find(q, fromChunk, fromOff, forward, ic) { job?.isActive == true }
            }
            if (!isActive) return@launch
            if (m == null) {
                searchStatus.text = "찾을 수 없습니다"
                return@launch
            }
            val old = highlight
            highlight = m
            val text = doc.getText(m.chunk)
            val line = doc.firstLineOf(m.chunk) + TextDocument.countNl(text.substring(0, m.start)) + 1
            searchStatus.text = "줄 ${"%,d".format(line)}"
            if (queryChanged) invalidateRendered() else {
                if (old != null) refreshChunk(old.chunk)
                refreshChunk(m.chunk)
            }
            revealChunk(m.chunk, m.start)
        }
    }

    /** 청크로 스크롤한 뒤, 렌더가 끝나면 해당 문자 위치가 화면 1/3 지점에 오도록 보정 */
    private fun revealChunk(chunk: Int, offset: Int, atTop: Boolean = false, fraction: Float = -1f) {
        revealAtTop = atTop
        revealFraction = fraction
        pendingReveal = chunk to offset
        // 다른 청크의 TextView 가 포커스를 쥐고 있으면 대화상자가 닫힐 때 RecyclerView 가
        // 그 항목으로 되돌아 스크롤해 버리므로 먼저 포커스를 놓는다
        recycler.findFocus()?.takeIf { it !== searchInput && it !== replaceInput }?.clearFocus()
        lm.scrollToPositionWithOffset(chunk, 0)
        recycler.post {
            val h = recycler.findViewHolderForAdapterPosition(chunk)
            val tv = when (h) {
                is TextHolder -> h.tv.takeIf { it.text.isNotEmpty() }
                is EditHolder -> h.et
                else -> null
            }
            if (tv != null) revealInView(tv, chunk, offset)
        }
    }

    private fun revealInView(tv: TextView, chunk: Int, offset: Int, afterLayout: Boolean = false) {
        if (pendingReveal?.first != chunk) return
        val layout = tv.layout
        // 텍스트가 막 바뀐 직후엔 항목 높이가 아직 추정치(자리 표시)라 스크롤 양이 틀어진다.
        // 레이아웃이 끝난 뒤(레이아웃 중에는 scrollBy 가 무시되므로 post) 다시 계산한다.
        if (layout == null || (!afterLayout && (tv.isLayoutRequested || !tv.isLaidOut))) {
            tv.doOnLayout { tv.post { revealInView(tv, chunk, offset, afterLayout = true) } }
            return
        }
        pendingReveal = null
        val atTop = revealAtTop
        val o = (if (revealFraction >= 0f) (revealFraction * tv.text.length).toInt() else offset).coerceIn(0, tv.text.length)
        revealAtTop = false; revealFraction = -1f
        val y = layout.getLineTop(layout.getLineForOffset(o)) + tv.top + tv.paddingTop
        recycler.scrollBy(0, if (atTop) y else y - recycler.height / 3)
        if (tv is EditText && mode == Mode.EDIT && !atTop) {
            val hl = highlight
            if (hl != null && hl.chunk == chunk && hl.end <= tv.length()) tv.setSelection(hl.start, hl.end) else tv.setSelection(o)
            tv.requestFocus()
        }
    }

    private fun replaceCurrent() {
        val doc = vm.textDoc ?: return
        if (mode != Mode.EDIT) setMode(Mode.EDIT)
        val hl = highlight ?: return runSearch(true)
        val q = searchQuery
        val text = doc.getText(hl.chunk)
        if (hl.end > text.length || !text.regionMatches(hl.start, q, 0, q.length, !searchCase.isChecked)) return runSearch(true)
        val rep = replaceInput.text.toString()
        val h = recycler.findViewHolderForAdapterPosition(hl.chunk) as? EditHolder
        if (h != null && h.pos == hl.chunk) {
            h.et.text.replace(hl.start, hl.end, rep)
        } else {
            vm.history.record(hl.chunk, hl.start, text.substring(hl.start, hl.end), rep)
            doc.setText(hl.chunk, text.replaceRange(hl.start, hl.end, rep))
            refreshChunk(hl.chunk)
            onDirtyChanged()
        }
        highlight = TextDocument.Match(hl.chunk, hl.start, hl.start + rep.length)
        runSearch(true)
    }

    private fun confirmReplaceAll() {
        val q = searchInput.text.toString()
        if (q.isEmpty()) return
        val rep = replaceInput.text.toString()
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("모두 바꾸기")
            .setMessage("문서 전체에서 \"$q\" 을(를) \"$rep\" (으)로 바꿉니다.\n바꾼 뒤에는 되돌리기 기록이 초기화됩니다.")
            .setPositiveButton("바꾸기") { _, _ -> replaceAll(q, rep) }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun replaceAll(q: String, rep: String) {
        val doc = vm.textDoc ?: return
        rememberScroll()
        val dlg = ProgressDialogHandle(requireActivity(), "바꾸는 중…")
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val (count, map) = withContext(Dispatchers.IO) {
                    doc.replaceAll(q, rep, !searchCase.isChecked) { p ->
                        activity?.runOnUiThread { dlg.update("바꾸는 중… ${(p * 100).toInt()}%") }
                    }
                }
                dlg.dismiss()
                if (count == 0) { requireContext().toast("일치하는 항목이 없습니다"); return@launch }
                afterStructureChange(map)
                requireContext().toast("${"%,d".format(count)}개를 바꿨습니다")
            } catch (e: Exception) {
                dlg.dismiss()
                showError("바꾸기 실패: ${e.message}")
            }
        }
    }

    private fun afterStructureChange(map: IntArray) {
        vm.history.clear()
        highlight = null
        val newPos = map.getOrElse(vm.textScrollPos) { 0 }
        vm.textScrollPos = newPos
        renderGen++
        renderCache.evictAll()
        adapter.notifyDataSetChanged()
        lm.scrollToPositionWithOffset(newPos, vm.textScrollOffset)
        onDirtyChanged()
        if (mode == Mode.PREVIEW && kind == TextKind.HTML) loadHtmlPreview()
    }

    // ───────────────────────── 되돌리기 ─────────────────────────

    private fun applyHistory(undo: Boolean) {
        val doc = vm.textDoc ?: return
        val op = (if (undo) vm.history.popUndo() else vm.history.popRedo()) ?: return
        val oldPart = if (undo) op.inserted else op.removed
        val newPart = if (undo) op.removed else op.inserted
        val text = doc.getText(op.chunk)
        val s = op.start
        val e = s + oldPart.length
        if (e > text.length) return
        applyingHistory = true
        try {
            val h = recycler.findViewHolderForAdapterPosition(op.chunk) as? EditHolder
            if (h != null && h.pos == op.chunk) {
                h.et.text.replace(s, e, newPart)
                h.et.setSelection((s + newPart.length).coerceAtMost(h.et.length()))
                h.et.requestFocus()
            } else {
                doc.setText(op.chunk, text.replaceRange(s, e, newPart))
                refreshChunk(op.chunk)
                revealChunk(op.chunk, s)
            }
        } finally {
            applyingHistory = false
        }
        onDirtyChanged()
    }

    // ───────────────────────── 저장 ─────────────────────────

    private fun onDirtyChanged() {
        val dirty = vm.textDoc?.isDirty == true
        if (backCallback.isEnabled != dirty) {
            backCallback.isEnabled = dirty
            requireActivity().invalidateMenu()
            updateStatus()
        }
    }

    private fun save(after: (() -> Unit)? = null) {
        val doc = vm.textDoc ?: return
        val src = vm.source ?: return
        doSave(doc, src, after)
    }

    private fun doSave(doc: TextDocument, target: DocSource, after: (() -> Unit)?) {
        rememberScroll()
        val dlg = ProgressDialogHandle(requireActivity(), "저장 중…")
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val map = withContext(Dispatchers.IO) {
                    doc.save({ target.openOutput() }) { p ->
                        activity?.runOnUiThread { dlg.update("저장 중… ${(p * 100).toInt()}%") }
                    }
                }
                dlg.dismiss()
                if (target !== vm.source) {
                    vm.source = target
                    host?.onSourceChanged(target)
                }
                afterStructureChange(map)
                requireContext().toast("저장했습니다")
                after?.invoke()
            } catch (e: Exception) {
                dlg.dismiss()
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle("저장 실패")
                    .setMessage("${e.message ?: e.javaClass.simpleName}\n\n다른 이름으로 저장해 보세요.")
                    .setPositiveButton("다른 이름으로 저장") { _, _ -> launchSaveAs() }
                    .setNegativeButton("닫기", null)
                    .show()
            }
        }
    }

    private fun launchSaveAs() {
        val name = vm.source?.name ?: "문서.txt"
        try { saveAsLauncher.launch(name) } catch (_: Exception) { requireContext().toast("파일 선택기를 열 수 없습니다") }
    }

    private fun saveAs(uri: Uri) {
        val doc = vm.textDoc ?: return
        try {
            requireContext().contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: Exception) {}
        val target = DocSource(requireContext(), uri)
        doSave(doc, target) { RecentFiles.add(requireContext(), target, vm.type) }
    }

    private fun confirmDiscard(onDiscard: () -> Unit) {
        if (vm.textDoc?.isDirty != true) { onDiscard(); return }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("저장하지 않은 변경 사항")
            .setMessage("변경 내용을 저장할까요?")
            .setPositiveButton("저장") { _, _ -> save(onDiscard) }
            .setNegativeButton("저장 안 함") { _, _ -> onDiscard() }
            .setNeutralButton("취소", null)
            .show()
    }

    // ───────────────────────── 기타 ─────────────────────────

    private fun hideKeyboard() {
        val v = view ?: return
        requireContext().getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(v.windowToken, 0)
    }

    private fun updateStatus() {
        val doc = vm.textDoc ?: return
        val parts = mutableListOf(doc.charset.displayName(), formatSize(doc.totalBytes))
        if (doc.isDirty) parts.add("수정됨")
        if (mode == Mode.EDIT) parts.add("편집")
        host?.setSubtitle(parts.joinToString(" · "))
    }

    private fun showGoto() {
        val doc = vm.textDoc ?: return
        val total = doc.totalLines()
        val input = EditText(requireContext()).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "1 ~ ${"%,d".format(total)}"
        }
        val box = LinearLayout(requireContext()).apply {
            setPadding(context.dp(24), context.dp(8), context.dp(24), 0)
            addView(input, LinearLayout.LayoutParams(-1, -2))
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("줄로 이동")
            .setView(box)
            .setPositiveButton("이동") { _, _ ->
                val line = (input.text.toString().toIntOrNull() ?: return@setPositiveButton).coerceIn(1, total) - 1
                goToLine(line, atTop = false)
            }
            .setNegativeButton("취소", null)
            .show()
    }

    /** 0 기반 줄 번호로 이동 */
    private fun goToLine(line0: Int, atTop: Boolean) {
        val doc = vm.textDoc ?: return
        val line = line0.coerceIn(0, doc.totalLines() - 1)
        if (mode == Mode.PREVIEW && kind == TextKind.HTML) setMode(Mode.VIEW)
        val c = doc.chunkOfLine(line)
        val k = line - doc.firstLineOf(c)
        if (mode == Mode.PREVIEW) {
            // 렌더된 마크다운은 원문과 글자 위치가 다르므로 청크 내 줄 비율로 근사
            val lines = (doc.firstLineOf(c + 1) - doc.firstLineOf(c)).coerceAtLeast(1)
            revealChunk(c, 0, atTop, (k.toFloat() / lines).coerceIn(0f, 1f))
            return
        }
        val text = doc.getText(c)
        var off = 0
        var n = k
        while (n > 0 && off >= 0) { off = text.indexOf('\n', off).let { if (it < 0) -1 else it + 1 }; n-- }
        revealChunk(c, off.coerceAtLeast(0), atTop)
    }

    // ───────────────────────── 책갈피 ─────────────────────────

    override fun currentMark(): Bookmarks.Mark? {
        val doc = vm.textDoc ?: return null
        if (!this::lm.isInitialized || web?.isShown == true) return null // HTML 미리보기에서는 줄 위치를 알 수 없음
        val first = lm.findFirstVisibleItemPosition()
        if (first < 0) return null
        val tv: TextView? = when (val h = recycler.findViewHolderForAdapterPosition(first)) {
            is TextHolder -> h.tv
            is EditHolder -> h.et
            else -> null
        }
        var inChunk = 0
        val layout = tv?.layout
        if (tv != null && layout != null && tv.text.isNotEmpty()) {
            val off = layout.getLineStart(layout.getLineForVertical((-tv.top - tv.paddingTop).coerceAtLeast(0)))
            inChunk = if (mode == Mode.PREVIEW) {
                val lines = doc.firstLineOf(first + 1) - doc.firstLineOf(first)
                (off.toDouble() / tv.text.length * lines).toInt()
            } else TextDocument.countNl(tv.text.subSequence(0, off).toString())
        }
        val line = doc.firstLineOf(first) + inChunk
        val total = doc.totalLines()
        return Bookmarks.Mark(line.toDouble(), "줄 ${"%,d".format(line + 1)} / ${"%,d".format(total)}", System.currentTimeMillis())
    }

    override fun goToMark(mark: Bookmarks.Mark) = goToLine(mark.pos.toInt(), atTop = true)

    private fun chooseEncoding() {
        val doc = vm.textDoc ?: return
        val names = TextDocument.choices.map { it.first }.toTypedArray()
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("인코딩 (현재: ${doc.charset.displayName()})")
            .setItems(names) { _, which ->
                val cs = TextDocument.choices[which].second()
                confirmDiscard {
                    vm.textScrollPos = 0; vm.textScrollOffset = 0
                    load(cs)
                }
            }
            .show()
    }

    private fun showInfo() {
        val doc = vm.textDoc ?: return
        val src = vm.source
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(src?.name ?: "문서 정보")
            .setMessage(
                "크기: ${formatSize(doc.totalBytes)}\n" +
                    "인코딩: ${doc.charset.displayName()}${if (doc.bom.isNotEmpty()) " (BOM)" else ""}\n" +
                    "줄바꿈: ${if (doc.crlf) "CRLF (Windows)" else "LF"}\n" +
                    "줄 수: ${"%,d".format(doc.totalLines())}\n" +
                    "청크: ${"%,d".format(doc.chunkCount)}"
            )
            .setPositiveButton("확인", null)
            .show()
    }

    private fun changeFont(delta: Float) {
        textSizeSp = (textSizeSp + delta).coerceIn(10f, 32f)
        requireContext().prefs().edit().putFloat("text_size", textSizeSp).apply()
        rememberScroll()
        rebuildStyle()
        adapter.notifyDataSetChanged()
        lm.scrollToPositionWithOffset(vm.textScrollPos, vm.textScrollOffset)
    }

    // ───────────────────────── 메뉴 ─────────────────────────

    override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
        val doc = vm.textDoc
        val dirty = doc?.isDirty == true
        fun action(id: Int, title: String, icon: Int) =
            menu.add(0, id, id, title).setIcon(icon).setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)

        if (mode == Mode.EDIT) {
            action(M_UNDO, "되돌리기", R.drawable.ic_undo)
            action(M_REDO, "다시 실행", R.drawable.ic_redo)
            action(M_DONE, "보기", R.drawable.ic_preview)
        } else {
            action(M_EDIT, "편집", R.drawable.ic_edit)
        }
        action(M_SEARCH, "찾기", R.drawable.ic_search)
        if (dirty || mode == Mode.EDIT) action(M_SAVE, "저장", R.drawable.ic_save)

        if (kind != TextKind.PLAIN) {
            if (mode == Mode.PREVIEW) menu.add(0, M_SOURCE, 100, "소스 보기")
            else menu.add(0, M_PREVIEW, 100, "미리보기")
        }
        if (mode == Mode.EDIT) menu.add(0, M_REPLACE, 101, "찾아 바꾸기")
        menu.add(0, M_GOTO, 102, "줄로 이동")
        menu.add(0, M_SAVE_AS, 103, "다른 이름으로 저장")
        menu.add(0, M_ENCODING, 104, "인코딩 변경")
        menu.add(0, M_FONT_UP, 105, "글자 크게")
        menu.add(0, M_FONT_DOWN, 106, "글자 작게")
        menu.add(0, M_MONO, 107, "고정폭 글꼴").setCheckable(true).isChecked = mono
        if (kind == TextKind.HTML) {
            menu.add(0, M_JS, 108, "JavaScript 허용").setCheckable(true).isChecked =
                requireContext().prefs().getBoolean("html_js", false)
        }
        menu.add(0, M_INFO, 109, "문서 정보")
    }

    override fun onMenuItemSelected(item: MenuItem): Boolean {
        if (vm.textDoc == null) return false
        when (item.itemId) {
            M_EDIT -> setMode(Mode.EDIT)
            M_DONE -> setMode(if (kind == TextKind.PLAIN) Mode.VIEW else Mode.PREVIEW)
            M_UNDO -> applyHistory(true)
            M_REDO -> applyHistory(false)
            M_SAVE -> save()
            M_SEARCH -> openSearch(false)
            M_REPLACE -> openSearch(true)
            M_PREVIEW -> setMode(Mode.PREVIEW)
            M_SOURCE -> setMode(Mode.VIEW)
            M_GOTO -> showGoto()
            M_SAVE_AS -> launchSaveAs()
            M_ENCODING -> chooseEncoding()
            M_FONT_UP -> changeFont(1f)
            M_FONT_DOWN -> changeFont(-1f)
            M_MONO -> {
                mono = !mono
                requireContext().prefs().edit().putBoolean("mono", mono).apply()
                changeFont(0f)
                requireActivity().invalidateMenu()
            }
            M_JS -> {
                val p = requireContext().prefs()
                p.edit().putBoolean("html_js", !p.getBoolean("html_js", false)).apply()
                requireActivity().invalidateMenu()
                if (mode == Mode.PREVIEW && kind == TextKind.HTML) loadHtmlPreview()
            }
            M_INFO -> showInfo()
            else -> return false
        }
        return true
    }
}
