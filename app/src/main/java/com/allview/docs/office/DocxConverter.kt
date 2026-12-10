package com.allview.docs.office

import org.xmlpull.v1.XmlPullParser
import java.io.File

/**
 * DOCX → HTML. word/document.xml 을 XmlPullParser 로 스트리밍 파싱한다.
 * 지원: 제목 스타일, 굵게/기울임/밑줄/취소선/위첨자/색/크기/형광펜, 번호·글머리 목록, 표(병합),
 * 이미지, 하이퍼링크, 글상자, 페이지 나누기.
 */
class DocxConverter(private val root: File, private val out: HtmlWriter) {

    private class Style(val name: String, val basedOn: String?, val outline: Int, val numId: String?, val ilvl: Int)
    private class Lvl(val fmt: String, val text: String, val start: Int)

    private val styles = HashMap<String, Style>()
    private val numToAbs = HashMap<String, String>()
    private val absLevels = HashMap<String, Array<Lvl?>>()
    private val counters = HashMap<String, IntArray>()
    private lateinit var rels: Rels

    fun convert() {
        rels = Rels.parse(File(root, "word/_rels/document.xml.rels"), "word")
        parseStyles()
        parseNumbering()
        val doc = File(root, "word/document.xml")
        if (!doc.exists()) throw IllegalStateException("word/document.xml 이 없습니다")
        out.begin("document")
        out.raw("<div class=\"page\"><section class=\"cv\">")
        doc.inputStream().buffered(1 shl 16).use { parseBody(newParser(it)) }
        out.raw("</section></div>")
        out.end()
    }

    // ───────────── 스타일 / 번호 ─────────────

    private fun parseStyles() {
        val f = File(root, "word/styles.xml")
        if (!f.exists()) return
        f.inputStream().buffered().use { input ->
            val p = newParser(input)
            var id: String? = null
            var name = ""
            var based: String? = null
            var outline = -1
            var sNum: String? = null
            var sLvl = 0
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                when (p.eventType) {
                    XmlPullParser.START_TAG -> when (p.local()) {
                        "style" -> { id = p.attr("styleId"); name = ""; based = null; outline = -1; sNum = null; sLvl = 0 }
                        "numId" -> if (id != null) sNum = p.attr("val")
                        "ilvl" -> if (id != null) sLvl = p.attr("val")?.toIntOrNull() ?: 0
                        "name" -> if (id != null) name = p.attr("val") ?: ""
                        "basedOn" -> if (id != null) based = p.attr("val")
                        "outlineLvl" -> if (id != null) outline = p.attr("val")?.toIntOrNull() ?: -1
                    }
                    XmlPullParser.END_TAG -> if (p.local() == "style") {
                        id?.let { styles[it] = Style(name.lowercase(), based, outline, sNum, sLvl) }
                        id = null
                    }
                }
            }
        }
    }

    private fun headingLevel(styleId: String?): Int {
        var id = styleId
        var guard = 0
        while (id != null && guard++ < 10) {
            val s = styles[id] ?: return headingFromId(id)
            if (s.outline in 0..5) return s.outline + 1
            if (s.name == "title") return 1
            if (s.name.startsWith("heading ")) return s.name.substring(8).trim().toIntOrNull()?.coerceIn(1, 6) ?: 0
            id = s.basedOn
        }
        return 0
    }

    /** 스타일(상속 포함)에 지정된 번호 매기기 */
    private fun styleNumbering(styleId: String?): Style? {
        var id = styleId
        var guard = 0
        while (id != null && guard++ < 10) {
            val s = styles[id] ?: return null
            if (s.numId != null) return s
            id = s.basedOn
        }
        return null
    }

    private fun headingFromId(id: String): Int {
        val l = id.lowercase()
        if (l == "title") return 1
        if (l.startsWith("heading")) return l.substring(7).toIntOrNull()?.coerceIn(1, 6) ?: 0
        return 0
    }

    private fun parseNumbering() {
        val f = File(root, "word/numbering.xml")
        if (!f.exists()) return
        f.inputStream().buffered().use { input ->
            val p = newParser(input)
            var abs: String? = null
            var lvlIdx = -1
            var fmt = "decimal"
            var text = ""
            var start = 1
            var num: String? = null
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                when (p.eventType) {
                    XmlPullParser.START_TAG -> when (p.local()) {
                        "abstractNum" -> { abs = p.attr("abstractNumId"); absLevels[abs ?: ""] = arrayOfNulls(9) }
                        "lvl" -> if (abs != null) { lvlIdx = p.attr("ilvl")?.toIntOrNull() ?: -1; fmt = "decimal"; text = ""; start = 1 }
                        "numFmt" -> if (lvlIdx >= 0) fmt = p.attr("val") ?: "decimal"
                        "lvlText" -> if (lvlIdx >= 0) text = p.attr("val") ?: ""
                        "start" -> if (lvlIdx >= 0) start = p.attr("val")?.toIntOrNull() ?: 1
                        "num" -> num = p.attr("numId")
                        "abstractNumId" -> if (num != null && abs == null) p.attr("val")?.let { numToAbs[num!!] = it }
                    }
                    XmlPullParser.END_TAG -> when (p.local()) {
                        "lvl" -> {
                            if (abs != null && lvlIdx in 0..8) absLevels[abs]?.set(lvlIdx, Lvl(fmt, text, start))
                            lvlIdx = -1
                        }
                        "abstractNum" -> abs = null
                        "num" -> num = null
                    }
                }
            }
        }
    }

    private fun listPrefix(numId: String, ilvl: Int): String? {
        if (numId == "0") return null
        val levels = absLevels[numToAbs[numId] ?: return "•"] ?: return "•"
        val lv = levels.getOrNull(ilvl) ?: return "•"
        if (lv.fmt == "bullet") {
            val c = lv.text.firstOrNull() ?: return "•"
            return if (c.code in 0xF000..0xF0FF) "•" else if (c == 'o') "◦" else lv.text
        }
        if (lv.fmt == "none") return null
        val cnt = counters.getOrPut(numId) { IntArray(9) }
        cnt[ilvl] = if (cnt[ilvl] == 0) lv.start else cnt[ilvl] + 1
        for (k in ilvl + 1 until 9) cnt[k] = 0
        var s = lv.text
        for (k in 0..ilvl) {
            val l = levels[k] ?: continue
            val v = if (cnt[k] == 0) l.start else cnt[k]
            s = s.replace("%${k + 1}", formatNum(v, l.fmt))
        }
        return s
    }

    // ───────────── 본문 ─────────────

    private class Run {
        var b = false; var i = false; var u = false; var s = false
        var sup = false; var sub = false
        var color: String? = null
        var size = 0
        var hl: String? = null
    }

    private fun parseBody(p: XmlPullParser) {
        val flow = FlowBuilder(out)
        var inPPr = false
        var inRPr = false
        var inText = false
        var run: Run? = null
        var styleId: String? = null
        var numId: String? = null
        var ilvl = 0
        var align: String? = null
        var outline = -1
        var propsDone = true
        var drawW = 0
        var linkOpen = 0
        // 셀 속성
        var inTcPr = false
        var colspan = 1
        var vmerge: String? = null
        val cellAttrs = ArrayList<String>()

        fun finalizeProps() {
            if (propsDone) return
            propsDone = true
            val para = flow.para() ?: return
            var h = headingLevel(styleId)
            if (h == 0 && outline in 0..5) h = outline + 1
            if (h > 0) para.tag = "h$h"
            val st = StringBuilder()
            when (align) {
                "center" -> st.append("text-align:center;")
                "right", "end" -> st.append("text-align:right;")
                "both", "distribute" -> st.append("text-align:justify;")
            }
            var nid = numId
            var lvl = ilvl
            if (nid == null) {
                styleNumbering(styleId)?.let { s -> nid = s.numId; if (lvl == 0) lvl = s.ilvl }
            }
            val n = nid
            if (n != null) {
                lvl = lvl.coerceIn(0, 8)
                para.prefix = listPrefix(n, lvl)
                if (para.prefix != null && h == 0) st.append("margin-left:").append(fmt1(0.4 + lvl * 1.4)).append("em;")
            }
            if (st.isNotEmpty()) para.style = st.toString()
        }

        fun appendText(text: String) {
            finalizeProps()
            val sb = flow.inline()
            val r = run
            if (r == null) { HtmlWriter.esc(text, sb); return }
            val open = StringBuilder()
            val close = StringBuilder()
            fun wrap(tag: String) { open.append('<').append(tag).append('>'); close.insert(0, "</$tag>") }
            if (r.b) wrap("b"); if (r.i) wrap("i"); if (r.u) wrap("u"); if (r.s) wrap("s")
            if (r.sup) wrap("sup"); if (r.sub) wrap("sub")
            val st = StringBuilder()
            r.color?.let { st.append("color:#").append(it).append(';') }
            if (r.size > 0 && (r.size < 19 || r.size > 25)) st.append("font-size:").append(r.size / 2f).append("pt;")
            r.hl?.let { st.append("background:").append(it).append(';') }
            if (st.isNotEmpty()) { open.append("<span style=\"").append(st).append("\">"); close.insert(0, "</span>") }
            sb.append(open)
            if (text == "\t") sb.append("&emsp;") else HtmlWriter.esc(text, sb)
            sb.append(close)
        }

        fun image(rid: String?) {
            finalizeProps()
            val target = rels[rid] ?: return
            val path = target.first
            val tag = if (target.second) "<span class=\"ph\">[외부 그림]</span>"
            else if (File(root, path).exists()) imgTag("x/$path", drawW) else "<span class=\"ph\">[그림]</span>"
            flow.inline().append(tag)
        }

        while (p.next() != XmlPullParser.END_DOCUMENT) {
            when (p.eventType) {
                XmlPullParser.START_TAG -> when (p.local()) {
                    "p" -> {
                        flow.beginPara()
                        styleId = null; numId = null; ilvl = 0; align = null; outline = -1; propsDone = false
                    }
                    "pPr" -> inPPr = true
                    "pStyle" -> if (inPPr) styleId = p.attr("val")
                    "ilvl" -> if (inPPr) ilvl = p.attr("val")?.toIntOrNull() ?: 0
                    "numId" -> if (inPPr) numId = p.attr("val")
                    "jc" -> if (inPPr) align = p.attr("val")
                    "outlineLvl" -> if (inPPr) outline = p.attr("val")?.toIntOrNull() ?: -1
                    "rPr" -> if (!inPPr) inRPr = true
                    "r" -> run = Run()
                    "b" -> if (inRPr) run?.b = isOn(p)
                    "i" -> if (inRPr) run?.i = isOn(p)
                    "u" -> if (inRPr) run?.u = p.attr("val").let { it != null && it != "none" }
                    "strike", "dstrike" -> if (inRPr) run?.s = isOn(p)
                    "vertAlign" -> if (inRPr) {
                        val v = p.attr("val"); run?.sup = v == "superscript"; run?.sub = v == "subscript"
                    }
                    "color" -> if (inRPr) p.attr("val")?.takeIf { it != "auto" && it.length == 6 }?.let { run?.color = it }
                    "sz" -> if (inRPr) run?.size = p.attr("val")?.toIntOrNull() ?: 0
                    "highlight" -> if (inRPr) run?.hl = p.attr("val")?.takeIf { it != "none" }?.let { highlightColor(it) }
                    "t" -> inText = true
                    "tab" -> if (!inPPr && run != null) appendText("\t")
                    "br", "cr" -> if (!inPPr) {
                        finalizeProps()
                        if (p.attr("type") == "page") flow.inline().append("<hr class=\"pb\">") else flow.inline().append("<br>")
                    }
                    "noBreakHyphen" -> appendText("-")
                    "drawing" -> drawW = 0
                    "extent" -> { val cx = p.attr("cx")?.toLongOrNull() ?: 0; drawW = (cx / 9525).toInt() }
                    "blip" -> image(p.attr("embed"))
                    "imagedata" -> image(p.attr("id"))
                    "hyperlink" -> {
                        finalizeProps()
                        val t = rels[p.attr("id")]
                        if (t != null && t.second) {
                            flow.inline().append("<a href=\"").append(HtmlWriter.esc(t.first)).append("\">")
                            linkOpen++
                        } // 내부 책갈피 링크는 생략
                    }
                    "Fallback", "delText", "instrText", "sectPr", "footnoteReference", "endnoteReference",
                    "commentReference", "rPrChange", "pPrChange", "del" -> p.skipSubtree()
                    "tbl" -> flow.beginTable()
                    "tr" -> flow.beginRow()
                    "tc" -> { flow.beginCell(); colspan = 1; vmerge = null }
                    "tcPr" -> inTcPr = true
                    "gridSpan" -> if (inTcPr) colspan = p.attr("val")?.toIntOrNull() ?: 1
                    "vMerge" -> if (inTcPr) vmerge = p.attr("val") ?: "continue"
                }
                XmlPullParser.TEXT -> if (inText) appendText(p.text)
                XmlPullParser.END_TAG -> when (p.local()) {
                    "t" -> inText = false
                    "pPr" -> { inPPr = false; finalizeProps() }
                    "rPr" -> inRPr = false
                    "r" -> run = null
                    "hyperlink" -> if (linkOpen > 0) { flow.inline().append("</a>"); linkOpen-- }
                    "p" -> { finalizeProps(); flow.endPara(); propsDone = true }
                    "tcPr" -> {
                        inTcPr = false
                        val a = StringBuilder()
                        if (colspan > 1) a.append(" colspan=\"").append(colspan).append('"')
                        if (vmerge == "continue") a.append(" style=\"border-top-color:transparent\"")
                        cellAttrs.add(a.toString())
                    }
                    "tc" -> flow.endCell(cellAttrs.removeLastOrNull() ?: "")
                    "tr" -> flow.endRow()
                    "tbl" -> flow.endTable()
                }
            }
        }
        flow.finish()
    }

    private fun isOn(p: XmlPullParser): Boolean {
        val v = p.attr("val") ?: return true
        return v != "0" && v != "false" && v != "off"
    }

    private fun highlightColor(n: String) = when (n) {
        "yellow" -> "#ffff00"; "green" -> "#00ff00"; "cyan" -> "#00ffff"; "magenta" -> "#ff00ff"
        "blue" -> "#0000ff"; "red" -> "#ff0000"; "darkBlue" -> "#000080"; "darkCyan" -> "#008080"
        "darkGreen" -> "#008000"; "darkMagenta" -> "#800080"; "darkRed" -> "#800000"; "darkYellow" -> "#808000"
        "darkGray" -> "#808080"; "lightGray" -> "#c0c0c0"; "black" -> "#000000"; else -> "#ffff00"
    }

    companion object {
        private val GANADA = "가나다라마바사아자차카타파하".toCharArray()
        private val CHOSUNG = "ㄱㄴㄷㄹㅁㅂㅅㅇㅈㅊㅋㅌㅍㅎ".toCharArray()

        fun formatNum(v: Int, fmt: String): String = when (fmt) {
            "lowerLetter" -> letters(v).lowercase()
            "upperLetter" -> letters(v)
            "lowerRoman" -> roman(v).lowercase()
            "upperRoman" -> roman(v)
            "ganada", "koreanDigital2" -> GANADA[(v - 1).mod(GANADA.size)].toString()
            "chosung" -> CHOSUNG[(v - 1).mod(CHOSUNG.size)].toString()
            "decimalEnclosedCircle", "decimalEnclosedCircleChinese" -> if (v in 1..20) ('①' + (v - 1)).toString() else v.toString()
            "decimalZero" -> if (v < 10) "0$v" else v.toString()
            else -> v.toString()
        }

        private fun letters(v: Int): String {
            var n = v.coerceAtLeast(1)
            val sb = StringBuilder()
            while (n > 0) { n--; sb.insert(0, ('A' + n % 26)); n /= 26 }
            return sb.toString()
        }

        private fun roman(v: Int): String {
            if (v <= 0 || v >= 4000) return v.toString()
            val vals = intArrayOf(1000, 900, 500, 400, 100, 90, 50, 40, 10, 9, 5, 4, 1)
            val syms = arrayOf("M", "CM", "D", "CD", "C", "XC", "L", "XL", "X", "IX", "V", "IV", "I")
            var n = v
            val sb = StringBuilder()
            for (k in vals.indices) while (n >= vals[k]) { sb.append(syms[k]); n -= vals[k] }
            return sb.toString()
        }
    }
}
