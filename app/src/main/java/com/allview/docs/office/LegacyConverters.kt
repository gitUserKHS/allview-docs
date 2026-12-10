package com.allview.docs.office

import com.allview.docs.io.ByteSource
import com.allview.docs.office.CfbReader.Companion.le16
import com.allview.docs.office.CfbReader.Companion.le32
import java.io.IOException
import java.nio.charset.Charset

/**
 * Word 97-2003(.doc) → HTML. FIB → 조각 테이블(CLX/PlcPcd)을 따라 본문 텍스트를 순서대로 읽는다.
 * 문단/줄바꿈/페이지 나누기/표 셀 구분/필드 결과를 처리. (서식·그림은 생략)
 */
class DocConverter(private val src: ByteSource, private val out: HtmlWriter) {

    fun convert() {
        val cfb = CfbReader(src)
        val wdEntry = cfb.entry("WordDocument") ?: throw IOException("Word 문서가 아닙니다")
        val wd = cfb.randomReader(wdEntry)
        val wdSmall = if (wd == null) cfb.read(wdEntry) else null
        fun readWd(pos: Long, len: Int): ByteArray {
            val b = ByteArray(len)
            if (wd != null) wd.read(pos, b, 0, len) else if (wdSmall != null && pos < wdSmall.size) {
                System.arraycopy(wdSmall, pos.toInt(), b, 0, minOf(len, wdSmall.size - pos.toInt()))
            }
            return b
        }

        val fib = readWd(0, 1024)
        if (le16(fib, 0) != 0xA5EC) throw IOException("지원하지 않는 Word 형식입니다 (Word 6/95 이하)")
        val flags = le16(fib, 0x0A)
        if (flags and 0x0100 != 0) throw IOException("암호가 설정된 문서는 열 수 없습니다")
        val table = cfb.entry(if (flags and 0x0200 != 0) "1Table" else "0Table") ?: throw IOException("Table 스트림이 없습니다")
        val csw = le16(fib, 0x20)
        val lwStart = 0x22 + csw * 2 + 2
        val cslw = le16(fib, lwStart - 2)
        val ccpText = le32(fib, lwStart + 12)
        val blob = lwStart + cslw * 4 + 2
        val fcClx = le32(fib, blob + 33 * 8)
        val lcbClx = le32(fib, blob + 33 * 8 + 4)
        if (lcbClx <= 0) throw IOException("본문 정보를 찾을 수 없습니다")
        val tbl = cfb.read(table)
        if (fcClx < 0 || fcClx + lcbClx > tbl.size) throw IOException("손상된 문서입니다")
        var i = fcClx
        val clxEnd = fcClx + lcbClx
        while (i < clxEnd && tbl[i].toInt() == 1) i += 3 + le16(tbl, i + 1)
        if (i >= clxEnd || tbl[i].toInt() != 2) throw IOException("조각 테이블이 없습니다")
        val lcb = le32(tbl, i + 1)
        val plc = i + 5
        val n = (lcb - 4) / 12
        val cp = IntArray(n + 1) { le32(tbl, plc + it * 4) }
        val pcdBase = plc + (n + 1) * 4
        val cp1252 = try { Charset.forName("windows-1252") } catch (_: Exception) { Charsets.ISO_8859_1 }

        out.begin("document")
        out.raw("<div class=\"page\"><section class=\"cv\">")
        val w = Emitter(out)
        var remaining = if (ccpText > 0) ccpText else Int.MAX_VALUE
        for (k in 0 until n) {
            if (remaining <= 0) break
            val len = minOf(cp[k + 1] - cp[k], remaining)
            if (len <= 0) continue
            remaining -= len
            val fcRaw = le32(tbl, pcdBase + k * 8 + 2)
            val compressedPiece = fcRaw and 0x40000000 != 0
            val fc = if (compressedPiece) (fcRaw and 0x3FFFFFFF) / 2 else fcRaw
            var done = 0
            while (done < len) {
                val chunk = minOf(32768, len - done)
                val s = if (compressedPiece) String(readWd(fc.toLong() + done, chunk), cp1252)
                else String(readWd(fc.toLong() + done * 2L, chunk * 2), Charsets.UTF_16LE)
                w.feed(s)
                done += chunk
            }
        }
        w.flush()
        out.raw("</section></div>")
        out.end()
    }

    private class Emitter(val out: HtmlWriter) {
        private val para = StringBuilder()
        private val fieldStack = ArrayList<Boolean>() // true = 지시문(숨김) 구간
        private var blocks = 0

        private fun hidden() = fieldStack.isNotEmpty() && fieldStack.last()

        fun feed(s: String) {
            for (c in s) {
                when (c.code) {
                    0x13 -> { fieldStack.add(true); continue }
                    0x14 -> { if (fieldStack.isNotEmpty()) fieldStack[fieldStack.size - 1] = false; continue }
                    0x15 -> { fieldStack.removeLastOrNull(); continue }
                }
                if (hidden()) continue
                when (c.code) {
                    0x0D -> endPara()
                    0x07 -> para.append(" │ ")
                    0x0B -> para.append("<br>")
                    0x0C -> { endPara(); out.raw("<hr class=\"pb\">") }
                    0x09 -> para.append("&emsp;")
                    0x1E -> para.append('-')
                    0x01, 0x08, 0x1F, 0x02, 0x05 -> {}
                    0xA0 -> para.append("&nbsp;")
                    '&'.code -> para.append("&amp;")
                    '<'.code -> para.append("&lt;")
                    '>'.code -> para.append("&gt;")
                    else -> if (c.code >= 0x20) para.append(c)
                }
            }
        }

        private fun endPara() {
            out.raw("<p>")
            if (para.isEmpty()) out.raw("<br>") else out.raw(para)
            out.raw("</p>")
            para.setLength(0)
            if (++blocks % 60 == 0) out.raw("</section><section class=\"cv\">")
        }

        fun flush() { if (para.isNotEmpty()) endPara() }
    }
}

/**
 * PowerPoint 97-2003(.ppt) → HTML. Current User → UserEditAtom → PersistDirectory 를 따라가
 * 최신 슬라이드 목록(SlideListWithText)과 각 슬라이드 컨테이너의 텍스트 아톰을 순서대로 뽑는다.
 */
class PptConverter(private val src: ByteSource, private val out: HtmlWriter) {

    private lateinit var doc: ByteArray

    fun convert() {
        val cfb = CfbReader(src)
        val e = cfb.entry("PowerPoint Document") ?: throw IOException("PowerPoint 문서가 아닙니다")
        doc = cfb.read(e)
        val slides: List<List<String>> = try {
            structured(cfb)
        } catch (_: Exception) {
            null
        }?.takeIf { s -> s.any { it.isNotEmpty() } } ?: flatScan()

        out.begin("slides", ".card{background:#fff;margin:0 10px 6px;padding:16px 18px;border-radius:8px;box-shadow:0 1px 3px rgba(0,0,0,.2);line-height:1.5;min-height:120px;content-visibility:auto;contain-intrinsic-size:auto 220px}.card h3{margin:0 0 .5em;font-size:1.15em}")
        if (slides.isEmpty()) out.raw("<p class=\"note\">텍스트가 있는 슬라이드를 찾을 수 없습니다.</p>")
        for ((i, texts) in slides.withIndex()) {
            out.raw("<div class=\"sl\" style=\"margin-left:12px\">슬라이드 ${i + 1} / ${slides.size}</div><div class=\"card\">")
            texts.forEachIndexed { k, t ->
                val lines = t.split('\r', '\u000B')
                for ((li, line) in lines.withIndex()) {
                    if (line.isBlank()) continue
                    val tag = if (k == 0 && li == 0) "h3" else "p"
                    out.raw("<$tag>"); out.raw(HtmlWriter.esc(line)); out.raw("</$tag>")
                }
            }
            out.raw("</div>")
        }
        out.end()
    }

    private fun rec(o: Int) = Triple(le16(doc, o), le16(doc, o + 2), le32(doc, o + 4)) // verInst, type, len

    private fun structured(cfb: CfbReader): List<List<String>> {
        val cu = cfb.entry("Current User")?.let { cfb.read(it) } ?: throw IOException()
        var editOff = le32(cu, 16)
        val persist = HashMap<Int, Int>()
        val edits = ArrayList<Int>()
        var guard = 0
        while (editOff > 0 && editOff + 32 <= doc.size && guard++ < 1000) {
            edits.add(editOff)
            editOff = le32(doc, editOff + 16)
        }
        if (edits.isEmpty()) throw IOException()
        val docRef = le32(doc, edits.first() + 24)
        // 오래된 편집부터 적용해 최신 값이 덮어쓰도록
        for (ue in edits.asReversed()) {
            val pdOff = le32(doc, ue + 20)
            if (pdOff <= 0 || pdOff + 8 > doc.size) continue
            val len = le32(doc, pdOff + 4)
            var p = pdOff + 8
            val end = minOf(doc.size, p + len)
            while (p + 4 <= end) {
                val h = le32(doc, p)
                val start = h and 0xFFFFF
                val cnt = (h ushr 20) and 0xFFF
                p += 4
                for (k in 0 until cnt) {
                    if (p + 4 > end) break
                    persist[start + k] = le32(doc, p)
                    p += 4
                }
            }
        }
        val docOff = persist[docRef] ?: throw IOException()
        val (_, docType, docLen) = rec(docOff)
        if (docType != 0x03E8) throw IOException()
        // Document 안의 SlideListWithText(instance 0 = 슬라이드)
        val slideRefs = ArrayList<Int>()
        val slwtTexts = ArrayList<MutableList<String>>()
        var p = docOff + 8
        val dEnd = minOf(doc.size, docOff + 8 + docLen)
        while (p + 8 <= dEnd) {
            val (vi, t, l) = rec(p)
            if (t == 0x0FF0 && (vi ushr 4) == 0) {
                var q = p + 8
                val qEnd = minOf(dEnd, p + 8 + l)
                while (q + 8 <= qEnd) {
                    val (_, tt, ll) = rec(q)
                    when (tt) {
                        0x03F3 -> { slideRefs.add(le32(doc, q + 8)); slwtTexts.add(ArrayList()) }
                        0x0FA0 -> slwtTexts.lastOrNull()?.add(String(doc, q + 8, ll.coerceAtMost(qEnd - q - 8), Charsets.UTF_16LE))
                        0x0FA8 -> slwtTexts.lastOrNull()?.add(String(doc, q + 8, ll.coerceAtMost(qEnd - q - 8), Charsets.ISO_8859_1))
                    }
                    q += 8 + ll.coerceAtLeast(0)
                }
            }
            p += 8 + l.coerceAtLeast(0)
        }
        val result = ArrayList<List<String>>()
        for ((idx, ref) in slideRefs.withIndex()) {
            val texts = ArrayList<String>(slwtTexts[idx])
            val so = persist[ref]
            if (so != null && so + 8 <= doc.size) {
                val (_, st, sl) = rec(so)
                if (st == 0x03EE) collectText(so + 8, minOf(doc.size, so + 8 + sl), texts, 0)
            }
            result.add(texts.filter { it.isNotBlank() })
        }
        return result
    }

    private fun collectText(start: Int, end: Int, outList: MutableList<String>, depth: Int) {
        if (depth > 32) return
        var p = start
        while (p + 8 <= end) {
            val (vi, t, l) = rec(p)
            val len = l.coerceIn(0, end - p - 8)
            when {
                (vi and 0xF) == 0xF -> collectText(p + 8, p + 8 + len, outList, depth + 1)
                t == 0x0FA0 -> outList.add(String(doc, p + 8, len, Charsets.UTF_16LE))
                t == 0x0FA8 -> outList.add(String(doc, p + 8, len, Charsets.ISO_8859_1))
            }
            p += 8 + len
        }
    }

    /** 구조 해석이 실패하면 슬라이드 컨테이너를 순서대로 훑는다 */
    private fun flatScan(): List<List<String>> {
        val res = ArrayList<List<String>>()
        var p = 0
        while (p + 8 <= doc.size) {
            val (_, t, l) = rec(p)
            val len = l.coerceIn(0, doc.size - p - 8)
            if (t == 0x03EE) {
                val texts = ArrayList<String>()
                collectText(p + 8, p + 8 + len, texts, 0)
                if (texts.isNotEmpty()) res.add(texts)
            }
            p += 8 + len
        }
        return res
    }
}
