package com.allview.docs.text

/**
 * Markwon ext-latex 는 인라인 수식을 `$$...$$` 로만 인식한다.
 * 일반적인 마크다운 문서에서 널리 쓰는 `$...$` 표기를 `$$...$$` 로 바꿔
 * 수식이 LaTeX 원문 그대로 보이지 않게 한다.
 *
 * 코드 펜스/인라인 코드 안의 `$`, 이스케이프된 `\$`, 금액 표기(`$5`)는 건드리지 않는다.
 */
object MarkdownMath {

    fun normalize(src: String): String {
        if ('$' !in src) return src
        val out = StringBuilder(src.length + 16)
        var i = 0
        val n = src.length
        var inFence = false
        var fenceMarker = ""
        while (i < n) {
            // 줄 단위 코드 펜스 추적
            if (i == 0 || src[i - 1] == '\n') {
                val lineEnd = src.indexOf('\n', i).let { if (it < 0) n else it }
                val trimmed = src.substring(i, lineEnd).trimStart()
                val marker = when {
                    trimmed.startsWith("```") -> "```"
                    trimmed.startsWith("~~~") -> "~~~"
                    else -> null
                }
                if (marker != null) {
                    if (!inFence) { inFence = true; fenceMarker = marker }
                    else if (marker == fenceMarker) inFence = false
                    out.append(src, i, lineEnd)
                    i = lineEnd
                    continue
                }
            }
            if (inFence) {
                val lineEnd = src.indexOf('\n', i).let { if (it < 0) n else it + 1 }
                out.append(src, i, lineEnd)
                i = lineEnd
                continue
            }
            val c = src[i]
            when {
                c == '\\' && i + 1 < n -> { out.append(src, i, i + 2); i += 2 }
                c == '`' -> {
                    // 인라인 코드 스팬은 통째로 복사
                    var j = i
                    while (j < n && src[j] == '`') j++
                    val ticks = src.substring(i, j)
                    val close = src.indexOf(ticks, j)
                    if (close < 0) { out.append(ticks); i = j }
                    else { out.append(src, i, close + ticks.length); i = close + ticks.length }
                }
                c == '$' && i + 1 < n && src[i + 1] == '$' -> {
                    // 이미 $$...$$ 형태면 그대로 복사
                    val close = src.indexOf("$$", i + 2)
                    if (close < 0) { out.append(src, i, n); i = n }
                    else { out.append(src, i, close + 2); i = close + 2 }
                }
                c == '$' -> {
                    val close = findInlineClose(src, i)
                    if (close < 0) { out.append(c); i++ }
                    else {
                        out.append("$$").append(src, i + 1, close).append("$$")
                        i = close + 1
                    }
                }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }

    /**
     * 여는 `$` 위치 [open] 에 대응하는 닫는 `$` 를 같은 줄에서 찾는다.
     * 금액 표기 오인을 막기 위해 여는 쪽 뒤 공백, 닫는 쪽 앞 공백,
     * 닫는 쪽 뒤 숫자, 빈 수식은 수식으로 보지 않는다.
     */
    private fun findInlineClose(src: String, open: Int): Int {
        val n = src.length
        if (open + 1 >= n) return -1
        val first = src[open + 1]
        if (first.isWhitespace() || first == '$') return -1
        var j = open + 1
        while (j < n) {
            val c = src[j]
            if (c == '\n') return -1
            if (c == '\\') { j += 2; continue }
            if (c == '$') {
                if (j == open + 1) return -1 // 빈 수식
                if (src[j - 1].isWhitespace()) return -1
                if (j + 1 < n && src[j + 1].isDigit()) return -1 // $5...$10 금액 표기
                return j
            }
            j++
        }
        return -1
    }
}
