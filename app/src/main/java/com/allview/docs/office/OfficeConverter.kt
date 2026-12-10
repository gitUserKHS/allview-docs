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

    /** 변환 결과. [temporary] 면 암호 문서의 복호화 결과이므로 닫을 때 지워야 한다 (캐시하지 않음) */
    class Result(val dir: File, val temporary: Boolean)

    @Volatile private var swept = false

    /**
     * 이전 프로세스(강제 종료 등)에서 남은 복호화 결과 삭제.
     * 프로세스당 한 번, 이 프로세스가 임시 폴더를 만들기 전에만 실행하므로 열려 있는 문서는 건드리지 않는다.
     */
    @Synchronized
    fun sweepStaleTemp(ctx: Context) {
        if (swept) return
        swept = true
        cacheRoot(ctx).listFiles()?.forEach { if (it.name.startsWith(TMP_PREFIX)) it.deleteRecursively() }
    }

    fun convert(ctx: Context, src: DocSource, type: DocType, password: String?): Result {
        sweepStaleTemp(ctx)
        if (type == DocType.DOCX || type == DocType.PPTX || type == DocType.DOC || type == DocType.PPT) {
            encryptedPackage(ctx, src, password)?.let { return it }
        }
        return Result(convertCached(ctx, src, type), false)
    }

    /** 암호화된 OOXML 이면 복호화 후 변환, 아니면 null */
    private fun encryptedPackage(ctx: Context, src: DocSource, password: String?): Result? {
        val bs = src.openByteSource()
        bs.use {
            val head = ByteArray(8)
            if (bs.read(0, head, 0, 8) < 8 || CfbReader.le32(head, 0) != 0xE011CFD0.toInt()) return null
            val cfb = try { CfbReader(bs) } catch (_: Exception) { return null }
            if (!OfficeCrypto.isEncrypted(cfb)) return null
            if (password == null) throw PasswordRequiredException(wrong = false)
            val dir = File(cacheRoot(ctx), "$TMP_PREFIX${System.nanoTime()}").apply { mkdirs() }
            try {
                val zip = File(dir, "pkg.zip")
                OfficeCrypto.decrypt(cfb, password, zip)
                val real = java.util.zip.ZipFile(zip).use { z ->
                    when {
                        z.getEntry("word/document.xml") != null -> DocType.DOCX
                        z.getEntry("ppt/presentation.xml") != null -> DocType.PPTX
                        else -> throw java.io.IOException("Word·PowerPoint 외의 암호화 문서(엑셀 등)는 지원하지 않습니다")
                    }
                }
                val x = File(dir, "x").apply { mkdirs() }
                HtmlWriter(File(dir, "index.html")).use { w ->
                    if (real == DocType.DOCX) {
                        ZipExtract.extractFile(zip, x) { it.startsWith("word/") }
                        zip.delete()
                        DocxConverter(x, w).convert()
                    } else {
                        ZipExtract.extractFile(zip, x) { it.startsWith("ppt/") && !it.startsWith("ppt/embeddings/") }
                        zip.delete()
                        PptxConverter(x, w).convert()
                    }
                }
                deleteSources(dir)
                return Result(dir, true)
            } catch (e: Throwable) {
                dir.deleteRecursively()
                throw e
            }
        }
    }

    const val TMP_PREFIX = "tmp-"

    private fun deleteSources(dir: File) {
        File(dir, "x").walkBottomUp().forEach { f ->
            if (f.isFile && (f.name.endsWith(".xml") || f.name.endsWith(".rels") || f.name.endsWith(".hpf"))) f.delete()
        }
    }

    private fun convertCached(ctx: Context, src: DocSource, type: DocType): File {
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
            deleteSources(dir)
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
        val dirs = root.listFiles { f -> f.isDirectory && !f.name.startsWith(TMP_PREFIX) }?.sortedByDescending { it.lastModified() } ?: return
        dirs.drop(KEEP).forEach { it.deleteRecursively() }
    }
}
