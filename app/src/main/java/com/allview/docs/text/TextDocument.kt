package com.allview.docs.text

import android.util.LruCache
import com.allview.docs.io.ByteSource
import com.allview.docs.io.ChannelSource
import com.allview.docs.io.IntList
import com.allview.docs.io.LongList
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.charset.Charset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

enum class TextKind { PLAIN, MARKDOWN, HTML }

/**
 * 대용량 텍스트 문서 모델.
 *
 * 파일 전체를 메모리에 올리지 않고, 줄 경계에 맞춘 "청크"(약 16KB) 단위로 바이트 오프셋 인덱스만 만든다.
 * - 화면에는 보이는 청크만 디코딩(LRU 캐시)
 * - 편집된 청크만 문자열로 보관 (나머지는 원본 바이트 그대로)
 * - 저장 시 수정되지 않은 청크는 바이트 그대로 복사 → 인코딩/줄바꿈이 원본 그대로 보존됨
 * - 저장과 동시에 새 인덱스를 계산하므로 재스캔이 필요 없음
 */
class TextDocument private constructor(
    private val workDir: File,
    val kind: TextKind,
    initialSource: ByteSource,
    val charset: Charset,
    private val csKind: Int,
    val bom: ByteArray,
    val crlf: Boolean,
    index: Index,
) : Closeable {

    class Index(val starts: LongArray, val lines: IntArray)
    data class Match(val chunk: Int, val start: Int, val end: Int)

    private val lock = ReentrantReadWriteLock()
    private var src: ByteSource = initialSource
    private var workingFile: File? = null
    @Volatile private var starts: LongArray = index.starts
    @Volatile private var lineCounts: IntArray = index.lines

    private val modified = ConcurrentHashMap<Int, String>()
    private val cache = object : LruCache<Int, String>(6_000_000) {
        override fun sizeOf(key: Int, value: String) = value.length + 16
    }

    /** 저장 전까지 원본 URI 에 반영되지 않은 변경(모두 바꾸기 등)이 백킹 파일에 있음 */
    @Volatile var unsavedBacking = false; private set
    /** 청크 구조가 바뀔 때(저장/모두 바꾸기) 증가 */
    @Volatile var structureVersion = 0; private set
    @Volatile private var editStamp = 0
    private var linePrefix: IntArray? = null
    private var linePrefixStamp = -1

    val chunkCount: Int get() = starts.size - 1
    val isDirty: Boolean get() = modified.isNotEmpty() || unsavedBacking
    val totalBytes: Long get() = starts[starts.size - 1]

    fun chunkBytes(i: Int): Long {
        val s = starts
        return if (i in 0 until s.size - 1) s[i + 1] - s[i] else 0
    }

    fun isModified(i: Int) = modified.containsKey(i)

    /** 청크 텍스트 (\r\n 은 \n 으로 정규화). 캐시에 저장. */
    fun getText(i: Int): String {
        modified[i]?.let { return it }
        return lock.read {
            if (i < 0 || i >= chunkCount) return@read ""
            cache.get(i) ?: decodeRawLocked(i).also { cache.put(i, it) }
        }
    }

    /** 검색처럼 훑기만 하는 경우: 캐시를 오염시키지 않음. */
    private fun peekText(i: Int): String {
        modified[i]?.let { return it }
        return lock.read {
            if (i < 0 || i >= chunkCount) return@read ""
            cache.get(i) ?: decodeRawLocked(i)
        }
    }

    private fun decodeRawLocked(i: Int): String {
        val s = starts
        val a = s[i]
        val len = (s[i + 1] - a).toInt()
        if (len <= 0) return ""
        val b = src.readFully(a, len)
        val str = String(b, charset)
        return if (str.indexOf('\r') >= 0) str.replace("\r\n", "\n") else str
    }

    fun setText(i: Int, text: String) {
        modified[i] = text
        editStamp++
    }

    // ───────────────────────── 줄 번호 ─────────────────────────

    @Synchronized
    private fun prefix(): IntArray {
        val stamp = editStamp + structureVersion * 1_000_003
        linePrefix?.let { if (linePrefixStamp == stamp) return it }
        val lc = lineCounts
        val n = lc.size
        val p = IntArray(n + 1)
        for (i in 0 until n) {
            val m = modified[i]
            p[i + 1] = p[i] + (m?.let { countNl(it) } ?: lc[i])
        }
        linePrefix = p
        linePrefixStamp = stamp
        return p
    }

    fun firstLineOf(chunk: Int): Int {
        val p = prefix()
        return p[chunk.coerceIn(0, p.size - 1)]
    }

    fun totalLines(): Int = prefix().last() + 1

    /** 0 기반 줄 번호 → 해당 줄을 포함하는 청크 */
    fun chunkOfLine(line: Int): Int {
        val p = prefix()
        var lo = 0
        var hi = p.size - 2
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (p[mid] <= line) lo = mid else hi = mid - 1
        }
        return lo.coerceAtLeast(0)
    }

    // ───────────────────────── 검색 ─────────────────────────

    fun find(q: String, fromChunk: Int, fromOffset: Int, forward: Boolean, ignoreCase: Boolean, isActive: () -> Boolean): Match? {
        val n = chunkCount
        if (n == 0 || q.isEmpty()) return null
        val start = fromChunk.coerceIn(0, n - 1)
        for (step in 0..n) {
            if (!isActive()) return null
            val c = if (forward) (start + step) % n else ((start - step) % n + n) % n
            val t = peekText(c)
            val idx = if (forward) {
                t.indexOf(q, if (step == 0) fromOffset.coerceIn(0, t.length) else 0, ignoreCase)
            } else {
                val from = if (step == 0) fromOffset - 1 else t.length
                if (from < 0) -1 else t.lastIndexOf(q, from, ignoreCase)
            }
            if (idx >= 0) return Match(c, idx, idx + q.length)
        }
        return null
    }

    // ───────────────────────── 저장 ─────────────────────────

    private class Collector(oldCount: Int, private val base: Long) {
        val starts = LongList(maxOf(16, oldCount + 8))
        val lines = IntList(maxOf(16, oldCount + 8))
        val map = IntArray(oldCount) { -1 }
        fun add(pos: Long, nl: Int, old: Int) {
            if (map[old] < 0) map[old] = starts.size
            starts.add(pos); lines.add(nl)
        }
        fun finish(end: Long): Index {
            if (starts.size == 0) { starts.add(base); lines.add(0) }
            starts.add(end)
            // 사라진 청크는 직전 청크로 매핑
            var last = 0
            for (i in map.indices) if (map[i] < 0) map[i] = last else last = map[i]
            return Index(starts.toArray(), lines.toArray())
        }
    }

    private fun writeLocked(
        out: OutputStream,
        col: Collector?,
        progress: (Float) -> Unit,
        transform: ((String) -> String?)? = null,
    ): Index? {
        val st = starts
        val n = st.size - 1
        var pos = 0L
        if (bom.isNotEmpty()) { out.write(bom); pos += bom.size }
        val buf = ByteArray(1 shl 16)
        for (i in 0 until n) {
            var text: String? = modified[i]
            if (transform != null) transform(text ?: decodeRawLocked(i))?.let { text = it }
            val t = text
            if (t == null) {
                var p = st[i]
                val end = st[i + 1]
                if (end > p) {
                    while (p < end) {
                        val r = src.read(p, buf, 0, minOf(buf.size.toLong(), end - p).toInt())
                        if (r <= 0) throw IOException("읽기 실패")
                        out.write(buf, 0, r)
                        p += r
                    }
                    col?.add(pos, lineCounts[i], i)
                    pos += end - st[i]
                }
            } else {
                for (piece in splitText(t)) {
                    val bytes = encode(piece)
                    out.write(bytes)
                    col?.add(pos, countNl(piece), i)
                    pos += bytes.size
                }
            }
            if ((i and 63) == 0) progress(i.toFloat() / n)
        }
        return col?.finish(pos)
    }

    /** 현재 내용(편집 포함)을 스트림으로 출력 — HTML 미리보기 등에 사용 */
    fun writeTo(out: OutputStream) = lock.read { writeLocked(out, null, {}) }

    /**
     * 임시 파일에 먼저 쓰고 → 대상에 복사 → 임시 파일을 새 백킹 파일로 교체.
     * @return 이전 청크 번호 → 새 청크 번호 매핑
     */
    fun save(openOut: () -> OutputStream, progress: (Float) -> Unit): IntArray {
        workDir.mkdirs()
        val tmp = File(workDir, "w${System.nanoTime()}.tmp")
        var idx: Index? = null
        var col: Collector? = null
        try {
            lock.read {
                val c = Collector(chunkCount, bom.size.toLong())
                col = c
                FileOutputStream(tmp).use { fos ->
                    val bos = BufferedOutputStream(fos, 1 shl 18)
                    idx = writeLocked(bos, c, { progress(it * 0.8f) })
                    bos.flush()
                }
            }
            openOut().use { os -> tmp.inputStream().use { it.copyTo(os, 1 shl 18) } }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
        progress(1f)
        swap(tmp, idx!!, unsaved = false)
        return col!!.map
    }

    /** 대용량 파일 전체 "모두 바꾸기" — 스트리밍으로 새 작업 파일 생성. */
    fun replaceAll(q: String, repl: String, ignoreCase: Boolean, progress: (Float) -> Unit): Pair<Int, IntArray> {
        workDir.mkdirs()
        val tmp = File(workDir, "r${System.nanoTime()}.tmp")
        var count = 0
        var col: Collector? = null
        var idx: Index? = null
        try {
            lock.read {
                val c = Collector(chunkCount, bom.size.toLong())
                col = c
                FileOutputStream(tmp).use { fos ->
                    val bos = BufferedOutputStream(fos, 1 shl 18)
                    idx = writeLocked(bos, c, progress) { s ->
                        val k = countOccurrences(s, q, ignoreCase)
                        if (k == 0) null else { count += k; s.replace(q, repl, ignoreCase) }
                    }
                    bos.flush()
                }
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
        if (count == 0) { tmp.delete(); return 0 to IntArray(0) }
        swap(tmp, idx!!, unsaved = true)
        return count to col!!.map
    }

    private fun swap(tmp: File, idx: Index, unsaved: Boolean) {
        lock.write {
            val old = src
            val oldWork = workingFile
            src = ChannelSource.of(tmp)
            workingFile = tmp
            starts = idx.starts
            lineCounts = idx.lines
            modified.clear()
            cache.evictAll()
            unsavedBacking = unsaved
            structureVersion++
            try { old.close() } catch (_: Exception) {}
            oldWork?.delete()
        }
    }

    override fun close() {
        lock.write {
            try { src.close() } catch (_: Exception) {}
            workingFile?.delete()
            cache.evictAll()
        }
    }

    // ───────────────────────── 내부 도우미 ─────────────────────────

    private fun encode(s: String): ByteArray =
        (if (crlf) s.replace("\n", "\r\n") else s).toByteArray(charset)

    private val md = kind == TextKind.MARKDOWN

    /** 편집으로 커진 청크를 다시 적당한 크기로 분할 */
    private fun splitText(t: String): List<String> {
        val len = t.length
        if (len == 0) return emptyList()
        if (len <= TARGET_CHARS * 2) return listOf(t)
        val out = ArrayList<String>()
        var start = 0
        var i = 0
        var inFence = false
        var inMath = false
        val soft = if (md) MD_SOFT_CHARS else TARGET_CHARS
        val hard = if (md) MD_HARD_CHARS else HARD_CHARS
        while (i < len) {
            val nl = t.indexOf('\n', i)
            val lineEnd = if (nl < 0) len else nl + 1
            if (lineEnd - start > hard) {
                if (i > start) { out.add(t.substring(start, i)); start = i; continue }
                var cut = start + hard
                if (Character.isHighSurrogate(t[cut - 1])) cut--
                out.add(t.substring(start, cut)); start = cut; i = cut
                continue
            }
            var blank = true
            var fence = false
            if (md) {
                var k = i
                while (k < lineEnd && (t[k] == ' ' || t[k] == '\t')) k++
                if (k + 2 < lineEnd && (t[k] == '`' || t[k] == '~') && t[k + 1] == t[k] && t[k + 2] == t[k]) fence = true
                while (k < lineEnd) { val ch = t[k]; if (ch != ' ' && ch != '\t' && ch != '\n' && ch != '\r') { blank = false; break }; k++ }
                if (fence) inFence = !inFence
                if (!inFence) {
                    val trimmed = t.substring(i, lineEnd).trim()
                    if (inMath) { if (trimmed.contains("$$")) inMath = false }
                    else if (trimmed.startsWith("$$") && trimmed.indexOf("$$", 2) < 0) inMath = true
                }
            }
            val size = lineEnd - start
            if (size >= TARGET_CHARS && (!md || (blank && !inFence && !inMath) || (size >= soft && !inMath))) {
                out.add(t.substring(start, lineEnd)); start = lineEnd
            }
            i = lineEnd
        }
        if (start < len) out.add(t.substring(start))
        return out
    }

    companion object {
        const val CS_UTF8 = 0
        const val CS_CP949 = 1
        const val CS_UTF16LE = 2
        const val CS_UTF16BE = 3
        const val CS_SINGLE = 4

        private const val TXT_TARGET = 16 * 1024
        private const val TXT_HARD = 32 * 1024
        private const val MD_TARGET = 16 * 1024
        private const val MD_SOFT = 128 * 1024
        private const val MD_HARD = 160 * 1024
        private const val TARGET_CHARS = 12_000
        private const val HARD_CHARS = 24_000
        private const val MD_SOFT_CHARS = 100_000
        private const val MD_HARD_CHARS = 120_000

        val CP949: Charset by lazy {
            for (n in arrayOf("x-windows-949", "windows-949", "MS949", "EUC-KR")) {
                try { if (Charset.isSupported(n)) return@lazy Charset.forName(n) } catch (_: Exception) {}
            }
            Charsets.UTF_8
        }

        /** 사용자가 고를 수 있는 인코딩 */
        val choices: List<Pair<String, () -> Charset>> = listOf(
            "UTF-8" to { Charsets.UTF_8 },
            "EUC-KR / CP949 (한국어)" to { CP949 },
            "UTF-16 LE" to { Charsets.UTF_16LE },
            "UTF-16 BE" to { Charsets.UTF_16BE },
            "ISO-8859-1 (Latin-1)" to { Charsets.ISO_8859_1 },
        )

        fun countNl(s: String): Int {
            var c = 0
            var i = s.indexOf('\n')
            while (i >= 0) { c++; i = s.indexOf('\n', i + 1) }
            return c
        }

        fun countOccurrences(s: String, q: String, ic: Boolean): Int {
            if (q.isEmpty()) return 0
            var c = 0
            var i = s.indexOf(q, 0, ic)
            while (i >= 0) { c++; i = s.indexOf(q, i + q.length, ic) }
            return c
        }

        private fun kindOf(cs: Charset): Int {
            val n = cs.name().lowercase()
            return when {
                n == "utf-8" -> CS_UTF8
                n.contains("949") || n.contains("euc-kr") || n.contains("ks_c") -> CS_CP949
                n == "utf-16le" -> CS_UTF16LE
                n == "utf-16be" -> CS_UTF16BE
                else -> CS_SINGLE
            }
        }

        fun open(src: ByteSource, workDir: File, kind: TextKind, forced: Charset?, progress: (Float) -> Unit): TextDocument {
            val head = src.readFully(0, minOf(src.size, 65536L).toInt())
            val (cs, bomLen) = detect(head, forced)
            val ck = kindOf(cs)
            val crlf = detectCrlf(head, bomLen, ck)
            val index = buildIndex(src, bomLen.toLong(), ck, kind == TextKind.MARKDOWN, progress)
            return TextDocument(workDir, kind, src, cs, ck, head.copyOf(bomLen), crlf, index)
        }

        /** 새 빈 문서 */
        fun empty(src: ByteSource, workDir: File, kind: TextKind): TextDocument =
            open(src, workDir, kind, Charsets.UTF_8) {}

        private fun detect(h: ByteArray, forced: Charset?): Pair<Charset, Int> {
            val n = h.size
            val b0 = if (n > 0) h[0].toInt() and 0xFF else -1
            val b1 = if (n > 1) h[1].toInt() and 0xFF else -1
            val b2 = if (n > 2) h[2].toInt() and 0xFF else -1
            val bom = when {
                b0 == 0xEF && b1 == 0xBB && b2 == 0xBF -> Charsets.UTF_8 to 3
                b0 == 0xFF && b1 == 0xFE -> Charsets.UTF_16LE to 2
                b0 == 0xFE && b1 == 0xFF -> Charsets.UTF_16BE to 2
                else -> null
            }
            if (forced != null) {
                val bl = if (bom != null && bom.first == forced) bom.second else 0
                return forced to bl
            }
            if (bom != null) return bom
            // BOM 없는 UTF-16 추정: 짝/홀 위치의 0 바이트 비율
            if (n >= 64) {
                var evenZero = 0; var oddZero = 0
                var i = 0
                while (i + 1 < n) { if (h[i].toInt() == 0) evenZero++; if (h[i + 1].toInt() == 0) oddZero++; i += 2 }
                val half = n / 2
                if (oddZero > half * 0.4 && evenZero < half * 0.05) return Charsets.UTF_16LE to 0
                if (evenZero > half * 0.4 && oddZero < half * 0.05) return Charsets.UTF_16BE to 0
            }
            return if (isValidUtf8(h)) Charsets.UTF_8 to 0 else CP949 to 0
        }

        /** 엄격한 UTF-8 검사 (끝에서 잘린 시퀀스는 허용) */
        private fun isValidUtf8(b: ByteArray): Boolean {
            var i = 0
            val n = b.size
            while (i < n) {
                val c = b[i].toInt() and 0xFF
                val need = when {
                    c < 0x80 -> 0
                    c in 0xC2..0xDF -> 1
                    c in 0xE0..0xEF -> 2
                    c in 0xF0..0xF4 -> 3
                    else -> return false
                }
                if (i + need >= n) return true
                for (k in 1..need) if ((b[i + k].toInt() and 0xC0) != 0x80) return false
                i += need + 1
            }
            return true
        }

        private fun detectCrlf(h: ByteArray, from: Int, ck: Int): Boolean {
            val step = if (ck == CS_UTF16LE || ck == CS_UTF16BE) 2 else 1
            var i = from
            var prev = -1
            while (i + step - 1 < h.size) {
                val u = unit(h, i, ck)
                if (u == 0x0A) return prev == 0x0D
                prev = u
                i += step
            }
            return false
        }

        @Suppress("NOTHING_TO_INLINE")
        private inline fun unit(b: ByteArray, i: Int, ck: Int): Int = when (ck) {
            CS_UTF16LE -> (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)
            CS_UTF16BE -> ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
            else -> b[i].toInt() and 0xFF
        }

        /**
         * 줄 경계 청크 인덱스 생성. 1MB 버퍼로 순차 스캔 (1GB 기준 수 초).
         * 마크다운은 코드 펜스 밖의 빈 줄에서만 자르므로 블록 요소가 청크 사이에서 깨지지 않는다.
         */
        private fun buildIndex(src: ByteSource, from: Long, ck: Int, markdown: Boolean, progress: (Float) -> Unit): Index {
            val total = src.size
            val startsL = LongList(maxOf(16, (total / TXT_TARGET).toInt() + 16))
            val linesL = IntList(maxOf(16, (total / TXT_TARGET).toInt() + 16))
            val target = if (markdown) MD_TARGET else TXT_TARGET
            val soft = if (markdown) MD_SOFT else TXT_TARGET
            val hard = if (markdown) MD_HARD else TXT_HARD
            val step = if (ck == CS_UTF16LE || ck == CS_UTF16BE) 2 else 1
            val buf = ByteArray(1 shl 20)

            var chunkStart = from
            var linesInChunk = 0
            startsL.add(from)
            var lineBlank = true
            var lead = true
            var fenceCh = 0
            var fenceRun = 0
            var fenceLine = false
            var inFence = false
            var inMath = false
            var dollarRun = 0
            var lineDollarPairs = 0
            var linePrefixDollars = 0
            var linePrefixDone = false
            var expectTrail = false
            var prev = -1
            var bufPos = from
            var lastReport = 0L

            while (bufPos < total) {
                val want = minOf(buf.size.toLong(), total - bufPos).toInt()
                val got = src.read(bufPos, buf, 0, want)
                if (got <= 0) break
                val limit = got - (got % step)
                if (limit == 0) break
                var i = 0
                while (i < limit) {
                    val u = when (step) {
                        1 -> buf[i].toInt() and 0xFF
                        else -> unit(buf, i, ck)
                    }
                    val abs = bufPos + i
                    if (abs - chunkStart >= hard) {
                        val ok = prev != 0x0D && when (ck) {
                            CS_UTF8 -> (u and 0xC0) != 0x80
                            CS_CP949 -> !expectTrail
                            CS_UTF16LE, CS_UTF16BE -> prev !in 0xD800..0xDBFF
                            else -> true
                        }
                        if (ok) {
                            linesL.add(linesInChunk); startsL.add(abs)
                            chunkStart = abs; linesInChunk = 0
                        }
                    }
                    if (ck == CS_CP949) expectTrail = if (expectTrail) false else u >= 0x81
                    if (u == 0x0A) {
                        linesInChunk++
                        if (markdown && fenceLine) inFence = !inFence
                        if (markdown && !inFence) {
                            if (dollarRun >= 2) lineDollarPairs += dollarRun / 2
                            // $$ 블록 안에서는 청크를 자르지 않는다 (닫는 줄 뒤에서는 허용)
                            if (inMath) { if (lineDollarPairs >= 1) inMath = false }
                            else if (linePrefixDollars >= 2 && lineDollarPairs == 1) inMath = true
                        }
                        val next = abs + step
                        val size = next - chunkStart
                        if (size >= target && (!markdown || ((size >= soft || (lineBlank && !inFence)) && !inMath))) {
                            linesL.add(linesInChunk); startsL.add(next)
                            chunkStart = next; linesInChunk = 0
                        }
                        lineBlank = true; lead = true; fenceCh = 0; fenceRun = 0; fenceLine = false
                        dollarRun = 0; lineDollarPairs = 0; linePrefixDollars = 0; linePrefixDone = false
                    } else if (markdown) {
                        if (!inFence) {
                            if (u == 0x24) dollarRun++
                            else { if (dollarRun >= 2) lineDollarPairs += dollarRun / 2; dollarRun = 0 }
                            if (!linePrefixDone) {
                                when {
                                    u == 0x20 || u == 0x09 || u == 0x0D -> {}
                                    u == 0x24 && linePrefixDollars < 2 -> linePrefixDollars++
                                    else -> linePrefixDone = true
                                }
                                if (linePrefixDollars >= 2) linePrefixDone = true
                            }
                        }
                        if (u != 0x20 && u != 0x09 && u != 0x0D) {
                            lineBlank = false
                            if (lead) {
                                lead = false
                                if (u == 0x60 || u == 0x7E) { fenceCh = u; fenceRun = 1 }
                            } else if (fenceCh != 0 && fenceRun > 0) {
                                if (u == fenceCh) { fenceRun++; if (fenceRun >= 3) fenceLine = true } else fenceRun = -1
                            }
                        } else if (!lead && fenceRun > 0) fenceRun = -1
                    }
                    prev = u
                    i += step
                }
                bufPos += limit
                if (bufPos - lastReport > (8 shl 20)) { lastReport = bufPos; progress(bufPos.toFloat() / total) }
            }
            if (startsL.size > 1 && startsL.last() == total) startsL.removeLast() else linesL.add(linesInChunk)
            startsL.add(total)
            return Index(startsL.toArray(), linesL.toArray())
        }
    }
}
