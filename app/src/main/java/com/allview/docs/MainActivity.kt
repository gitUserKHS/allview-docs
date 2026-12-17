package com.allview.docs

import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.allview.docs.ui.dp
import com.allview.docs.update.Updater
import com.allview.docs.ui.formatSize
import com.allview.docs.ui.toast
import com.allview.docs.ui.visible
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var list: RecyclerView
    private lateinit var empty: View
    private var items: List<RecentFiles.Item> = emptyList()
    private var progress: Map<Uri, String> = emptyMap()

    private val openDoc = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) open(uri, persist = true, edit = false)
    }
    private val newTxt = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { it?.let { u -> open(u, true, edit = true) } }
    private val newMd = registerForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { it?.let { u -> open(u, true, edit = true) } }
    private val newHtml = registerForActivityResult(ActivityResultContracts.CreateDocument("text/html")) { it?.let { u -> open(u, true, edit = true) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }
        list = findViewById(R.id.recent)
        empty = findViewById(R.id.empty)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = Adapter()

        findViewById<View>(R.id.btnOpen).setOnClickListener {
            try { openDoc.launch(arrayOf("*/*")) } catch (_: Exception) { toast("파일 선택기를 열 수 없습니다") }
        }
        findViewById<View>(R.id.btnNew).setOnClickListener { newDocument() }
        findViewById<View>(R.id.btnClear).setOnClickListener {
            RecentFiles.clear(this); refresh()
        }
        cleanCaches()
        setupMenu()
        Updater.autoCheck(this)
    }

    private fun setupMenu() {
        val tb = findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.toolbar)
        val m = tb.menu
        m.add(0, 1, 1, "업데이트 확인")
        m.add(0, 2, 2, "자동 업데이트 확인").setCheckable(true).isChecked = Updater.isAutoEnabled(this)
        m.add(0, 3, 3, "앱 정보")
        tb.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> Updater.check(this, manual = true)
                2 -> { val on = !item.isChecked; item.isChecked = on; Updater.setAutoEnabled(this, on) }
                3 -> MaterialAlertDialogBuilder(this)
                    .setTitle(getString(R.string.app_name))
                    .setMessage("버전 ${BuildConfig.VERSION_NAME}\n\nPDF · 한글 · 워드 · 파워포인트 · 마크다운 · TXT · HTML 뷰어/에디터")
                    .setPositiveButton("확인", null)
                    .setNeutralButton("릴리스 페이지") { _, _ -> Updater.openReleasePage(this) }
                    .show()
                else -> return@setOnMenuItemClickListener false
            }
            true
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
        Updater.resumePendingInstall(this)
    }

    private fun refresh() {
        items = RecentFiles.list(this)
        progress = items.mapNotNull { i -> Bookmarks.last(this, i.uri)?.takeIf { it.pos > 0 }?.let { i.uri to it.label } }.toMap()
        @Suppress("NotifyDataSetChanged")
        list.adapter?.notifyDataSetChanged()
        empty.visible(items.isEmpty())
    }

    private fun newDocument() {
        val kinds = arrayOf("텍스트 (.txt)", "마크다운 (.md)", "HTML (.html)")
        MaterialAlertDialogBuilder(this)
            .setTitle("새 문서")
            .setItems(kinds) { _, which ->
                try {
                    when (which) {
                        0 -> newTxt.launch("새 문서.txt")
                        1 -> newMd.launch("새 문서.md")
                        else -> newHtml.launch("새 문서.html")
                    }
                } catch (_: Exception) { toast("파일 선택기를 열 수 없습니다") }
            }
            .show()
    }

    private fun open(uri: Uri, persist: Boolean, edit: Boolean) {
        if (persist) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            } catch (_: Exception) {
                try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            }
        }
        try {
            startActivity(Intent(this, ViewerActivity::class.java).apply {
                data = uri
                putExtra("edit", edit)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            })
        } catch (_: Exception) {
            // 파일이 이동·삭제됐거나 URI 권한이 취소된 최근 항목
            toast("파일을 열 수 없습니다. 목록에서 제거합니다")
            if (!persist) { RecentFiles.remove(this, uri); refresh() }
        }
    }

    /** 이전 실행에서 남은 임시 파일 정리 */
    private fun cleanCaches() {
        lifecycleScope.launch(Dispatchers.IO) {
            val cutoff = System.currentTimeMillis() - 24L * 3600 * 1000
            for (d in listOf("textwork", "imported")) {
                File(cacheDir, d).listFiles()?.forEach { if (it.lastModified() < cutoff) it.deleteRecursively() }
            }
            // 비정상 종료로 남은 암호 문서 복호화 결과
            com.allview.docs.office.OfficeConverter.sweepStaleTemp(this@MainActivity)
        }
    }

    private inner class Holder(v: View, val badge: TextView, val name: TextView, val sub: TextView) : RecyclerView.ViewHolder(v)

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val ctx = parent.context
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(ctx.dp(16), ctx.dp(10), ctx.dp(16), ctx.dp(10))
                layoutParams = RecyclerView.LayoutParams(-1, -2)
                val tv = android.util.TypedValue()
                ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
                setBackgroundResource(tv.resourceId)
            }
            val badge = TextView(ctx).apply {
                gravity = Gravity.CENTER
                setTextColor(0xFFFFFFFF.toInt())
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
            }
            row.addView(badge, LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(48)))
            val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(ctx.dp(14), 0, 0, 0) }
            val name = TextView(ctx).apply {
                textSize = 16f; maxLines = 2; setTextColor(ctx.getColor(R.color.text_main))
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            }
            val sub = TextView(ctx).apply { textSize = 12f; setTextColor(ctx.getColor(R.color.text_sub)) }
            col.addView(name); col.addView(sub)
            row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
            return Holder(row, badge, name, sub)
        }

        override fun onBindViewHolder(h: Holder, position: Int) {
            val it = items.getOrNull(position) ?: return
            h.badge.text = it.type.label
            h.badge.background = GradientDrawable().apply {
                cornerRadius = h.itemView.context.dp(10).toFloat()
                setColor(it.type.badgeColor)
            }
            h.name.text = it.name
            val read = progress[it.uri]
            h.sub.text = "${formatSize(it.size)} · ${DateUtils.getRelativeTimeSpanString(it.time)}" + (if (read != null) "\n읽은 위치: $read" else "")
            h.itemView.setOnClickListener { _ -> open(it.uri, persist = false, edit = false) }
            h.itemView.setOnLongClickListener { _ ->
                MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle(it.name)
                    .setItems(arrayOf("편집 모드로 열기", "목록에서 제거")) { _, w ->
                        if (w == 0) open(it.uri, persist = false, edit = true)
                        else { RecentFiles.remove(this@MainActivity, it.uri); refresh() }
                    }
                    .show()
                true
            }
        }
    }
}
