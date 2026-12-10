package com.allview.docs.io

import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * 임의 위치 읽기가 가능한 바이트 소스. FileChannel 의 위치 지정 읽기(pread)를 사용하므로
 * 여러 스레드에서 동시에 읽어도 안전하다.
 */
interface ByteSource : Closeable {
    val size: Long
    fun read(pos: Long, dst: ByteArray, off: Int, len: Int): Int

    fun readFully(pos: Long, len: Int): ByteArray {
        val b = ByteArray(len)
        val n = read(pos, b, 0, len)
        return if (n == len) b else b.copyOf(maxOf(n, 0))
    }
}

class ChannelSource(private val channel: FileChannel, private val owner: Closeable) : ByteSource {
    override val size: Long = channel.size()

    override fun read(pos: Long, dst: ByteArray, off: Int, len: Int): Int {
        if (pos >= size || len <= 0) return 0
        val bb = ByteBuffer.wrap(dst, off, len)
        var total = 0
        while (bb.hasRemaining()) {
            val r = channel.read(bb, pos + total)
            if (r <= 0) break
            total += r
        }
        return total
    }

    override fun close() {
        try { channel.close() } catch (_: Exception) {}
        try { owner.close() } catch (_: Exception) {}
    }

    companion object {
        fun of(pfd: ParcelFileDescriptor): ChannelSource {
            val fis = FileInputStream(pfd.fileDescriptor)
            return ChannelSource(fis.channel, Closeable { fis.close(); pfd.close() })
        }

        fun of(file: File): ChannelSource {
            val raf = RandomAccessFile(file, "r")
            return ChannelSource(raf.channel, raf)
        }
    }
}

/** 성장 가능한 원시 배열 (박싱 없이 대용량 인덱스 저장). */
class LongList(cap: Int = 1024) {
    var data = LongArray(cap); private set
    var size = 0; private set
    fun add(v: Long) {
        if (size == data.size) data = data.copyOf(data.size * 2)
        data[size++] = v
    }
    fun removeLast() { if (size > 0) size-- }
    fun last() = data[size - 1]
    fun toArray(): LongArray = data.copyOf(size)
}

class IntList(cap: Int = 1024) {
    var data = IntArray(cap); private set
    var size = 0; private set
    fun add(v: Int) {
        if (size == data.size) data = data.copyOf(data.size * 2)
        data[size++] = v
    }
    operator fun get(i: Int) = data[i]
    fun toArray(): IntArray = data.copyOf(size)
}
