package com.allview.docs.office

import com.allview.docs.io.ByteSource
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/** OOXML / HWPX(zip) 에서 필요한 항목만 골라 압축 해제. zip-slip 방지. */
object ZipExtract {
    private const val MAX_TOTAL = 3L * 1024 * 1024 * 1024

    fun sanitize(name: String): String? {
        val s = name.replace('\\', '/').trimStart('/')
        if (s.isEmpty() || s.split('/').any { it == ".." }) return null
        return s
    }

    /** 스트림 방식 (임의 접근 불필요). 실패하면 null 반환 → ZipFile 방식으로 재시도 */
    fun extractStream(input: InputStream, dest: File, accept: (String) -> Boolean): Set<String>? {
        val names = HashSet<String>()
        var total = 0L
        try {
            ZipInputStream(BufferedInputStream(input, 1 shl 16)).use { zis ->
                while (true) {
                    val e = zis.nextEntry ?: break
                    if (e.isDirectory) continue
                    val name = sanitize(e.name) ?: continue
                    names.add(name)
                    if (!accept(name)) continue
                    val f = File(dest, name)
                    f.parentFile?.mkdirs()
                    f.outputStream().buffered(1 shl 16).use { os ->
                        val buf = ByteArray(1 shl 16)
                        while (true) {
                            val r = zis.read(buf)
                            if (r < 0) break
                            os.write(buf, 0, r)
                            total += r
                            if (total > MAX_TOTAL) throw IOException("압축 해제 크기 초과")
                        }
                    }
                }
            }
        } catch (e: java.util.zip.ZipException) {
            return null
        }
        return names
    }

    fun extractFile(zip: File, dest: File, accept: (String) -> Boolean): Set<String> {
        val names = HashSet<String>()
        ZipFile(zip).use { zf ->
            val en = zf.entries()
            while (en.hasMoreElements()) {
                val e = en.nextElement()
                if (e.isDirectory) continue
                val name = sanitize(e.name) ?: continue
                names.add(name)
                if (!accept(name)) continue
                val f = File(dest, name)
                f.parentFile?.mkdirs()
                zf.getInputStream(e).use { i -> f.outputStream().buffered().use { i.copyTo(it, 1 shl 16) } }
            }
        }
        return names
    }
}

/** HWP 5 / DOC / PPT 의 원시 deflate(raw) 압축 해제 */
fun inflateRaw(data: ByteArray): ByteArray {
    val input = ByteArray(data.size + 1).also { System.arraycopy(data, 0, it, 0, data.size) } // 더미 바이트
    InflaterInputStream(ByteArrayInputStream(input), Inflater(true), 1 shl 16).use { return it.readBytes() }
}

/**
 * MS 복합 문서(CFB / OLE2) 읽기. HWP 5.x, DOC, PPT 가 이 컨테이너를 쓴다.
 * FAT 만 메모리에 두고 스트림은 필요할 때 섹터 체인을 따라 읽는다.
 */
class CfbReader(private val src: ByteSource) {
    class Entry(val name: String, val type: Int, val start: Int, val size: Long, val left: Int, val right: Int, val child: Int)

    private val sectorSize: Int
    private val miniSectorSize: Int
    private val miniCutoff: Long
    private val fat: IntArray
    private val miniFat: IntArray
    private val entries = ArrayList<Entry>()
    private val paths = HashMap<String, Entry>()
    private val miniChain: IntArray

    init {
        val h = src.readFully(0, 512)
        if (h.size < 512 || le32(h, 0) != 0xE011CFD0.toInt() || le32(h, 4) != 0xE11AB1A1.toInt()) throw IOException("CFB 형식이 아닙니다")
        sectorSize = 1 shl le16(h, 0x1E)
        miniSectorSize = 1 shl le16(h, 0x20)
        val numFat = le32(h, 0x2C)
        val dirStart = le32(h, 0x30)
        miniCutoff = le32(h, 0x38).toLong() and 0xFFFFFFFFL
        val miniFatStart = le32(h, 0x3C)
        var difatNext = le32(h, 0x44)
        val numDifat = le32(h, 0x48)

        // DIFAT → FAT 섹터 목록
        val fatSectors = ArrayList<Int>(numFat.coerceIn(0, 1 shl 20))
        for (i in 0 until 109) {
            val s = le32(h, 0x4C + i * 4)
            if (s >= 0 && fatSectors.size < numFat) fatSectors.add(s)
        }
        var guard = 0
        while (difatNext >= 0 && fatSectors.size < numFat && guard++ <= numDifat + 1) {
            val d = readSector(difatNext)
            val per = sectorSize / 4 - 1
            for (i in 0 until per) {
                val s = le32(d, i * 4)
                if (s >= 0 && fatSectors.size < numFat) fatSectors.add(s)
            }
            difatNext = le32(d, per * 4)
        }
        val per = sectorSize / 4
        fat = IntArray(fatSectors.size * per)
        for ((k, s) in fatSectors.withIndex()) {
            val d = readSector(s)
            for (i in 0 until per) fat[k * per + i] = le32(d, i * 4)
        }
        // 디렉터리
        val dir = readChain(dirStart, Long.MAX_VALUE)
        var off = 0
        while (off + 128 <= dir.size) {
            val nameLen = le16(dir, off + 0x40)
            val name = if (nameLen >= 2) String(dir, off, (nameLen - 2).coerceAtMost(64), Charsets.UTF_16LE) else ""
            val type = dir[off + 0x42].toInt()
            val size = (le32(dir, off + 0x78).toLong() and 0xFFFFFFFFL) or
                (if (sectorSize == 4096) (le32(dir, off + 0x7C).toLong() and 0xFFFFFFFFL) shl 32 else 0L)
            entries.add(Entry(name, type, le32(dir, off + 0x74), size, le32(dir, off + 0x44), le32(dir, off + 0x48), le32(dir, off + 0x4C)))
            off += 128
        }
        miniFat = if (miniFatStart >= 0) {
            val b = readChain(miniFatStart, Long.MAX_VALUE)
            IntArray(b.size / 4) { le32(b, it * 4) }
        } else IntArray(0)
        val root = entries.firstOrNull()
        miniChain = if (root != null && root.start >= 0) chainOf(root.start) else IntArray(0)
        if (root != null) walk(root.child, "", HashSet())
    }

    private fun walk(idx: Int, prefix: String, seen: HashSet<Int>) {
        // 형제는 좌/우 트리로 연결: 반복 + 스택으로 순회 (깊은 재귀 방지)
        val stack = ArrayDeque<Int>()
        if (idx >= 0) stack.addLast(idx)
        while (stack.isNotEmpty()) {
            val i = stack.removeLast()
            if (i < 0 || i >= entries.size || !seen.add(i)) continue
            val e = entries[i]
            val path = if (prefix.isEmpty()) e.name else "$prefix/${e.name}"
            paths[path] = e
            if (e.left >= 0) stack.addLast(e.left)
            if (e.right >= 0) stack.addLast(e.right)
            if (e.type == 1 && e.child >= 0) walk(e.child, path, seen)
        }
    }

    fun entry(path: String): Entry? = paths[path] ?: paths.entries.firstOrNull { it.key.equals(path, true) }?.value
    fun list(): Set<String> = paths.keys

    private fun sectorOffset(s: Int) = (s.toLong() + 1) * sectorSize

    private fun readSector(s: Int): ByteArray = src.readFully(sectorOffset(s), sectorSize)

    private fun chainOf(start: Int): IntArray {
        val out = ArrayList<Int>()
        var s = start
        var guard = 0
        while (s >= 0 && s < fat.size && guard++ < fat.size) { out.add(s); s = fat[s] }
        return out.toIntArray()
    }

    private fun readChain(start: Int, limit: Long): ByteArray {
        val chain = chainOf(start)
        val total = minOf(chain.size.toLong() * sectorSize, limit).toInt()
        val out = ByteArray(total)
        var pos = 0
        for (s in chain) {
            if (pos >= total) break
            val n = minOf(sectorSize, total - pos)
            src.read(sectorOffset(s), out, pos, n)
            pos += n
        }
        return out
    }

    /** 스트림 전체 읽기 */
    fun read(e: Entry): ByteArray {
        if (e.size > Int.MAX_VALUE - 64) throw IOException("스트림이 너무 큽니다")
        if (e.size < miniCutoff && e.type != 5) {
            val out = ByteArray(e.size.toInt())
            var pos = 0
            var s = e.start
            var guard = 0
            val ratio = sectorSize / miniSectorSize
            while (s >= 0 && pos < out.size && guard++ < miniFat.size + 1) {
                val miniOff = s.toLong() * miniSectorSize
                val sectorIdx = (miniOff / sectorSize).toInt()
                if (sectorIdx >= miniChain.size) break
                val within = (miniOff % sectorSize).toInt()
                val n = minOf(miniSectorSize, out.size - pos)
                src.read(sectorOffset(miniChain[sectorIdx]) + within, out, pos, n)
                pos += n
                s = if (s < miniFat.size) miniFat[s] else -2
                if (ratio <= 0) break
            }
            return out
        }
        return readChain(e.start, e.size)
    }

    /** 대용량 스트림 임의 위치 읽기 (DOC 본문 등) */
    inner class RandomReader(e: Entry) {
        private val chain = chainOf(e.start)
        val size = e.size
        fun read(pos: Long, dst: ByteArray, off: Int, len: Int): Int {
            var p = pos
            var o = off
            var remaining = minOf(len.toLong(), size - pos).toInt()
            var total = 0
            while (remaining > 0) {
                val idx = (p / sectorSize).toInt()
                if (idx >= chain.size) break
                val within = (p % sectorSize).toInt()
                val n = minOf(sectorSize - within, remaining)
                src.read(sectorOffset(chain[idx]) + within, dst, o, n)
                p += n; o += n; remaining -= n; total += n
            }
            return total
        }
    }

    fun randomReader(e: Entry): RandomReader? = if (e.size >= miniCutoff) RandomReader(e) else null

    companion object {
        fun le16(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
        fun le32(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)
    }
}
