package com.allview.docs.office

import org.xmlpull.v1.XmlPullParser
import java.io.File

/**
 * HWPX(한글 2014+ 개방형 XML) → HTML.
 * Contents/content.hpf 로 구역 순서를 정하고, header.xml 의 글자/문단 모양(굵게·기울임·밑줄·색·크기·정렬)을 반영.
 * 표(셀 병합), 그림, 글상자 지원. 머리말/꼬리말/각주는 생략.
 */
class HwpxConverter(private val root: File, private val out: HtmlWriter) {

    private class CharPr(val bold: Boolean, val italic: Boolean, val underline: Boolean, val strike: Boolean, val color: String?, val size: Int)

    private val charPrs = HashMap<String, CharPr>()
    private val paraAlign = HashMap<String, String>()
    private val manifest = HashMap<String, String>() // id → href

    fun convert() {
        val sections = readManifest()
        parseHeader()
        out.begin("document")
        out.raw("<div class=\"page\"><section class=\"cv\">")
        if (sections.isEmpty()) out.raw("<p class=\"note\">본문을 찾을 수 없습니다.</p>")
        for ((i, s) in sections.withIndex()) {
            if (i > 0) out.raw("<hr class=\"pb\">")
            File(root, s).inputStream().buffered(1 shl 16).use { parseSection(newParser(it)) }
        }
        out.raw("</section></div>")
        out.end()
    }

    private fun readManifest(): List<String> {
        val hpf = File(root, "Contents/content.hpf")
        val spine = ArrayList<String>()
        if (hpf.exists()) hpf.inputStream().buffered().use { input ->
            val p = newParser(input)
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                if (p.eventType != XmlPullParser.START_TAG) continue
                when (p.local()) {
                    "item" -> {
                        val id = p.attr("id"); val href = p.attr("href")
                        if (id != null && href != null) manifest[id] = href
                    }
                    "itemref" -> p.attr("idref")?.let { spine.add(it) }
                }
            }
        }
        val fromSpine = spine.mapNotNull { manifest[it] }.filter { it.contains("section", true) && File(root, it).exists() }
        if (fromSpine.isNotEmpty()) return fromSpine
        return File(root, "Contents").listFiles { f -> f.name.matches(Regex("section\\d+\\.xml", RegexOption.IGNORE_CASE)) }
            ?.sortedBy { it.name.filter(Char::isDigit).toIntOrNull() ?: 0 }
            ?.map { "Contents/${it.name}" } ?: emptyList()
    }

    private fun parseHeader() {
        val f = File(root, "Contents/header.xml")
        if (!f.exists()) return
        f.inputStream().buffered().use { input ->
            val p = newParser(input)
            var cid: String? = null
            var height = 1000; var color: String? = null
            var b = false; var i = false; var u = false; var s = false
            var pid: String? = null
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                when (p.eventType) {
                    XmlPullParser.START_TAG -> when (p.local()) {
                        "charPr" -> {
                            cid = p.attr("id"); height = p.attr("height")?.toIntOrNull() ?: 1000
                            color = p.attr("textColor")?.takeIf { it.length == 7 && it != "#000000" }
                            b = false; i = false; u = false; s = false
                        }
                        "bold" -> if (cid != null) b = true
                        "italic" -> if (cid != null) i = true
                        "underline" -> if (cid != null) u = p.attr("type")?.let { it != "NONE" } ?: false
                        "strikeout" -> if (cid != null) s = p.attr("shape")?.let { it != "NONE" && it != "3D" } ?: false
                        "paraPr" -> pid = p.attr("id")
                        "align" -> if (pid != null) p.attr("horizontal")?.let { paraAlign[pid!!] = it }
                    }
                    XmlPullParser.END_TAG -> when (p.local()) {
                        "charPr" -> { cid?.let { charPrs[it] = CharPr(b, i, u, s, color, height) }; cid = null }
                        "paraPr" -> pid = null
                    }
                }
            }
        }
    }

    private fun parseSection(p: XmlPullParser) {
        val flow = FlowBuilder(out)
        var inText = false
        var cp: CharPr? = null
        var colSpan = 1
        var rowSpan = 1
        val cellAttrStack = ArrayList<IntArray>()
        var picW = 0

        fun text(t: String) {
            val sb = flow.inline()
            val c = cp
            if (c == null) { HtmlWriter.esc(t, sb); return }
            val st = StringBuilder()
            if (c.bold) st.append("font-weight:bold;")
            if (c.italic) st.append("font-style:italic;")
            if (c.underline || c.strike) st.append("text-decoration:").append(if (c.underline) "underline " else "").append(if (c.strike) "line-through" else "").append(';')
            c.color?.let { st.append("color:").append(it).append(';') }
            if (c.size != 1000 && c.size > 0) st.append("font-size:").append(c.size / 100f).append("pt;")
            if (st.isEmpty()) HtmlWriter.esc(t, sb)
            else { sb.append("<span style=\"").append(st).append("\">"); HtmlWriter.esc(t, sb); sb.append("</span>") }
        }

        while (p.next() != XmlPullParser.END_DOCUMENT) {
            when (p.eventType) {
                XmlPullParser.START_TAG -> when (p.local()) {
                    "p" -> {
                        val para = flow.beginPara()
                        when (paraAlign[p.attr("paraPrIDRef") ?: ""]) {
                            "CENTER" -> para.style = "text-align:center"
                            "RIGHT" -> para.style = "text-align:right"
                            "JUSTIFY", "DISTRIBUTE", "DISTRIBUTE_SPACE" -> para.style = "text-align:justify"
                        }
                    }
                    "run" -> cp = charPrs[p.attr("charPrIDRef") ?: ""]
                    "t" -> inText = true
                    "tab" -> if (inText) flow.inline().append("&emsp;")
                    "lineBreak" -> flow.inline().append("<br>")
                    "nbSpace", "fwSpace" -> flow.inline().append("&nbsp;")
                    "hyphen" -> flow.inline().append('-')
                    "tbl" -> flow.beginTable()
                    "tr" -> flow.beginRow()
                    "tc" -> { flow.beginCell(); cellAttrStack.add(intArrayOf(1, 1)) }
                    "cellSpan" -> cellAttrStack.lastOrNull()?.let {
                        it[0] = p.attr("colSpan")?.toIntOrNull() ?: 1
                        it[1] = p.attr("rowSpan")?.toIntOrNull() ?: 1
                    }
                    "pic" -> picW = 0
                    "curSz", "sz" -> if (picW == 0) picW = ((p.attr("width")?.toLongOrNull() ?: 0) / 75).toInt()
                    "img" -> {
                        val ref = p.attr("binaryItemIDRef")
                        val href = ref?.let { manifest[it] } ?: ref?.let { r -> guessBin(r) }
                        if (href != null && File(root, href).exists()) flow.inline().append(imgTag("x/$href", picW.coerceAtMost(2000)))
                        else flow.inline().append("<span class=\"ph\">[그림]</span>")
                    }
                    "equation" -> { flow.inline().append("<span class=\"ph\">[수식]</span>"); p.skipSubtree() }
                    "ctrl", "secPr", "header", "footer", "footNote", "endNote", "linesegarray", "fieldBegin" -> p.skipSubtree()
                }
                XmlPullParser.TEXT -> if (inText) text(p.text)
                XmlPullParser.END_TAG -> when (p.local()) {
                    "t" -> inText = false
                    "run" -> cp = null
                    "p" -> flow.endPara()
                    "tc" -> {
                        val a = cellAttrStack.removeLastOrNull() ?: intArrayOf(1, 1)
                        colSpan = a[0]; rowSpan = a[1]
                        val attrs = StringBuilder()
                        if (colSpan > 1) attrs.append(" colspan=\"").append(colSpan).append('"')
                        if (rowSpan > 1) attrs.append(" rowspan=\"").append(rowSpan).append('"')
                        flow.endCell(attrs.toString())
                    }
                    "tr" -> flow.endRow()
                    "tbl" -> flow.endTable()
                }
            }
        }
        flow.finish()
    }

    private fun guessBin(ref: String): String? =
        File(root, "BinData").listFiles()?.firstOrNull { it.nameWithoutExtension.equals(ref, true) }?.let { "BinData/${it.name}" }
}
