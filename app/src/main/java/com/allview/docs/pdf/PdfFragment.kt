package com.allview.docs.pdf

import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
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
import com.allview.docs.ui.askPassword
import com.allview.docs.ui.dp
import com.allview.docs.ui.prefs
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class PdfFragment : Fragment(), MenuProvider, BookmarkTarget {
    private val vm: DocViewModel by activityViewModels()
    private var pdfView: PdfView? = null
    private lateinit var progress: View

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        val root = FrameLayout(ctx)
        val pv = PdfView(ctx).apply {
            backgroundColorInt = ContextCompat.getColor(ctx, R.color.pdf_bg)
            nightMode = ctx.prefs().getBoolean("pdf_night", false)
        }
        root.addView(pv, FrameLayout.LayoutParams(-1, -1))
        progress = ProgressBar(ctx)
        root.addView(progress, FrameLayout.LayoutParams(ctx.dp(48), ctx.dp(48), Gravity.CENTER))
        pdfView = pv
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        requireActivity().addMenuProvider(this, viewLifecycleOwner, Lifecycle.State.RESUMED)
        val pv = pdfView!!
        pv.listener = object : PdfView.Listener {
            override fun onPageChanged(page: Int, count: Int) {
                vm.pdfPage = page
                (activity as? ViewerHost)?.setSubtitle("${page + 1} / $count 페이지")
            }

            override fun onTap() {
                val h = activity as? ViewerHost ?: return
                h.setFullscreen(!h.isFullscreen())
            }
        }
        val existing = vm.pdf
        if (existing != null) {
            progress.visibility = View.GONE
            pv.setEngine(existing, vm.pdfPage)
            (activity as? ViewerHost)?.onDocumentReady()
            return
        }
        openEngine(null)
    }

    private fun openEngine(password: String?) {
        val src = vm.source ?: return
        progress.visibility = View.VISIBLE
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val engine = withContext(Dispatchers.IO) { PdfEngine.open(src.openSeekable(), password) }
                vm.pdf = engine
                progress.visibility = View.GONE
                pdfView?.setEngine(engine, vm.pdfPage)
                (activity as? ViewerHost)?.onDocumentReady()
            } catch (e: PdfEngine.PasswordRequired) {
                progress.visibility = View.GONE
                requireContext().askPassword(src.name, e.wrong, onOk = { openEngine(it) },
                    onCancel = { showError("암호로 보호된 PDF 입니다.\n비밀번호를 입력해야 열 수 있습니다.") })
            } catch (e: PdfEngine.PasswordUnsupported) {
                progress.visibility = View.GONE
                showError(e.message ?: "")
            } catch (e: Exception) {
                progress.visibility = View.GONE
                showError("PDF 를 열 수 없습니다.\n${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    override fun onDestroyView() {
        pdfView?.let { vm.pdfPage = it.currentPage(); it.release() }
        pdfView = null
        super.onDestroyView()
    }

    override fun currentMark(): Bookmarks.Mark? {
        val pv = pdfView ?: return null
        if (pv.pageCount == 0) return null
        val p = pv.currentPage()
        return Bookmarks.Mark(p.toDouble(), "${p + 1} / ${pv.pageCount} 페이지", System.currentTimeMillis())
    }

    override fun goToMark(mark: Bookmarks.Mark) {
        val p = mark.pos.toInt()
        vm.pdfPage = p
        pdfView?.goToPage(p)
    }

    private fun showError(msg: String) {
        val tv = TextView(requireContext()).apply { text = msg; gravity = Gravity.CENTER; setPadding(48, 48, 48, 48) }
        (view as? FrameLayout)?.addView(tv, FrameLayout.LayoutParams(-1, -1))
    }

    private fun showGoto() {
        val pv = pdfView ?: return
        val n = pv.pageCount
        if (n == 0) return
        val input = EditText(requireContext()).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "1 ~ $n"
        }
        val box = LinearLayout(requireContext()).apply {
            setPadding(context.dp(24), context.dp(8), context.dp(24), 0)
            addView(input, LinearLayout.LayoutParams(-1, -2))
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("페이지로 이동")
            .setView(box)
            .setPositiveButton("이동") { _, _ ->
                input.text.toString().toIntOrNull()?.let { pv.goToPage(it - 1) }
            }
            .setNegativeButton("취소", null)
            .show()
    }

    override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
        menu.add(0, 1, 1, "페이지로 이동")
        menu.add(0, 2, 2, "처음으로")
        menu.add(0, 3, 3, "마지막으로")
        menu.add(0, 4, 4, "야간 모드").setCheckable(true).isChecked = pdfView?.nightMode == true
    }

    override fun onMenuItemSelected(item: MenuItem): Boolean {
        val pv = pdfView ?: return false
        when (item.itemId) {
            1 -> showGoto()
            2 -> pv.goToPage(0)
            3 -> pv.goToPage(pv.pageCount - 1)
            4 -> {
                pv.nightMode = !pv.nightMode
                requireContext().prefs().edit().putBoolean("pdf_night", pv.nightMode).apply()
                requireActivity().invalidateMenu()
            }
            else -> return false
        }
        return true
    }
}
