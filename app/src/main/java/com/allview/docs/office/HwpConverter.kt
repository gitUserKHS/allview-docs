package com.allview.docs.office

import com.allview.docs.io.ByteSource
import com.allview.docs.office.CfbReader.Companion.le16
import com.allview.docs.office.CfbReader.Companion.le32
import java.io.File
import java.io.IOException

/**
 * HWP 5.x(바이너리) → HTML.
 *
 * 구조: CFB 컨테이너 → FileHeader(압축/암호 플래그) → DocInfo(글자·문단 모양, 그림 목록) → BodyText/SectionN.
 * 각 구역 스트림은 raw deflate 로 압축된 "레코드" 열이며, 레코드 레벨로 트리를 이룬다.
 * 문단 텍스트(PARA_TEXT), 글자 모양 구간(PARA_CHAR_SHAPE), 표(TABLE + LIST_HEADER 셀), 그림(SHAPE_PICTURE) 지원.
 */
class HwpConverter(private val src: ByteSource, private val outDir: File, private val out: HtmlWriter) {

    private class CharShape(val size: Int, val bold: Boolean, val italic: Boolean, val underline: Boolean, val color: Int)
    private class Bin(val id: Int, val ext: String, val compressMode: Int)

    private lateinit var cfb: CfbReader
    private var compressed = true
    private val charShapes = ArrayList<CharShape>()
    private val paraAligns = ArrayList<Int>()
    private val bins = ArrayList<Bin>()
    private val writtenBins = HashMap<Int, String?>()

    // 현재 구역의 레코드 배열
    private var data = ByteArray(0)
    private var tag = IntArray(0)
    private var lv = IntArray(0)
    private var off = IntArray(0)
    private var sz = IntArray(0)
    private var count = 0

    fun convert() {
        cfb = CfbReader(src)
        val fh = cfb.entry("FileHeader") ?: throw IOException("HWP 5.0 문서가 아닙니다 (HWP 3.x 등 이전 형식은 지원하지 않습니다)")
        val h = cfb.read(fh)
        if (h.size < 40 || !String(h, 0, 17, Charsets.US_ASCII).startsWith("HWP Document File")) throw IOException("HWP 헤더가 올바르지 않습니다")
        val props = le32(h, 36)
        compressed = props and 1 != 0
        if (props and 2 != 0) throw IOException("암호가 설정된 HWP 문서는 열 수 없습니다")
        val distributed = props and 4 != 0

        cfb.entry("DocInfo")?.let { parseDocInfo(stream(it)) }

        out.begin("document")
        out.raw("<div class=\"page\"><section class=\"cv\">")
        var s = 0
        var rendered = 0
        while (true) {
            val e = cfb.entry("BodyText/Section$s") ?: break
            if (s > 0) out.raw("<hr class=\"pb\">")
            loadRecords(stream(e))
            renderSection()
            rendered++
            s++
        }
        if (rendered == 0) {
            out.raw(
                if (distributed || cfb.entry("ViewText/Section0") != null) "<p class=\"note\">배포용(보기 전용) HWP 문서는 암호화되어 있어 표시할 수 없습니다.</p>"
                else "<p class=\"note\">본문을 찾을 수 없습니다.</p>"
            )
        }
        out.raw("</section></div>")
        out.end()
    }

    private fun stream(e: CfbReader.Entry): ByteArray {
        val raw = cfb.read(e)
        return if (compressed) try { inflateRaw(raw) } catch (_: Exception) { raw } else raw
    }

    // ───────────── DocInfo ─────────────

    private fun parseDocInfo(d: ByteArray) {
        var p = 0
        while (p + 4 <= d.size) {
            val hdr = le32(d, p)
            val t = hdr and 0x3FF
            var size = (hdr ushr 20) and 0xFFF
            p += 4
            if (size == 0xFFF) { if (p + 4 > d.size) break; size = le32(d, p); p += 4 }
            if (size < 0 || p + size > d.size) break
            when (t) {
                HWPTAG_BIN_DATA -> if (size >= 2) {
                    val pr = le16(d, p)
                    val type = pr and 0xF
                    if (type == 1 || type == 2) {
                        val id = if (size >= 4) le16(d, p + 2) else 0
                        var ext = ""
                        if (size >= 6) {
                            val len = le16(d, p + 4)
                            if (len in 1..16 && p + 6 + len * 2 <= p + size) ext = String(d, p + 6, len * 2, Charsets.UTF_16LE)
                        }
                        bins.add(Bin(id, ext.lowercase(), (pr shr 4) and 3))
                    } else bins.add(Bin(-1, "", 0))
                }
                HWPTAG_CHAR_SHAPE -> if (size >= 56) {
                    val base = le32(d, p + 42)
                    val attr = le32(d, p + 46)
                    val color = le32(d, p + 52)
                    charShapes.add(CharShape(base, attr and 2 != 0, attr and 1 != 0, (attr shr 2) and 3 != 0, color))
                } else charShapes.add(CharShape(1000, false, false, false, 0))
                HWPTAG_PARA_SHAPE -> paraAligns.add(if (size >= 4) (le32(d, p) shr 2) and 7 else 0)
            }
            p += size
        }
    }

    // ───────────── 레코드 ─────────────

    private fun loadRecords(d: ByteArray) {
        data = d
        val est = maxOf(64, d.size / 24)
        var t = IntArray(est); var l = IntArray(est); var o = IntArray(est); var s = IntArray(est)
        var n = 0
        var p = 0
        while (p + 4 <= d.size) {
            val hdr = le32(d, p)
            var size = (hdr ushr 20) and 0xFFF
            p += 4
            if (size == 0xFFF) { if (p + 4 > d.size) break; size = le32(d, p); p += 4 }
            if (size < 0 || p + size > d.size) break
            if (n == t.size) { val c = n * 2; t = t.copyOf(c); l = l.copyOf(c); o = o.copyOf(c); s = s.copyOf(c) }
            t[n] = hdr and 0x3FF; l[n] = (hdr ushr 10) and 0x3FF; o[n] = p; s[n] = size
            n++
            p += size
        }
        tag = t; lv = l; off = o; sz = s; count = n
    }

    private fun subtreeEnd(i: Int, end: Int): Int {
        val l = lv[i]
        var j = i + 1
        while (j < end && lv[j] > l) j++
        return j
    }

    private fun renderSection() {
        var i = 0
        var blocks = 0
        val sb = StringBuilder()
        while (i < count) {
            if (tag[i] == HWPTAG_PARA_HEADER) {
                i = renderPara(i, count, sb)
                if (sb.length > 0) {
                    out.raw(sb); sb.setLength(0)
                    if (++blocks % 40 == 0) out.raw("</section><section class=\"cv\">")
                }
            } else i++
        }
    }

    /** level 의 문단들을 최대 limit 개 렌더. 다음 처리 위치를 반환 */
    private fun renderParas(start: Int, end: Int, level: Int, sb: StringBuilder, limit: Int): Int {
        var i = start
        var c = 0
        while (i < end && c < limit) {
            if (lv[i] < level) break
            if (tag[i] == HWPTAG_PARA_HEADER && lv[i] == level) { i = renderPara(i, end, sb); c++ } else i++
        }
        return i
    }

    private fun renderPara(i: Int, end: Int, sb: StringBuilder): Int {
        val level = lv[i]
        val pEnd = subtreeEnd(i, end)
        var textIdx = -1
        var csIdx = -1
        val ctrls = ArrayList<Int>()
        for (j in i + 1 until pEnd) {
            if (lv[j] != level + 1) continue
            when (tag[j]) {
                HWPTAG_PARA_TEXT -> textIdx = j
                HWPTAG_PARA_CHAR_SHAPE -> csIdx = j
                HWPTAG_CTRL_HEADER -> ctrls.add(j)
            }
        }
        val shapeId = if (sz[i] >= 10) le16(data, off[i] + 8) else -1
        val align = paraAligns.getOrNull(shapeId) ?: 0
        sb.append("<p")
        when (align) { 2 -> sb.append(" style=\"text-align:right\""); 3 -> sb.append(" style=\"text-align:center\""); 4, 5 -> sb.append(" style=\"text-align:justify\"") }
        sb.append('>')
        val before = sb.length
        if (textIdx >= 0) appendText(textIdx, csIdx, sb)
        if (sb.length == before) sb.append("<br>")
        sb.append("</p>")
        for (c in ctrls) {
            if (sz[c] < 4) continue
            when (le32(data, off[c])) {
                CTRL_TABLE -> renderTable(c, sb)
                CTRL_GSO -> renderGso(c, sb)
                CTRL_EQ -> sb.append("<p><span class=\"ph\">[수식]</span></p>")
            }
        }
        return pEnd
    }

    private fun appendText(ti: Int, ci: Int, sb: StringBuilder) {
        val o = off[ti]
        val n = sz[ti] / 2
        // 글자 모양 구간
        val csPos: IntArray
        val csId: IntArray
        if (ci >= 0) {
            val k = sz[ci] / 8
            csPos = IntArray(k) { le32(data, off[ci] + it * 8) }
            csId = IntArray(k) { le32(data, off[ci] + it * 8 + 4) }
        } else { csPos = IntArray(0); csId = IntArray(0) }
        var seg = -1
        var spanOpen = false
        var k = 0
        while (k < n) {
            // 구간 경계
            while (seg + 1 < csPos.size && csPos[seg + 1] <= k) {
                seg++
                if (spanOpen) { sb.append("</span>"); spanOpen = false }
                val style = charStyle(csId[seg])
                if (style != null) { sb.append("<span style=\"").append(style).append("\">"); spanOpen = true }
            }
            val c = le16(data, o + k * 2)
            if (c < 32) {
                when (c) {
                    9 -> { sb.append("&emsp;"); k += 8 }
                    10 -> { sb.append("<br>"); k++ }
                    13 -> k++
                    24 -> { sb.append('-'); k++ }
                    30, 31 -> { sb.append("&nbsp;"); k++ }
                    0, in 25..29 -> k++
                    else -> k += 8 // 확장/인라인 컨트롤 (8 WCHAR)
                }
                continue
            }
            when (c) {
                '&'.code -> sb.append("&amp;")
                '<'.code -> sb.append("&lt;")
                '>'.code -> sb.append("&gt;")
                else -> sb.append(c.toChar())
            }
            k++
        }
        if (spanOpen) sb.append("</span>")
    }

    private fun charStyle(id: Int): String? {
        val cs = charShapes.getOrNull(id) ?: return null
        val st = StringBuilder()
        if (cs.bold) st.append("font-weight:bold;")
        if (cs.italic) st.append("font-style:italic;")
        if (cs.underline) st.append("text-decoration:underline;")
        val rgb = cs.color and 0xFFFFFF
        if (rgb != 0) {
            val r = rgb and 0xFF; val g = (rgb shr 8) and 0xFF; val b = (rgb shr 16) and 0xFF
            st.append("color:#").append("%02x%02x%02x".format(r, g, b)).append(';')
        }
        if (cs.size in 100..20000 && cs.size != 1000) st.append("font-size:").append(cs.size / 100f).append("pt;")
        return if (st.isEmpty()) null else st.toString()
    }

    private class CellOut(val row: Int, val col: Int, val rs: Int, val cs: Int, val html: String)

    private fun renderTable(c: Int, sb: StringBuilder) {
        val cl = lv[c]
        val cEnd = subtreeEnd(c, count)
        var rows = 0
        var cols = 0
        val cells = ArrayList<CellOut>()
        var j = c + 1
        while (j < cEnd) {
            if (lv[j] == cl + 1 && tag[j] == HWPTAG_TABLE && sz[j] >= 8) {
                rows = le16(data, off[j] + 4); cols = le16(data, off[j] + 6); j++
            } else if (lv[j] == cl + 1 && tag[j] == HWPTAG_LIST_HEADER) {
                val o = off[j]
                val paraCount = if (sz[j] >= 2) le16(data, o) else 0
                var base = 8
                if (sz[j] >= 16) {
                    val col = le16(data, o + 8); val row = le16(data, o + 10)
                    if ((cols > 0 && col >= cols) || (rows > 0 && row >= rows)) base = 6
                }
                val col = if (sz[j] >= base + 8) le16(data, o + base) else 0
                val row = if (sz[j] >= base + 8) le16(data, o + base + 2) else cells.size
                val cs = if (sz[j] >= base + 8) le16(data, o + base + 4).coerceAtLeast(1) else 1
                val rs = if (sz[j] >= base + 8) le16(data, o + base + 6).coerceAtLeast(1) else 1
                val cellSb = StringBuilder()
                val pl = if (j + 1 < cEnd && tag[j + 1] == HWPTAG_PARA_HEADER) lv[j + 1] else cl + 1
                j = renderParas(j + 1, cEnd, pl, cellSb, if (paraCount > 0) paraCount else Int.MAX_VALUE)
                cells.add(CellOut(row, col, rs, cs, cellSb.toString()))
            } else j++
        }
        if (cells.isEmpty()) return
        cells.sortWith(compareBy({ it.row }, { it.col }))
        sb.append("<div class=\"tw\"><table>")
        var curRow = -1
        for (cell in cells) {
            if (cell.row != curRow) {
                if (curRow >= 0) sb.append("</tr>")
                sb.append("<tr>")
                curRow = cell.row
            }
            sb.append("<td")
            if (cell.cs > 1) sb.append(" colspan=\"").append(cell.cs).append('"')
            if (cell.rs > 1) sb.append(" rowspan=\"").append(cell.rs).append('"')
            sb.append('>').append(cell.html).append("</td>")
        }
        sb.append("</tr></table></div>")
    }

    /** 그리기 개체: 그림 + 글상자 문단 */
    private fun renderGso(c: Int, sb: StringBuilder) {
        val cEnd = subtreeEnd(c, count)
        var j = c + 1
        while (j < cEnd) {
            when (tag[j]) {
                HWPTAG_SHAPE_COMPONENT_PICTURE -> {
                    if (sz[j] >= 73) {
                        val binItem = le16(data, off[j] + 71)
                        val path = binPath(binItem)
                        sb.append("<p>")
                        sb.append(if (path != null) imgTag(path) else "<span class=\"ph\">[그림]</span>")
                        sb.append("</p>")
                    }
                    j++
                }
                HWPTAG_LIST_HEADER -> {
                    val paraCount = if (sz[j] >= 2) le16(data, off[j]) else 0
                    val pl = if (j + 1 < cEnd && tag[j + 1] == HWPTAG_PARA_HEADER) lv[j + 1] else lv[j]
                    j = renderParas(j + 1, cEnd, pl, sb, if (paraCount > 0) paraCount else Int.MAX_VALUE)
                }
                else -> j++
            }
        }
    }

    /** BinData 스트림을 꺼내 파일로 저장 (필요할 때 한 번만) */
    private fun binPath(item: Int): String? {
        if (writtenBins.containsKey(item)) return writtenBins[item]
        var result: String? = null
        val b = bins.getOrNull(item - 1)
        if (b != null && b.id >= 0) {
            val name = "BIN%04X.%s".format(b.id, b.ext)
            val e = cfb.entry("BinData/$name")
            if (e != null) {
                try {
                    var bytes = cfb.read(e)
                    val comp = when (b.compressMode) { 1 -> true; 2 -> false; else -> compressed }
                    if (comp) bytes = try { inflateRaw(bytes) } catch (_: Exception) { bytes }
                    val f = File(outDir, "bin/$name")
                    f.parentFile?.mkdirs()
                    f.writeBytes(bytes)
                    result = "bin/$name"
                } catch (_: Exception) {}
            }
        }
        writtenBins[item] = result
        return result
    }

    companion object {
        private const val BEGIN = 0x10
        const val HWPTAG_BIN_DATA = BEGIN + 2
        const val HWPTAG_CHAR_SHAPE = BEGIN + 5
        const val HWPTAG_PARA_SHAPE = BEGIN + 9
        const val HWPTAG_PARA_HEADER = BEGIN + 50
        const val HWPTAG_PARA_TEXT = BEGIN + 51
        const val HWPTAG_PARA_CHAR_SHAPE = BEGIN + 52
        const val HWPTAG_CTRL_HEADER = BEGIN + 55
        const val HWPTAG_LIST_HEADER = BEGIN + 56
        const val HWPTAG_TABLE = BEGIN + 61
        const val HWPTAG_SHAPE_COMPONENT_PICTURE = BEGIN + 69

        private fun id(s: String) = (s[0].code shl 24) or (s[1].code shl 16) or (s[2].code shl 8) or s[3].code
        val CTRL_TABLE = id("tbl ")
        val CTRL_GSO = id("gso ")
        val CTRL_EQ = id("eqed")
    }
}
