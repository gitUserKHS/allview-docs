package com.allview.docs

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.format.DateUtils
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.widget.AdapterView
import androidx.core.view.MenuProvider
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.allview.docs.io.DocSource
import com.allview.docs.pdf.PdfFragment
import com.allview.docs.text.TextEditorFragment
import com.allview.docs.text.TextKind
import com.allview.docs.ui.visible
import com.allview.docs.web.OfficeFragment
import com.allview.docs.ui.toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ViewerActivity : AppCompatActivity(), ViewerHost, MenuProvider {

    private val vm: DocViewModel by viewModels()
    private lateinit var toolbar: Toolbar
    private lateinit var root: View
    private var fullscreen = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_viewer)
        root = findViewById(R.id.root)
        toolbar = findViewById(R.id.toolbar)
        setSupportActionBar(toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, if (fullscreen) 0 else bars.top, bars.right, maxOf(if (fullscreen) 0 else bars.bottom, ime.bottom))
            insets
        }

        addMenuProvider(this, this)

        val uri: Uri = intent.data ?: run { finish(); return }
        val src = vm.source ?: DocSource(this, uri).also { vm.source = it }
        title = src.name
        toolbar.title = src.name

        if (savedInstanceState == null && supportFragmentManager.findFragmentById(R.id.content) == null) {
            var type = DocType.fromName(src.name, src.mime)
            lifecycleScope.launch {
                if (type == DocType.UNKNOWN || type == DocType.TEXT && src.name.indexOf('.') < 0) {
                    type = withContext(Dispatchers.IO) {
                        try { src.openByteSource().use { DocType.sniff(it) } } catch (_: Exception) { DocType.UNKNOWN }
                    }
                }
                if (type == DocType.UNKNOWN) {
                    MaterialAlertDialogBuilder(this@ViewerActivity)
                        .setTitle("알 수 없는 형식")
                        .setMessage("이 파일 형식을 인식하지 못했습니다. 텍스트로 열까요?")
                        .setPositiveButton("텍스트로 열기") { _, _ -> start(DocType.TEXT) }
                        .setNegativeButton("닫기") { _, _ -> finish() }
                        .setCancelable(false)
                        .show()
                } else start(type)
            }
        }
    }

    private fun start(type: DocType) {
        val src = vm.source ?: return
        vm.type = type
        RecentFiles.add(this, src, type)
        val edit = intent.getBooleanExtra("edit", false) || intent.action == Intent.ACTION_EDIT
        val f: Fragment = when {
            type == DocType.PDF -> PdfFragment()
            type.isOffice -> OfficeFragment()
            type == DocType.MARKDOWN -> TextEditorFragment.newInstance(TextKind.MARKDOWN, edit)
            type == DocType.HTML -> TextEditorFragment.newInstance(TextKind.HTML, edit)
            else -> TextEditorFragment.newInstance(TextKind.PLAIN, edit)
        }
        supportFragmentManager.beginTransaction().replace(R.id.content, f).commit()
    }

    // ───────────────────────── 책갈피 / 읽은 위치 ─────────────────────────

    private val target get() = supportFragmentManager.findFragmentById(R.id.content) as? BookmarkTarget

    override fun onPause() {
        super.onPause()
        saveLastPosition()
    }

    private fun saveLastPosition() {
        val src = vm.source ?: return
        if (!vm.positionRestored) return // 아직 복원 전이면 이전 기록을 덮어쓰지 않음
        val m = target?.currentMark() ?: return
        Bookmarks.setLast(this, src.uri, m)
    }

    override fun onDocumentReady() {
        if (vm.positionRestored) return
        vm.positionRestored = true
        val src = vm.source ?: return
        val last = Bookmarks.last(this, src.uri) ?: return
        if (last.pos <= 0.0) return
        val t = target ?: return
        t.goToMark(last)
        Snackbar.make(findViewById(R.id.content), "마지막으로 읽은 위치 · ${last.label}", Snackbar.LENGTH_LONG)
            .setAction("처음부터") { t.goToMark(Bookmarks.Mark(0.0, "", 0)) }
            .show()
    }

    override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
        menu.add(0, MENU_BOOKMARKS, 0, "책갈피").setIcon(R.drawable.ic_bookmark)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
    }

    override fun onMenuItemSelected(item: MenuItem): Boolean {
        if (item.itemId != MENU_BOOKMARKS) return false
        showBookmarks()
        return true
    }

    private fun showBookmarks() {
        val src = vm.source ?: return
        val t = target
        val marks = Bookmarks.get(this, src.uri).marks
        val b = MaterialAlertDialogBuilder(this)
            .setTitle("책갈피")
            .setPositiveButton("현재 위치 추가") { _, _ ->
                val m = t?.currentMark()
                if (m == null) toast("문서가 아직 준비되지 않았습니다")
                else { Bookmarks.add(this, src.uri, m); toast("책갈피 추가 · ${m.label}") }
            }
            .setNegativeButton("닫기", null)
        if (marks.isEmpty()) {
            b.setMessage("저장된 책갈피가 없습니다.\n'현재 위치 추가'를 눌러 지금 읽는 곳을 저장하세요.")
        } else {
            val labels = marks.map { "${it.label}\n${DateUtils.getRelativeTimeSpanString(it.time)}" }.toTypedArray()
            b.setItems(labels) { _, which -> t?.goToMark(marks[which]) }
        }
        val d = b.create()
        d.setOnShowListener {
            // 길게 누르면 삭제
            d.listView?.onItemLongClickListener = AdapterView.OnItemLongClickListener { _, _, pos, _ ->
                val m = marks[pos]
                MaterialAlertDialogBuilder(this)
                    .setMessage("'${m.label}' 책갈피를 삭제할까요?")
                    .setPositiveButton("삭제") { _, _ -> Bookmarks.remove(this, src.uri, m); d.dismiss(); showBookmarks() }
                    .setNegativeButton("취소", null)
                    .show()
                true
            }
        }
        d.show()
    }

    override fun setSubtitle(text: CharSequence?) {
        toolbar.subtitle = text
    }

    override fun onSourceChanged(source: DocSource) {
        title = source.name
        toolbar.title = source.name
    }

    override fun isFullscreen() = fullscreen

    override fun setFullscreen(on: Boolean) {
        fullscreen = on
        toolbar.visible(!on)
        val c = WindowCompat.getInsetsController(window, window.decorView)
        if (on) {
            c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            c.hide(WindowInsetsCompat.Type.systemBars())
        } else c.show(WindowInsetsCompat.Type.systemBars())
        ViewCompat.requestApplyInsets(root)
    }

    companion object {
        private const val MENU_BOOKMARKS = 900
    }
}
