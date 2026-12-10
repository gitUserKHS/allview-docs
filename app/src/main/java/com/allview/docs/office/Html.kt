package com.allview.docs.office

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.InputStream

/** 변환 결과 HTML 을 파일로 스트리밍 출력 (문서 전체를 메모리에 만들지 않음). */
class HtmlWriter(file: File) : Closeable {
    private val w: BufferedWriter = file.bufferedWriter(Charsets.UTF_8, 1 shl 16)

    fun raw(s: CharSequence) { w.append(s) }

    fun begin(title: String, extraCss: String = "") {
        w.append("<!DOCTYPE html><html lang=\"ko\"><head><meta charset=\"utf-8\">")
        w.append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1, minimum-scale=0.5, maximum-scale=6\">")
        w.append("<title>").append(esc(title)).append("</title><style>").append(BASE_CSS).append(extraCss).append("</style></head><body>")
    }

    fun end() { w.append("</body></html>") }

    override fun close() { w.close() }

    companion object {
        const val BASE_CSS = """
:root{color-scheme:light}
html{-webkit-text-size-adjust:100%}
body{margin:0;background:#e6e8ec;color:#1d1d1f;font-family:'Noto Sans KR',Roboto,sans-serif;word-wrap:break-word;overflow-wrap:anywhere}
.page{background:#fff;margin:8px;padding:20px 18px;border-radius:6px;box-shadow:0 1px 3px rgba(0,0,0,.18);line-height:1.6;font-size:15px}
section.cv{content-visibility:auto;contain-intrinsic-size:auto 1500px}
p{margin:0 0 .35em;min-height:1em}
h1,h2,h3,h4,h5,h6{margin:.7em 0 .35em;line-height:1.3}
.tw{overflow-x:auto;margin:.5em 0}
table{border-collapse:collapse}
td,th{border:1px solid #b8bcc4;padding:4px 6px;vertical-align:top;min-width:2em}
td p{margin:0}
img{max-width:100%;height:auto}
hr.pb{border:none;border-top:2px dashed #c8ccd4;margin:1.4em 0}
.ph{display:inline-block;color:#8a8f99;font-size:.85em;border:1px dashed #c8ccd4;padding:2px 6px;border-radius:4px}
.note{color:#8a8f99;font-size:13px;text-align:center;padding:10px}
.nb{display:inline-block;min-width:1.4em}
.sl{color:#6b6f7a;font-size:12px;margin:14px 12px 4px}
"""

        fun esc(s: CharSequence): String {
            val sb = StringBuilder(s.length + 16)
            esc(s, sb)
            return sb.toString()
        }

        fun esc(s: CharSequence, sb: StringBuilder) {
            for (c in s) when (c) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                else -> sb.append(c)
            }
        }

        val IMAGE_EXT = setOf("png", "jpg", "jpeg", "gif", "bmp", "webp", "svg")
    }
}

/**
 * 문단/표가 중첩되는(표 안의 문단, 문단 안의 표·글상자) 문서를 스트리밍으로 HTML 화.
 * 최상위 블록이 끝날 때마다 파일로 내보내고, 일정 블록마다 content-visibility 섹션으로 나눠
 * WebView 가 화면 밖 내용을 그리지 않게 한다.
 */
class FlowBuilder(private val out: HtmlWriter, private val blocksPerSection: Int = 40) {
    class Para {
        val sb = StringBuilder()
        val after = StringBuilder()
        var tag = "p"
        var style: String? = null
        var prefix: String? = null
    }

    class Cell { val sb = StringBuilder() }

    private val stack = ArrayList<Any>()
    private val block = StringBuilder()
    private var blocks = 0
    private var tableDepth = 0

    fun target(): StringBuilder = when (val t = stack.lastOrNull()) {
        is Para -> t.after
        is Cell -> t.sb
        else -> block
    }

    fun para(): Para? = stack.lastOrNull() as? Para

    /** 문단 내부(런 텍스트)가 들어갈 곳. 문단이 없으면 상위 대상. */
    fun inline(): StringBuilder = para()?.sb ?: target()

    fun beginPara(): Para = Para().also { stack.add(it) }

    fun endPara() {
        val p = stack.removeLastOrNull() as? Para ?: return
        val t = target()
        t.append('<').append(p.tag)
        p.style?.let { t.append(" style=\"").append(it).append('"') }
        t.append('>')
        p.prefix?.let { t.append("<span class=\"nb\">"); HtmlWriter.esc(it, t); t.append("</span> ") }
        if (p.sb.isEmpty() && p.prefix == null) t.append("<br>") else t.append(p.sb)
        t.append("</").append(p.tag).append('>')
        t.append(p.after)
        maybeFlush()
    }

    fun beginTable() { target().append("<div class=\"tw\"><table>"); tableDepth++ }
    fun endTable() { target().append("</table></div>"); tableDepth--; maybeFlush() }
    fun beginRow() = target().append("<tr>")
    fun endRow() = target().append("</tr>")
    fun beginCell(): Cell = Cell().also { stack.add(it) }

    fun endCell(attrs: String = "") {
        val c = stack.removeLastOrNull() as? Cell ?: return
        val t = target()
        t.append("<td").append(attrs).append('>')
        if (c.sb.isEmpty()) t.append("&nbsp;") else t.append(c.sb)
        t.append("</td>")
    }

    fun rawBlock(html: String) { target().append(html); maybeFlush() }

    private fun maybeFlush() {
        if (stack.isNotEmpty() || tableDepth > 0 || block.isEmpty()) return
        out.raw(block)
        block.setLength(0)
        if (++blocks % blocksPerSection == 0) out.raw("</section><section class=\"cv\">")
    }

    /** 남은 내용 강제 출력 (깨진 문서 대비) */
    fun finish() {
        while (stack.isNotEmpty()) {
            when (stack.last()) {
                is Para -> endPara()
                is Cell -> endCell()
            }
        }
        if (block.isNotEmpty()) { out.raw(block); block.setLength(0) }
    }
}

// ───────────────────────── XML 도우미 ─────────────────────────

fun newParser(input: InputStream): XmlPullParser {
    val p = Xml.newPullParser()
    p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
    // 손상되거나 비표준인 XML(따옴표 없는 속성 등)도 최대한 읽는다
    try { p.setFeature("http://xmlpull.org/v1/doc/features.html#relaxed", true) } catch (_: Exception) {}
    p.setInput(input, null)
    return p
}

/** 접두사(w:, a:, hp: …)를 뗀 태그 이름 */
fun XmlPullParser.local(): String {
    val n = name ?: return ""
    val i = n.indexOf(':')
    return if (i < 0) n else n.substring(i + 1)
}

/** 접두사 무시하고 속성 찾기 */
fun XmlPullParser.attr(local: String): String? {
    for (i in 0 until attributeCount) {
        val n = getAttributeName(i)
        if (n == local) return getAttributeValue(i)
        val k = n.length - local.length
        if (k > 0 && n[k - 1] == ':' && n.regionMatches(k, local, 0, local.length)) return getAttributeValue(i)
    }
    return null
}

fun XmlPullParser.skipSubtree() {
    var depth = 1
    while (depth > 0) {
        when (next()) {
            XmlPullParser.START_TAG -> depth++
            XmlPullParser.END_TAG -> depth--
            XmlPullParser.END_DOCUMENT -> return
        }
    }
}

/** OPC 관계(.rels) 파일 파싱: Id → (Target 경로, 외부 링크 여부) */
class Rels(val map: Map<String, Pair<String, Boolean>>) {
    operator fun get(id: String?): Pair<String, Boolean>? = id?.let { map[it] }

    companion object {
        fun parse(file: File, baseDir: String): Rels {
            val m = HashMap<String, Pair<String, Boolean>>()
            if (!file.exists()) return Rels(m)
            file.inputStream().buffered().use { input ->
                val p = newParser(input)
                while (p.next() != XmlPullParser.END_DOCUMENT) {
                    if (p.eventType == XmlPullParser.START_TAG && p.local() == "Relationship") {
                        val id = p.attr("Id") ?: continue
                        val target = p.attr("Target") ?: continue
                        val external = p.attr("TargetMode") == "External"
                        m[id] = (if (external) target else resolvePath(baseDir, target)) to external
                    }
                }
            }
            return Rels(m)
        }

        /** "word/" + "../media/x.png" 같은 상대 경로 정규화 */
        fun resolvePath(baseDir: String, target: String): String {
            val t = target.replace('\\', '/')
            val parts = ArrayList<String>()
            if (!t.startsWith("/")) parts.addAll(baseDir.split('/').filter { it.isNotEmpty() })
            for (seg in t.split('/')) {
                when (seg) {
                    "", "." -> {}
                    ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
                    else -> parts.add(seg)
                }
            }
            return parts.joinToString("/")
        }
    }
}

fun imgTag(src: String, widthPx: Int = 0, cls: String? = null, style: String? = null): String {
    val ext = src.substringAfterLast('.', "").lowercase()
    if (ext !in HtmlWriter.IMAGE_EXT) return "<span class=\"ph\">[그림: ${HtmlWriter.esc(ext.uppercase())}]</span>"
    val sb = StringBuilder("<img loading=\"lazy\" decoding=\"async\" src=\"")
    HtmlWriter.esc(src.split('/').joinToString("/") { android.net.Uri.encode(it) }, sb)
    sb.append('"')
    if (cls != null) sb.append(" class=\"").append(cls).append('"')
    val st = buildString {
        if (widthPx > 0) append("width:").append(widthPx).append("px;")
        if (style != null) append(style)
    }
    if (st.isNotEmpty()) sb.append(" style=\"").append(st).append('"')
    sb.append(" alt=\"\">")
    return sb.toString()
}

/** CSS 용 숫자 포맷 (로케일과 무관하게 소수점은 '.') */
fun fmt1(v: Double): String = String.format(java.util.Locale.US, "%.1f", v)
fun fmt2(v: Double): String = String.format(java.util.Locale.US, "%.2f", v)
fun fmt3(v: Double): String = String.format(java.util.Locale.US, "%.3f", v)
