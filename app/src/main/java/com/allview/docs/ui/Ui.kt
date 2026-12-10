package com.allview.docs.ui

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
fun Context.toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
fun Context.prefs(): SharedPreferences = getSharedPreferences("allview", Context.MODE_PRIVATE)

fun formatSize(bytes: Long): String = when {
    bytes < 0 -> "?"
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
    else -> "%.2f GB".format(bytes / (1024.0 * 1024 * 1024))
}

/** 취소 불가 진행 대화상자 */
class ProgressDialogHandle(activity: Activity, title: String) {
    private val text = TextView(activity).apply { this.text = title; textSize = 15f }
    private val dialog: AlertDialog

    init {
        val pad = activity.dp(24)
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(ProgressBar(activity), LinearLayout.LayoutParams(activity.dp(36), activity.dp(36)))
            addView(text, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = activity.dp(16)
            })
        }
        dialog = MaterialAlertDialogBuilder(activity).setView(row).setCancelable(false).create()
        dialog.show()
    }

    fun update(msg: String) { text.text = msg }
    fun dismiss() { try { dialog.dismiss() } catch (_: Exception) {} }
}

fun View.visible(v: Boolean) { visibility = if (v) View.VISIBLE else View.GONE }

/**
 * 비밀번호 입력 대화상자. 비밀번호는 어디에도 저장하지 않는다.
 * [wrong] 이면 "틀렸습니다" 안내를 함께 표시.
 */
fun Context.askPassword(name: String, wrong: Boolean, onOk: (String) -> Unit, onCancel: () -> Unit) {
    val input = com.google.android.material.textfield.TextInputEditText(this).apply {
        inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        setSingleLine()
        imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
    }
    val layout = com.google.android.material.textfield.TextInputLayout(this).apply {
        hint = "비밀번호"
        endIconMode = com.google.android.material.textfield.TextInputLayout.END_ICON_PASSWORD_TOGGLE
        if (wrong) error = "비밀번호가 올바르지 않습니다"
        addView(input)
    }
    val box = LinearLayout(this).apply {
        setPadding(dp(24), dp(12), dp(24), 0)
        addView(layout, LinearLayout.LayoutParams(-1, -2))
    }
    var done = false
    val dialog = MaterialAlertDialogBuilder(this)
        .setTitle("암호로 보호된 문서")
        .setMessage("'$name' 을(를) 열려면 비밀번호를 입력하세요.")
        .setView(box)
        .setPositiveButton("열기") { _, _ -> done = true; onOk(input.text?.toString() ?: "") }
        .setNegativeButton("취소", null)
        .setOnDismissListener { if (!done) onCancel() }
        .create()
    input.setOnEditorActionListener { _, _, _ ->
        done = true; dialog.dismiss(); onOk(input.text?.toString() ?: ""); true
    }
    dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
    dialog.show()
    input.requestFocus()
}
