package com.allview.docs.update

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import androidx.lifecycle.lifecycleScope
import com.allview.docs.BuildConfig
import com.allview.docs.ui.ProgressDialogHandle
import com.allview.docs.ui.formatSize
import com.allview.docs.ui.prefs
import com.allview.docs.ui.toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * GitHub Releases 기반 자동 업데이트.
 *  1) releases/latest API 로 최신 태그(vX.Y.Z)와 APK 첨부 파일을 확인
 *  2) 현재 버전보다 높으면 안내 → APK 를 앱 캐시에 내려받음
 *  3) 패키지명·버전·서명을 확인한 뒤 시스템 설치 화면을 띄움 (설치는 항상 사용자가 확인)
 */
object Updater {
    private const val REPO = "gitUserKHS/allview-docs"
    private const val API = "https://api.github.com/repos/$REPO/releases/latest"
    const val RELEASES_PAGE = "https://github.com/$REPO/releases/latest"
    private const val CHECK_INTERVAL = 12L * 3600 * 1000

    private const val KEY_AUTO = "upd_auto"
    private const val KEY_LAST = "upd_last"
    private const val KEY_SKIP = "upd_skip"

    data class Release(val version: String, val notes: String, val apkUrl: String, val apkName: String, val size: Long)

    /** 설치 권한을 허용하러 설정에 다녀온 뒤 이어서 설치할 APK */
    private var pendingApk: File? = null

    fun isAutoEnabled(ctx: Context) = ctx.prefs().getBoolean(KEY_AUTO, true)
    fun setAutoEnabled(ctx: Context, on: Boolean) = ctx.prefs().edit().putBoolean(KEY_AUTO, on).apply()

    /** 앱 시작 시: 자동 확인이 켜져 있고 마지막 확인 후 12시간이 지났으면 조용히 확인 */
    fun autoCheck(activity: AppCompatActivity) {
        val p = activity.prefs()
        if (!isAutoEnabled(activity)) return
        if (System.currentTimeMillis() - p.getLong(KEY_LAST, 0) < CHECK_INTERVAL) return
        check(activity, manual = false)
    }

    fun check(activity: AppCompatActivity, manual: Boolean) {
        activity.lifecycleScope.launch {
            val progress = if (manual) ProgressDialogHandle(activity, "업데이트 확인 중…") else null
            val r = try {
                withContext(Dispatchers.IO) { fetchLatest() }
            } catch (e: Exception) {
                progress?.dismiss()
                if (manual) activity.toast("업데이트를 확인할 수 없습니다 (${e.message ?: e.javaClass.simpleName})")
                return@launch
            }
            progress?.dismiss()
            activity.prefs().edit().putLong(KEY_LAST, System.currentTimeMillis()).apply()
            if (activity.isFinishing || activity.isDestroyed) return@launch
            when {
                r == null || !isNewer(r.version, BuildConfig.VERSION_NAME) ->
                    if (manual) activity.toast("최신 버전입니다 (v${BuildConfig.VERSION_NAME})")
                !manual && activity.prefs().getString(KEY_SKIP, null) == r.version -> Unit
                else -> offer(activity, r)
            }
        }
    }

    private fun offer(activity: AppCompatActivity, r: Release) {
        // 릴리스 노트(마크다운)를 대화상자용 일반 텍스트로
        val notes = r.notes.lines()
            .filter { it.isNotBlank() && !it.contains("Generated with") && !it.trimStart().startsWith("## ") }
            .joinToString("\n") { line ->
                line.replace("**", "").replace("`", "")
                    .replace(Regex("^###\\s*"), "\n")
                    .replace(Regex("^(\\s*)- "), "$1• ")
            }.trim().take(1200)
        MaterialAlertDialogBuilder(activity)
            .setTitle("새 버전 v${r.version}")
            .setMessage("현재 v${BuildConfig.VERSION_NAME} → v${r.version} (${formatSize(r.size)})\n\n$notes")
            .setPositiveButton("업데이트") { _, _ -> download(activity, r) }
            .setNegativeButton("나중에", null)
            .setNeutralButton("이 버전 건너뛰기") { _, _ -> activity.prefs().edit().putString(KEY_SKIP, r.version).apply() }
            .show()
    }

    // ───────────────────────── 확인 ─────────────────────────

    private fun fetchLatest(): Release? {
        val c = URL(API).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 10_000
            c.readTimeout = 20_000
            c.setRequestProperty("Accept", "application/vnd.github+json")
            c.setRequestProperty("User-Agent", "AllView-Android")
            when (c.responseCode) {
                200 -> Unit
                404 -> return null // 아직 릴리스 없음
                else -> throw IOException("HTTP ${c.responseCode}")
            }
            val o = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            if (o.optBoolean("draft") || o.optBoolean("prerelease")) return null
            val version = o.optString("tag_name").trim().removePrefix("v").removePrefix("V")
            val assets = o.optJSONArray("assets") ?: return null
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val name = a.optString("name")
                if (name.endsWith(".apk", true)) {
                    return Release(version, o.optString("body"), a.optString("browser_download_url"), name, a.optLong("size"))
                }
            }
            return null
        } finally {
            c.disconnect()
        }
    }

    /** "1.10.0" > "1.9.3" 같은 숫자 단위 비교 */
    fun isNewer(remote: String, local: String): Boolean {
        fun parts(v: String) = v.split('.', '-', '+').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val a = parts(remote)
        val b = parts(local)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    // ───────────────────────── 다운로드 / 설치 ─────────────────────────

    private fun updatesDir(ctx: Context) = File(ctx.cacheDir, "updates").apply { mkdirs() }

    private fun download(activity: AppCompatActivity, r: Release) {
        if (!r.apkUrl.startsWith("https://github.com/") && !r.apkUrl.startsWith("https://objects.githubusercontent.com/")) {
            activity.toast("알 수 없는 다운로드 주소입니다"); return
        }
        val progress = ProgressDialogHandle(activity, "내려받는 중… 0%")
        activity.lifecycleScope.launch {
            try {
                val apk = withContext(Dispatchers.IO) {
                    updatesDir(activity).listFiles()?.forEach { it.delete() } // 이전 파일 정리
                    val dst = File(updatesDir(activity), "AllView-${r.version}.apk")
                    fetchFile(r.apkUrl, dst, r.size) { pct -> activity.runOnUiThread { progress.update("내려받는 중… $pct%") } }
                    dst
                }
                progress.dismiss()
                verifyAndInstall(activity, apk)
            } catch (e: Exception) {
                progress.dismiss()
                activity.toast("다운로드 실패: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun fetchFile(url: String, dst: File, expected: Long, onProgress: (Int) -> Unit) {
        val part = File(dst.path + ".part")
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15_000
            c.readTimeout = 30_000
            c.instanceFollowRedirects = true
            c.setRequestProperty("User-Agent", "AllView-Android")
            if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
            val total = c.contentLengthLong.takeIf { it > 0 } ?: expected
            var done = 0L
            var lastPct = -1
            c.inputStream.use { input ->
                part.outputStream().use { out ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val pct = (done * 100 / total).toInt()
                            if (pct != lastPct) { lastPct = pct; onProgress(pct) }
                        }
                    }
                }
            }
            if (expected > 0 && done != expected) throw IOException("파일 크기가 맞지 않습니다")
            if (!part.renameTo(dst)) throw IOException("파일을 저장할 수 없습니다")
        } finally {
            c.disconnect()
            part.delete()
        }
    }

    private fun verifyAndInstall(activity: AppCompatActivity, apk: File) {
        val pm = activity.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        val info = pm.getPackageArchiveInfo(apk.path, flags)
        val mine = pm.getPackageInfo(activity.packageName, flags)
        when {
            info == null -> { activity.toast("내려받은 파일이 올바른 APK 가 아닙니다"); apk.delete(); return }
            info.packageName != activity.packageName -> { activity.toast("다른 앱의 APK 입니다"); apk.delete(); return }
            PackageInfoCompat.getLongVersionCode(info) <= PackageInfoCompat.getLongVersionCode(mine) -> {
                activity.toast("이미 같거나 더 높은 버전이 설치되어 있습니다"); apk.delete(); return
            }
            !sameSigner(info, mine) -> {
                MaterialAlertDialogBuilder(activity)
                    .setTitle("업데이트할 수 없음")
                    .setMessage("새 버전의 서명이 설치된 앱과 달라 덮어쓸 수 없습니다.\n기존 앱을 삭제한 뒤 릴리스 페이지에서 새로 설치하세요.")
                    .setPositiveButton("릴리스 페이지") { _, _ -> openReleasePage(activity) }
                    .setNegativeButton("닫기", null)
                    .show()
                apk.delete()
                return
            }
        }
        install(activity, apk)
    }

    @Suppress("DEPRECATION")
    private fun sameSigner(a: PackageInfo, b: PackageInfo): Boolean {
        if (Build.VERSION.SDK_INT >= 28) {
            val sa = a.signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet() ?: return true
            val sb = b.signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet() ?: return true
            return sa == sb
        }
        val sa = a.signatures?.map { it.toCharsString() }?.toSet() ?: return true
        val sb = b.signatures?.map { it.toCharsString() }?.toSet() ?: return true
        return sa == sb
    }

    private fun install(activity: Activity, apk: File) {
        if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
            pendingApk = apk
            MaterialAlertDialogBuilder(activity)
                .setTitle("설치 권한 필요")
                .setMessage("업데이트를 설치하려면 '이 출처의 앱 설치 허용'을 켜 주세요.\n허용한 뒤 돌아오면 설치가 이어서 진행됩니다.")
                .setPositiveButton("설정 열기") { _, _ ->
                    try {
                        activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}")))
                    } catch (_: Exception) { activity.toast("설정을 열 수 없습니다") }
                }
                .setNegativeButton("취소") { _, _ -> pendingApk = null }
                .show()
            return
        }
        pendingApk = null
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.updates", apk)
        val i = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        try { activity.startActivity(i) } catch (_: Exception) { activity.toast("설치 화면을 열 수 없습니다") }
    }

    /** 설정에서 설치 권한을 허용하고 돌아왔을 때 호출 */
    fun resumePendingInstall(activity: Activity) {
        val apk = pendingApk ?: return
        if (!apk.exists()) { pendingApk = null; return }
        if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) return
        install(activity, apk)
    }

    fun openReleasePage(activity: Activity) {
        try { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(RELEASES_PAGE))) } catch (_: Exception) {}
    }
}
