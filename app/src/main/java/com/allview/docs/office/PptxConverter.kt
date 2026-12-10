package com.allview.docs.office

import org.xmlpull.v1.XmlPullParser
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * PPTX → HTML. 각 슬라이드를 비율이 고정된 박스로 만들고 도형을 % 좌표로 절대 배치한다.
 * 글자 크기는 슬라이드 폭 기준 CSS 변수(--u)로 계산하므로 어떤 화면 폭에서도 비율이 유지된다.
 * 레이아웃/마스터의 자리표시자 위치와 배경을 상속하고, 테마 색(schemeClr)과 밝기 보정까지 반영.
 */
class PptxConverter(private val root: File, private val out: HtmlWriter) {

    private class Rect(val x: Long, val y: Long, val w: Long, val h: Long)
    private class Part(val byIdx: Map<String, Rect>, val byType: Map<String, Rect>, val bg: String?, val parent: String?)
    private class Group(var offX: Long = 0, var offY: Long = 0, var extX: Long = 1, var extY: Long = 1,
                        var chOffX: Long = 0, var chOffY: Long = 0, var chExtX: Long = 1, var chExtY: Long = 1)

    private var slideW = 9144000L
    private var slideH = 6858000L
    private val theme = HashMap<String, String>()
    private val parts = HashMap<String, Part?>()

    fun convert() {
        val rIds = ArrayList<String>()
        File(root, "ppt/presentation.xml").takeIf { it.exists() }?.inputStream()?.buffered()?.use { input ->
            val p = newParser(input)
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                if (p.eventType != XmlPullParser.START_TAG) continue
                when (p.local()) {
                    "sldSz" -> {
                        slideW = p.attr("cx")?.toLongOrNull() ?: slideW
                        slideH = p.attr("cy")?.toLongOrNull() ?: slideH
                    }
                    "sldId" -> p.attr("id")?.let { if (it.startsWith("rId")) rIds.add(it) }
                }
            }
        }
        val presRels = Rels.parse(File(root, "ppt/_rels/presentation.xml.rels"), "ppt")
        var slides = rIds.mapNotNull { presRels[it]?.first }.filter { File(root, it).exists() }
        if (slides.isEmpty()) {
            slides = File(root, "ppt/slides").listFiles { f -> f.name.matches(Regex("slide\\d+\\.xml")) }
                ?.sortedBy { it.name.filter(Char::isDigit).toIntOrNull() ?: 0 }
                ?.map { "ppt/slides/${it.name}" } ?: emptyList()
        }
        val themePath = presRels.map.values.firstOrNull { it.first.contains("theme/") }?.first ?: "ppt/theme/theme1.xml"
        parseTheme(File(root, themePath))

        val wPt = slideW / 12700.0
        val css = """
.slide{--sw:min(calc(100vw - 24px),980px);position:relative;width:var(--sw);height:calc(var(--sw) * ${slideH.toDouble() / slideW});margin:0 auto 6px;background:#fff;box-shadow:0 1px 4px rgba(0,0,0,.25);overflow:hidden;--u:calc(var(--sw) / ${fmt3(wPt)});content-visibility:auto;contain-intrinsic-size:auto 60vw;background-size:cover;background-position:center}
.slide .sp{position:absolute;box-sizing:border-box;display:flex;flex-direction:column;padding:calc(var(--u)*3.6) calc(var(--u)*7.2);line-height:1.18;overflow:visible}
.slide .sp p{margin:0;min-height:0}
.slide img.pic{position:absolute;object-fit:fill;max-width:none}
.slide table{border-collapse:collapse;width:100%;height:100%}
.slide td{border:1px solid #9aa0aa;padding:calc(var(--u)*2) calc(var(--u)*4);vertical-align:top}
.slide .ph{position:absolute;display:flex;align-items:center;justify-content:center}
.sl{width:min(calc(100vw - 24px),980px);margin:14px auto 4px}
"""
        out.begin("slides", css)
        if (slides.isEmpty()) out.raw("<p class=\"note\">슬라이드를 찾을 수 없습니다.</p>")
        for ((i, path) in slides.withIndex()) {
            out.raw("<div class=\"sl\">슬라이드 ${i + 1} / ${slides.size}</div>")
            try { out.raw(renderSlide(path)) } catch (e: Exception) {
                android.util.Log.w("AllView", "slide render failed: $path", e)
                out.raw("<div class=\"slide\"><p class=\"note\">이 슬라이드를 표시할 수 없습니다</p></div>")
            }
        }
        out.end()
    }

    // ───────────── 테마 / 색 ─────────────

    private fun parseTheme(f: File) {
        if (!f.exists()) return
        f.inputStream().buffered().use { input ->
            val p = newParser(input)
            var inScheme = false
            var key: String? = null
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                when (p.eventType) {
                    XmlPullParser.START_TAG -> {
                        val n = p.local()
                        when {
                            n == "clrScheme" -> inScheme = true
                            inScheme && n == "srgbClr" -> key?.let { k -> p.attr("val")?.let { theme[k] = it } }
                            inScheme && n == "sysClr" -> key?.let { k -> p.attr("lastClr")?.let { theme[k] = it } }
                            inScheme -> key = n
                        }
                    }
                    XmlPullParser.END_TAG -> if (p.local() == "clrScheme") return
                }
            }
        }
    }

    private fun schemeColor(name: String): String? {
        val k = when (name) { "tx1" -> "dk1"; "bg1" -> "lt1"; "tx2" -> "dk2"; "bg2" -> "lt2"; else -> name }
        return theme[k] ?: when (k) {
            "dk1" -> "000000"; "lt1" -> "FFFFFF"; "dk2" -> "44546A"; "lt2" -> "E7E6E6"
            "accent1" -> "4472C4"; "accent2" -> "ED7D31"; "accent3" -> "A5A5A5"; "accent4" -> "FFC000"
            "accent5" -> "5B9BD5"; "accent6" -> "70AD47"; "hlink" -> "0563C1"; else -> null
        }
    }

    private class ColorBuild(val base: String) {
        var lumMod = 1.0; var lumOff = 0.0; var tint = -1.0; var shade = -1.0
        fun result(): String {
            var r = base.substring(0, 2).toInt(16) / 255.0
            var g = base.substring(2, 4).toInt(16) / 255.0
            var b = base.substring(4, 6).toInt(16) / 255.0
            if (shade >= 0) { r *= shade; g *= shade; b *= shade }
            if (tint >= 0) { r += (1 - r) * (1 - tint); g += (1 - g) * (1 - tint); b += (1 - b) * (1 - tint) }
            if (lumMod != 1.0 || lumOff != 0.0) {
                val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
                var h = 0.0; var s = 0.0
                var l = (mx + mn) / 2
                val d = mx - mn
                if (d > 1e-9) {
                    s = if (l > 0.5) d / (2 - mx - mn) else d / (mx + mn)
                    h = when (mx) { r -> ((g - b) / d + (if (g < b) 6 else 0)); g -> (b - r) / d + 2; else -> (r - g) / d + 4 } / 6
                }
                l = (l * lumMod + lumOff).coerceIn(0.0, 1.0)
                if (s == 0.0) { r = l; g = l; b = l } else {
                    val q = if (l < 0.5) l * (1 + s) else l + s - l * s
                    val p = 2 * l - q
                    r = hue(p, q, h + 1.0 / 3); g = hue(p, q, h); b = hue(p, q, h - 1.0 / 3)
                }
            }
            return "%02X%02X%02X".format((r * 255).toInt().coerceIn(0, 255), (g * 255).toInt().coerceIn(0, 255), (b * 255).toInt().coerceIn(0, 255))
        }

        private fun hue(p: Double, q: Double, t0: Double): Double {
            var t = t0
            if (t < 0) t += 1.0
            if (t > 1) t -= 1.0
            return when {
                t < 1.0 / 6 -> p + (q - p) * 6 * t
                t < 1.0 / 2 -> q
                t < 2.0 / 3 -> p + (q - p) * (2.0 / 3 - t) * 6
                else -> p
            }
        }
    }

    private fun isDark(hex: String?): Boolean {
        if (hex == null || hex.length != 6) return false
        val r = hex.substring(0, 2).toInt(16); val g = hex.substring(2, 4).toInt(16); val b = hex.substring(4, 6).toInt(16)
        return (0.299 * r + 0.587 * g + 0.114 * b) < 110
    }

    // ───────────── 레이아웃 / 마스터 ─────────────

    private fun relsOf(path: String): Rels {
        val dir = path.substringBeforeLast('/', "")
        val name = path.substringAfterLast('/')
        return Rels.parse(File(root, "$dir/_rels/$name.rels"), dir)
    }

    private fun loadPart(path: String?): Part? {
        if (path == null) return null
        if (parts.containsKey(path)) return parts[path]
        val f = File(root, path)
        if (!f.exists()) { parts[path] = null; return null }
        val rels = relsOf(path)
        val byIdx = HashMap<String, Rect>()
        val byType = HashMap<String, Rect>()
        var bg: String? = null
        f.inputStream().buffered().use { input ->
            val p = newParser(input)
            var inSp = false; var inSpPr = false; var inBg = false; var inFill = false
            var phType: String? = null; var phIdx: String? = null; var isPh = false
            var x = 0L; var y = 0L; var w = 0L; var h = 0L; var hasX = false
            var clr: ColorBuild? = null
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                when (p.eventType) {
                    XmlPullParser.START_TAG -> when (p.local()) {
                        "sp" -> { inSp = true; isPh = false; phType = null; phIdx = null; hasX = false }
                        "ph" -> if (inSp) { isPh = true; phType = p.attr("type"); phIdx = p.attr("idx") }
                        "spPr" -> inSpPr = true
                        "off" -> if (inSp && inSpPr) { x = p.attr("x")?.toLongOrNull() ?: 0; y = p.attr("y")?.toLongOrNull() ?: 0; hasX = true }
                        "ext" -> if (inSp && inSpPr && p.attr("cx") != null) { w = p.attr("cx")?.toLongOrNull() ?: 0; h = p.attr("cy")?.toLongOrNull() ?: 0 }
                        "bg" -> inBg = true
                        "solidFill" -> if (inBg) inFill = true
                        "srgbClr" -> if (inBg && inFill) clr = p.attr("val")?.takeIf { it.length == 6 }?.let { ColorBuild(it) }
                        "schemeClr" -> if (inBg && inFill) clr = p.attr("val")?.let { schemeColor(it) }?.let { ColorBuild(it) }
                        "lumMod" -> clr?.lumMod = (p.attr("val")?.toDoubleOrNull() ?: 100000.0) / 100000
                        "lumOff" -> clr?.lumOff = (p.attr("val")?.toDoubleOrNull() ?: 0.0) / 100000
                        "tint" -> clr?.tint = (p.attr("val")?.toDoubleOrNull() ?: 100000.0) / 100000
                        "shade" -> clr?.shade = (p.attr("val")?.toDoubleOrNull() ?: 100000.0) / 100000
                        "blip" -> if (inBg) rels[p.attr("embed")]?.let { if (!it.second) bg = "url('x/${it.first}')" }
                    }
                    XmlPullParser.END_TAG -> when (p.local()) {
                        "srgbClr", "schemeClr" -> { clr?.let { if (inBg && bg == null) bg = "#" + it.result() }; clr = null }
                        "solidFill" -> inFill = false
                        "bg" -> inBg = false
                        "spPr" -> inSpPr = false
                        "sp" -> {
                            if (isPh && hasX && w > 0) {
                                val r = Rect(x, y, w, h)
                                phIdx?.let { byIdx[it] = r }
                                byType.putIfAbsent(phType ?: "body", r)
                            }
                            inSp = false
                        }
                    }
                }
            }
        }
        val parent = rels.map.values.firstOrNull { it.first.contains("slideMaster") || (path.contains("slideLayout") && it.first.contains("Master")) }?.first
        val part = Part(byIdx, byType, bg, parent?.takeIf { it != path })
        parts[path] = part
        return part
    }

    // ───────────── 슬라이드 ─────────────

    private class Shape(val kind: String) {
        var x = 0L; var y = 0L; var w = 0L; var h = 0L; var hasXfrm = false
        var rot = 0.0
        var phType: String? = null; var phIdx: String? = null; var isPh = false
        var fill: String? = null
        var img: String? = null
        var anchor: String? = null
        var fontScale = 1.0
        val content = StringBuilder()
        var hasText = false
        var placeholder: String? = null
    }

    private fun renderSlide(path: String): String {
        val rels = relsOf(path)
        val layoutPath = rels.map.values.firstOrNull { it.first.contains("slideLayout") }?.first
        val layout = loadPart(layoutPath)
        val master = loadPart(layout?.parent)

        val shapes = StringBuilder()
        val groups = ArrayList<Group>()
        var bg: String? = null
        var shape: Shape? = null
        var inSpPr = false; var inGrpSpPr = false; var inLn = false; var inBg = false
        var inRPr = false; var inT = false; var inXfrm = false
        var fillTarget = 0 // 1 = 도형 채우기, 2 = 글자색, 3 = 배경
        var clr: ColorBuild? = null
        var textColorDefault = "000000"

        // 문단 상태
        var para: StringBuilder? = null
        var pAlign: String? = null
        var pLvl = 0
        var pBullet: String? = null
        var pBuNone = false
        var pAuto: String? = null
        var pEndSize = 0
        val autoCounters = IntArray(9)
        // 런 상태
        var rSize = 0; var rB = false; var rI = false; var rU = false; var rColor: String? = null
        // 표 상태
        var cell: StringBuilder? = null
        var cellAttrs = ""
        var cellHidden = false

        fun defaultSize(s: Shape): Double = when (s.phType) {
            "ctrTitle" -> 40.0; "title" -> 34.0; "subTitle" -> 22.0
            "dt", "ftr", "sldNum" -> 11.0
            else -> if (s.isPh) 20.0 else 18.0
        }

        fun runText(text: String) {
            val s = shape ?: return
            val sb = para ?: return
            s.hasText = true
            val st = StringBuilder()
            val size = (if (rSize > 0) rSize / 100.0 else defaultSize(s)) * s.fontScale
            st.append("font-size:calc(var(--u)*").append(fmt2(size)).append(");")
            rColor?.let { st.append("color:#").append(it).append(';') }
            if (rB) st.append("font-weight:bold;")
            if (rI) st.append("font-style:italic;")
            if (rU) st.append("text-decoration:underline;")
            sb.append("<span style=\"").append(st).append("\">")
            HtmlWriter.esc(text, sb)
            sb.append("</span>")
        }

        val f = File(root, path)
        f.inputStream().buffered(1 shl 16).use { input ->
            val p = newParser(input)
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                when (p.eventType) {
                    XmlPullParser.START_TAG -> when (p.local()) {
                        "bg" -> inBg = true
                        "grpSp" -> groups.add(Group())
                        "grpSpPr" -> inGrpSpPr = true
                        "sp", "pic", "graphicFrame", "cxnSp" -> { shape = Shape(p.local()); autoCounters.fill(0) }
                        "spPr" -> inSpPr = true
                        "xfrm" -> {
                            inXfrm = true
                            val s = shape
                            if (s != null && (inSpPr || s.kind == "graphicFrame")) s.rot = (p.attr("rot")?.toDoubleOrNull() ?: 0.0) / 60000
                        }
                        "off" -> if (inXfrm) {
                            val x = p.attr("x")?.toLongOrNull() ?: 0; val y = p.attr("y")?.toLongOrNull() ?: 0
                            val s = shape
                            if (inGrpSpPr) groups.lastOrNull()?.let { it.offX = x; it.offY = y }
                            else if (s != null) { s.x = x; s.y = y; s.hasXfrm = true }
                        }
                        "ext" -> if (inXfrm && p.attr("cx") != null) {
                            val cx = p.attr("cx")?.toLongOrNull() ?: 0; val cy = p.attr("cy")?.toLongOrNull() ?: 0
                            val s = shape
                            if (inGrpSpPr) groups.lastOrNull()?.let { it.extX = cx; it.extY = cy }
                            else if (s != null) { s.w = cx; s.h = cy }
                        }
                        "chOff" -> if (inGrpSpPr) groups.lastOrNull()?.let { it.chOffX = p.attr("x")?.toLongOrNull() ?: 0; it.chOffY = p.attr("y")?.toLongOrNull() ?: 0 }
                        "chExt" -> if (inGrpSpPr) groups.lastOrNull()?.let { it.chExtX = p.attr("cx")?.toLongOrNull() ?: 1; it.chExtY = p.attr("cy")?.toLongOrNull() ?: 1 }
                        "ph" -> shape?.let { it.isPh = true; it.phType = p.attr("type"); it.phIdx = p.attr("idx") }
                        "ln" -> inLn = true
                        "solidFill" -> fillTarget = when {
                            inBg -> 3
                            inRPr -> 2
                            inSpPr && !inLn && shape != null -> 1
                            else -> 0
                        }
                        "srgbClr" -> if (fillTarget != 0) clr = p.attr("val")?.takeIf { it.length == 6 }?.let { ColorBuild(it) }
                        "schemeClr" -> if (fillTarget != 0) clr = p.attr("val")?.let { schemeColor(it) }?.let { ColorBuild(it) }
                        "sysClr" -> if (fillTarget != 0) clr = p.attr("lastClr")?.takeIf { it.length == 6 }?.let { ColorBuild(it) }
                        "lumMod" -> clr?.lumMod = (p.attr("val")?.toDoubleOrNull() ?: 100000.0) / 100000
                        "lumOff" -> clr?.lumOff = (p.attr("val")?.toDoubleOrNull() ?: 0.0) / 100000
                        "tint" -> clr?.tint = (p.attr("val")?.toDoubleOrNull() ?: 100000.0) / 100000
                        "shade" -> clr?.shade = (p.attr("val")?.toDoubleOrNull() ?: 100000.0) / 100000
                        "bodyPr" -> shape?.anchor = p.attr("anchor")
                        "normAutofit" -> shape?.let { s -> p.attr("fontScale")?.toDoubleOrNull()?.let { s.fontScale = it / 100000 } }
                        "p" -> if (shape != null) {
                            para = StringBuilder(); pAlign = null; pLvl = 0; pBullet = null; pBuNone = false; pAuto = null; pEndSize = 0
                        }
                        "pPr" -> if (para != null) { pAlign = p.attr("algn"); pLvl = p.attr("lvl")?.toIntOrNull()?.coerceIn(0, 8) ?: 0 }
                        "buNone" -> pBuNone = true
                        "buChar" -> pBullet = p.attr("char")?.let { if (it.isNotEmpty() && it[0].code in 0xF000..0xF0FF) "•" else it }
                        "buAutoNum" -> pAuto = p.attr("type") ?: "arabicPeriod"
                        "r", "fld" -> { rSize = 0; rB = false; rI = false; rU = false; rColor = null }
                        "rPr" -> {
                            inRPr = true
                            p.attr("sz")?.toIntOrNull()?.let { rSize = it }
                            rB = p.attr("b") == "1" || p.attr("b") == "true"
                            rI = p.attr("i") == "1" || p.attr("i") == "true"
                            rU = p.attr("u")?.let { it != "none" } ?: false
                        }
                        "endParaRPr" -> { inRPr = true; p.attr("sz")?.toIntOrNull()?.let { pEndSize = it } }
                        "t" -> inT = true
                        "br" -> para?.append("<br>")
                        "blip" -> shape?.let { s ->
                            rels[p.attr("embed")]?.let { t -> if (!t.second) { if (inBg) bg = "url('x/${t.first}')" else s.img = t.first } }
                        } ?: run { if (inBg) rels[p.attr("embed")]?.let { t -> if (!t.second) bg = "url('x/${t.first}')" } }
                        "graphicData" -> shape?.let { s ->
                            val uri = p.attr("uri") ?: ""
                            if (uri.contains("chart")) s.placeholder = "차트"
                            else if (uri.contains("diagram")) s.placeholder = "SmartArt"
                        }
                        "tbl" -> shape?.content?.append("<table>")
                        "tr" -> shape?.content?.append("<tr>")
                        "tc" -> {
                            cell = StringBuilder()
                            cellHidden = p.attr("hMerge") == "1" || p.attr("vMerge") == "1"
                            val a = StringBuilder()
                            p.attr("gridSpan")?.toIntOrNull()?.takeIf { it > 1 }?.let { a.append(" colspan=\"").append(it).append('"') }
                            p.attr("rowSpan")?.toIntOrNull()?.takeIf { it > 1 }?.let { a.append(" rowspan=\"").append(it).append('"') }
                            cellAttrs = a.toString()
                        }
                        "Fallback", "extLst" -> p.skipSubtree()
                    }
                    XmlPullParser.TEXT -> if (inT) runText(p.text)
                    XmlPullParser.END_TAG -> when (p.local()) {
                        "t" -> inT = false
                        "rPr", "endParaRPr" -> inRPr = false
                        "xfrm" -> inXfrm = false
                        "ln" -> inLn = false
                        "spPr" -> inSpPr = false
                        "grpSpPr" -> inGrpSpPr = false
                        "srgbClr", "schemeClr", "sysClr" -> {
                            val c = clr
                            if (c != null) {
                                val hex = c.result()
                                when (fillTarget) {
                                    1 -> shape?.fill = hex
                                    2 -> rColor = hex
                                    3 -> if (bg == null) bg = "#$hex"
                                }
                            }
                            clr = null
                        }
                        "solidFill" -> fillTarget = 0
                        "bg" -> inBg = false
                        "p" -> {
                            val s = shape
                            val sb = para
                            if (s != null && sb != null) {
                                val target = cell ?: s.content
                                val st = StringBuilder()
                                when (pAlign) { "ctr" -> st.append("text-align:center;"); "r" -> st.append("text-align:right;"); "just" -> st.append("text-align:justify;") }
                                if (pLvl > 0) st.append("margin-left:calc(var(--u)*").append(pLvl * 24).append(");")
                                target.append("<p")
                                if (st.isNotEmpty()) target.append(" style=\"").append(st).append('"')
                                target.append('>')
                                if (sb.isEmpty()) {
                                    val size = (if (pEndSize > 0) pEndSize / 100.0 else defaultSize(s)) * s.fontScale
                                    target.append("<span style=\"font-size:calc(var(--u)*").append(fmt2(size)).append(")\">&nbsp;</span>")
                                } else {
                                    val bodyLike = s.isPh && s.phType in setOf(null, "body", "obj")
                                    val bullet = when {
                                        pBuNone -> null
                                        pAuto != null -> { autoCounters[pLvl]++; for (k in pLvl + 1 until 9) autoCounters[k] = 0; autoLabel(pAuto!!, autoCounters[pLvl]) }
                                        pBullet != null -> pBullet
                                        bodyLike && cell == null -> "•"
                                        else -> null
                                    }
                                    if (bullet != null) { target.append("<span>"); HtmlWriter.esc(bullet, target); target.append("&nbsp;</span>") }
                                    target.append(sb)
                                }
                                target.append("</p>")
                            }
                            para = null
                        }
                        "tc" -> {
                            val c = cell
                            if (c != null && !cellHidden) shape?.content?.append("<td")?.append(cellAttrs)?.append('>')?.append(c)?.append("</td>")
                            cell = null
                        }
                        "tr" -> shape?.content?.append("</tr>")
                        "tbl" -> shape?.content?.append("</table>")
                        "sp", "pic", "graphicFrame", "cxnSp" -> {
                            val s = shape
                            if (s != null) emitShape(s, groups, layout, master, shapes)
                            shape = null
                        }
                        "grpSp" -> groups.removeLastOrNull()
                    }
                }
            }
        }

        val bgCss = bg ?: layout?.bg ?: master?.bg
        if (bgCss != null && bgCss.startsWith("#") && isDark(bgCss.substring(1))) textColorDefault = "FFFFFF"
        val sb = StringBuilder()
        sb.append("<div class=\"slide\" style=\"color:#").append(textColorDefault).append(';')
        if (bgCss != null) {
            if (bgCss.startsWith("url(")) sb.append("background-image:").append(bgCss).append(';')
            else sb.append("background:").append(bgCss).append(';')
        }
        sb.append("\">").append(shapes).append("</div>")
        return sb.toString()
    }

    private fun autoLabel(type: String, n: Int): String {
        val num = when {
            type.startsWith("alphaLc") -> DocxConverter.formatNum(n, "lowerLetter")
            type.startsWith("alphaUc") -> DocxConverter.formatNum(n, "upperLetter")
            type.startsWith("romanLc") -> DocxConverter.formatNum(n, "lowerRoman")
            type.startsWith("romanUc") -> DocxConverter.formatNum(n, "upperRoman")
            type.startsWith("circleNum") -> DocxConverter.formatNum(n, "decimalEnclosedCircle")
            type.startsWith("hangul") || type.startsWith("ea1Kor") -> DocxConverter.formatNum(n, "ganada")
            else -> n.toString()
        }
        return when {
            type.endsWith("ParenBoth") -> "($num)"
            type.endsWith("ParenR") -> "$num)"
            type.endsWith("Period") -> "$num."
            else -> num
        }
    }

    private fun emitShape(s: Shape, groups: List<Group>, layout: Part?, master: Part?, out: StringBuilder) {
        if (s.kind == "cxnSp") return
        var x: Long; var y: Long; var w: Long; var h: Long
        if (s.hasXfrm && s.w > 0) {
            var fx = s.x.toDouble(); var fy = s.y.toDouble(); var fw = s.w.toDouble(); var fh = s.h.toDouble()
            for (g in groups.asReversed()) {
                val kx = if (g.chExtX != 0L) g.extX.toDouble() / g.chExtX else 1.0
                val ky = if (g.chExtY != 0L) g.extY.toDouble() / g.chExtY else 1.0
                fx = g.offX + (fx - g.chOffX) * kx; fy = g.offY + (fy - g.chOffY) * ky
                fw *= kx; fh *= ky
            }
            x = fx.toLong(); y = fy.toLong(); w = fw.toLong(); h = fh.toLong()
        } else {
            val r = inherited(s, layout) ?: inherited(s, master)
            if (r == null) {
                if (!s.hasText && s.img == null) return
                x = slideW / 20; y = slideH / 20; w = slideW * 9 / 10; h = slideH * 9 / 10
            } else { x = r.x; y = r.y; w = r.w; h = r.h }
        }
        val pos = "left:${pct(x, slideW)}%;top:${pct(y, slideH)}%;width:${pct(w, slideW)}%;height:${pct(h, slideH)}%;" +
            if (s.rot != 0.0) "transform:rotate(${fmt1(s.rot)}deg);" else ""
        val img = s.img
        if (img != null && !s.hasText) {
            if (File(root, img).exists()) out.append(imgTag("x/$img", 0, "pic", pos))
            return
        }
        if (s.placeholder != null) {
            out.append("<div class=\"ph\" style=\"").append(pos).append("\">[").append(s.placeholder).append("]</div>")
            return
        }
        if (s.content.isEmpty() && s.fill == null) return
        out.append("<div class=\"sp\" style=\"").append(pos)
        s.fill?.let { out.append("background:#").append(it).append(';') }
        val anchor = s.anchor ?: if (s.phType == "title" || s.phType == "ctrTitle") "ctr" else null
        when (anchor) { "ctr" -> out.append("justify-content:center;"); "b" -> out.append("justify-content:flex-end;") }
        out.append("\">").append(s.content).append("</div>")
    }

    private fun inherited(s: Shape, part: Part?): Rect? {
        if (part == null || !s.isPh) return null
        s.phIdx?.let { idx -> part.byIdx[idx]?.let { return it } }
        val t = s.phType ?: "body"
        return part.byType[t] ?: when (t) {
            "ctrTitle" -> part.byType["title"]
            "subTitle", "obj" -> part.byType["body"]
            else -> null
        }
    }

    private fun pct(v: Long, total: Long) = fmt3(v * 100.0 / total)
}
