package com.allview.docs.office

import android.content.Context
import com.allview.docs.DocType
import com.allview.docs.io.DocSource
import java.io.File

/**
 * 오피스/한글 문서를 HTML 로 변환하고 결과를 캐시한다.
 * 같은 파일(URI+크기+수정시각)을 다시 열면 변환 없이 즉시 표시.
 */
object OfficeConverter {
    private const val KEEP = 12

    fun cacheRoot(ctx: Context) = File(ctx.cacheDir, "office")

    fun convert(ctx: Context, src: DocSource, type: DocType): File {
        val root = cacheRoot(ctx)
        val dir = File(root, "${src.key}-${type.name.lowercase()}")
        val done = File(dir, ".done")
        if (done.exists() && File(dir, "index.html").exists()) {
            dir.setLastModified(System.currentTimeMillis())
            return dir
        }
        dir.deleteRecursively()
        dir.mkdirs()
        val index = File(dir, "index.html")
        try {
            HtmlWriter(index).use { w ->
                when (type) {
                    DocType.DOCX -> {
                        val x = extract(src, dir) { it.startsWith("word/") }
                        DocxConverter(x, w).convert()
                    }
                    DocType.PPTX -> {
                        val x = extract(src, dir) { it.startsWith("ppt/") && !it.startsWith("ppt/embeddings/") }
                        PptxConverter(x, w).convert()
                    }
                    DocType.HWPX -> {
                        val x = extract(src, dir) { it.startsWith("Contents/") || it.startsWith("BinData/") }
                        HwpxConverter(x, w).convert()
                    }
                    DocType.HWP -> src.openByteSource().use { HwpConverter(it, dir, w).convert() }
                    DocType.DOC -> src.openByteSource().use { DocConverter(it, w).convert() }
                    DocType.PPT -> src.openByteSource().use { PptConverter(it, w).convert() }
                    else -> throw IllegalArgumentException("변환할 수 없는 형식")
                }
            }
            // 원본 XML 은 더 이상 필요 없으니 지워서 캐시 용량 절약 (이미지만 남김)
            File(dir, "x").walkBottomUp().forEach { f ->
                if (f.isFile && (f.name.endsWith(".xml") || f.name.endsWith(".rels") || f.name.endsWith(".hpf"))) f.delete()
            }
            done.createNewFile()
        } catch (e: Throwable) {
            dir.deleteRecursively()
            throw e
        }
        trim(root)
        return dir
    }

    private fun extract(src: DocSource, dir: File, accept: (String) -> Boolean): File {
        val x = File(dir, "x").apply { mkdirs() }
        val names = src.openInput().use { ZipExtract.extractStream(it, x, accept) }
        if (names == null) {
            // 데이터 디스크립터가 붙은 STORED 항목 등 → 임의 접근 방식으로 재시도
            x.deleteRecursively(); x.mkdirs()
            ZipExtract.extractFile(src.copyToCache(), x, accept)
        }
        return x
    }

    /** 오래된 변환 결과 정리 (최근 KEEP 개만 유지) */
    private fun trim(root: File) {
        val dirs = root.listFiles { f -> f.isDirectory }?.sortedByDescending { it.lastModified() } ?: return
        dirs.drop(KEEP).forEach { it.deleteRecursively() }
    }
}
