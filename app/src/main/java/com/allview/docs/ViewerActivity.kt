package com.allview.docs

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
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
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ViewerActivity : AppCompatActivity(), ViewerHost {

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
}
