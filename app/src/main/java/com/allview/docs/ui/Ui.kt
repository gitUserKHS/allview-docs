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
