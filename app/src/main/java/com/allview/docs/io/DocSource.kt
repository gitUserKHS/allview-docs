package com.allview.docs.io

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/** SAF(content://) / file:// URI 를 감싸 이름·크기 조회, 임의 접근 열기, 쓰기를 담당. */
class DocSource(context: Context, val uri: Uri) {
    private val app = context.applicationContext
    private val cr = app.contentResolver

    var name: String = "document"; private set
    var size: Long = -1; private set
    var lastModified: Long = 0; private set
    val mime: String? = try { cr.getType(uri) } catch (_: Exception) { null }

    init {
        if (uri.scheme == "file") {
            val f = File(uri.path ?: "")
            name = f.name; size = f.length(); lastModified = f.lastModified()
        } else {
            try {
                cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        c.getString(0)?.let { name = it }
                        if (!c.isNull(1)) size = c.getLong(1)
                    }
                }
            } catch (_: Exception) {}
            try {
                cr.query(uri, arrayOf(DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)?.use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) lastModified = c.getLong(0)
                }
            } catch (_: Exception) {}
            if (name == "document") uri.lastPathSegment?.substringAfterLast('/')?.let { if (it.isNotBlank()) name = it }
        }
    }

    /** 변환 결과 캐시 키: URI + 크기 + 수정시각 */
    val key: String by lazy {
        val md = MessageDigest.getInstance("SHA-1")
        md.update("$uri|$size|$lastModified".toByteArray())
        md.digest().joinToString("") { "%02x".format(it) }.take(24)
    }

    fun openInput(): InputStream = cr.openInputStream(uri) ?: throw FileNotFoundException(uri.toString())

    /** 탐색 가능한(seekable) 파일 디스크립터. 파이프 형태 제공자면 캐시에 복사 후 연다. */
    fun openSeekable(): ParcelFileDescriptor {
        val pfd = cr.openFileDescriptor(uri, "r") ?: throw FileNotFoundException(uri.toString())
        if (pfd.statSize >= 0) return pfd
        pfd.close()
        return ParcelFileDescriptor.open(copyToCache(), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    fun openByteSource(): ByteSource = ChannelSource.of(openSeekable())

    fun copyToCache(): File {
        val dir = File(app.cacheDir, "imported").apply { mkdirs() }
        val f = File(dir, key)
        if (f.exists() && (size < 0 || f.length() == size)) return f
        val tmp = File(dir, "$key.part")
        openInput().use { input -> tmp.outputStream().use { input.copyTo(it, 1 shl 16) } }
        tmp.renameTo(f)
        return f
    }

    /** 덮어쓰기용 출력 스트림. 일부 제공자는 "wt" 를 지원하지 않으므로 순차 시도. */
    fun openOutput(): OutputStream {
        for (mode in arrayOf("wt", "rwt", "w")) {
            try {
                val os = cr.openOutputStream(uri, mode)
                if (os != null) return os
            } catch (_: Exception) {}
        }
        throw FileNotFoundException("쓰기 권한이 없습니다")
    }
}
