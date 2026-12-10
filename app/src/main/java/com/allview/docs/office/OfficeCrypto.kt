package com.allview.docs.office

import android.util.Base64
import com.allview.docs.office.CfbReader.Companion.le16
import com.allview.docs.office.CfbReader.Companion.le32
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** 비밀번호가 필요한 문서. [wrong] 이면 입력한 비밀번호가 틀린 것 */
class PasswordRequiredException(val wrong: Boolean) :
    IOException(if (wrong) "비밀번호가 올바르지 않습니다" else "암호로 보호된 문서입니다")

/**
 * 암호화된 OOXML(DOCX/PPTX) 복호화 — MS-OFFCRYPTO.
 * 암호화된 문서는 CFB 컨테이너 안에 EncryptionInfo + EncryptedPackage(원래 ZIP) 스트림으로 저장된다.
 *  - Agile (Office 2010+, v4.4): SHA-512 등 + AES-CBC, 4096 바이트 세그먼트
 *  - Standard (Office 2007, vX.2): SHA-1 50000회 + AES-ECB
 * 복호화된 ZIP 은 호출자가 지정한 파일로 스트리밍 기록 (메모리에 통째로 올리지 않음).
 */
object OfficeCrypto {

    fun isEncrypted(cfb: CfbReader) = cfb.entry("EncryptionInfo") != null && cfb.entry("EncryptedPackage") != null

    /** 비밀번호가 틀리면 PasswordRequiredException(wrong = true) */
    fun decrypt(cfb: CfbReader, password: String, out: File) {
        val info = cfb.read(cfb.entry("EncryptionInfo")!!)
        val pkg = cfb.entry("EncryptedPackage")!!
        if (info.size < 8) throw IOException("EncryptionInfo 가 손상되었습니다")
        val major = le16(info, 0)
        val minor = le16(info, 2)
        when {
            major == 4 && minor == 4 -> agile(info, cfb, pkg, password, out)
            minor == 2 && major in 2..4 -> standard(info, cfb, pkg, password, out)
            else -> throw IOException("지원하지 않는 암호화 방식입니다 ($major.$minor)")
        }
    }

    // ───────────────────────── Agile ─────────────────────────

    private val BLK_VERIFIER_INPUT = byteArrayOf(0xfe.toByte(), 0xa7.toByte(), 0xd2.toByte(), 0x76, 0x3b, 0x4b, 0x9e.toByte(), 0x79)
    private val BLK_VERIFIER_VALUE = byteArrayOf(0xd7.toByte(), 0xaa.toByte(), 0x0f, 0x6d, 0x30, 0x61, 0x34, 0x4e)
    private val BLK_KEY = byteArrayOf(0x14, 0x6e, 0x0b, 0xe7.toByte(), 0xab.toByte(), 0xac.toByte(), 0xd0.toByte(), 0xd6.toByte())

    private class Params(val attrs: Map<String, String>) {
        fun b64(k: String): ByteArray = Base64.decode(attrs[k] ?: throw IOException("암호화 정보에 $k 가 없습니다"), Base64.DEFAULT)
        fun int(k: String, def: Int) = attrs[k]?.toIntOrNull() ?: def
        val hashAlg get() = digestName(attrs["hashAlgorithm"] ?: "SHA1")
        val cipher get() = attrs["cipherAlgorithm"] ?: "AES"
    }

    private fun digestName(n: String) = when (n.uppercase().replace("-", "")) {
        "SHA1" -> "SHA-1"
        "SHA256" -> "SHA-256"
        "SHA384" -> "SHA-384"
        "SHA512" -> "SHA-512"
        "MD5" -> "MD5"
        else -> throw IOException("지원하지 않는 해시 알고리즘: $n")
    }

    private fun agile(info: ByteArray, cfb: CfbReader, pkg: CfbReader.Entry, password: String, out: File) {
        var keyData: Params? = null
        var encKey: Params? = null
        val p = newParser(info.inputStream(8, info.size - 8))
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            if (p.eventType != XmlPullParser.START_TAG) continue
            val attrs = HashMap<String, String>()
            for (i in 0 until p.attributeCount) attrs[p.getAttributeName(i).substringAfter(':')] = p.getAttributeValue(i)
            when (p.local()) {
                "keyData" -> keyData = Params(attrs)
                // 비밀번호 키 암호화기 (인증서 방식은 spinCount 가 없음)
                "encryptedKey" -> if (attrs.containsKey("spinCount") && encKey == null) encKey = Params(attrs)
            }
        }
        val kd = keyData ?: throw IOException("keyData 가 없습니다")
        val ek = encKey ?: throw IOException("비밀번호 방식 암호화가 아닙니다")
        if (!ek.cipher.equals("AES", true) || !kd.cipher.equals("AES", true)) throw IOException("AES 외 암호는 지원하지 않습니다")

        val md = MessageDigest.getInstance(ek.hashAlg)
        val salt = ek.b64("saltValue")
        val spin = ek.int("spinCount", 100000)
        val keyBytes = ek.int("keyBits", 256) / 8
        val blockSize = ek.int("blockSize", 16)
        val pw = password.toByteArray(Charsets.UTF_16LE)

        md.update(salt); md.update(pw)
        var h = md.digest()
        val iter = ByteArray(4)
        for (i in 0 until spin) {
            putLe32(iter, 0, i)
            md.update(iter); md.update(h)
            h = md.digest()
        }
        fun derive(block: ByteArray): ByteArray {
            md.update(h); md.update(block)
            return fit(md.digest(), keyBytes, 0x36)
        }
        val iv = fit(salt, blockSize, 0x36)
        val cbc = Cipher.getInstance("AES/CBC/NoPadding")
        fun dec(key: ByteArray, data: ByteArray): ByteArray {
            cbc.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            return cbc.doFinal(data)
        }

        val verifierInput = dec(derive(BLK_VERIFIER_INPUT), ek.b64("encryptedVerifierHashInput")).copyOf(ek.int("saltSize", salt.size))
        val expected = md.digest(verifierInput)
        val actual = dec(derive(BLK_VERIFIER_VALUE), ek.b64("encryptedVerifierHashValue")).copyOf(expected.size)
        if (!MessageDigest.isEqual(expected, actual)) throw PasswordRequiredException(wrong = true)
        val secret = dec(derive(BLK_KEY), ek.b64("encryptedKeyValue")).copyOf(kd.int("keyBits", 256) / 8)

        // 패키지: 8바이트 원본 크기 + 4096 바이트 세그먼트, 세그먼트마다 IV = H(keyData.salt + 세그먼트 번호)
        val kdMd = MessageDigest.getInstance(kd.hashAlg)
        val kdSalt = kd.b64("saltValue")
        val kdBlock = kd.int("blockSize", 16)
        val key = SecretKeySpec(secret, "AES")
        streamPackage(cfb, pkg, out) { seg, data, len ->
            putLe32(iter, 0, seg)
            kdMd.update(kdSalt); kdMd.update(iter)
            cbc.init(Cipher.DECRYPT_MODE, key, IvParameterSpec(fit(kdMd.digest(), kdBlock, 0x36)))
            cbc.doFinal(data, 0, len)
        }
    }

    // ───────────────────────── Standard ─────────────────────────

    private fun standard(info: ByteArray, cfb: CfbReader, pkg: CfbReader.Entry, password: String, out: File) {
        val headerSize = le32(info, 8)
        val h = 12
        if (headerSize < 32 || h + headerSize + 4 > info.size) throw IOException("EncryptionInfo 가 손상되었습니다")
        val algId = le32(info, h + 8)
        var keyBits = le32(info, h + 16)
        if (algId != 0 && algId !in 0x660E..0x6610) throw IOException("AES 외 암호(RC4 등)는 지원하지 않습니다")
        if (keyBits == 0) keyBits = 128
        val v = h + headerSize
        val saltSize = le32(info, v)
        val salt = info.copyOfRange(v + 4, v + 4 + saltSize)
        val encVerifier = info.copyOfRange(v + 4 + saltSize, v + 20 + saltSize)
        val hashSize = le32(info, v + 20 + saltSize)
        val encHash = info.copyOfRange(v + 24 + saltSize, minOf(info.size, v + 24 + saltSize + 32))

        val sha1 = MessageDigest.getInstance("SHA-1")
        sha1.update(salt); sha1.update(password.toByteArray(Charsets.UTF_16LE))
        var hh = sha1.digest()
        val iter = ByteArray(4)
        for (i in 0 until 50000) {
            putLe32(iter, 0, i)
            sha1.update(iter); sha1.update(hh)
            hh = sha1.digest()
        }
        putLe32(iter, 0, 0)
        sha1.update(hh); sha1.update(iter)
        val hf = sha1.digest()
        val b1 = ByteArray(64) { 0x36 }
        val b2 = ByteArray(64) { 0x5c }
        for (i in hf.indices) { b1[i] = (b1[i].toInt() xor hf[i].toInt()).toByte(); b2[i] = (b2[i].toInt() xor hf[i].toInt()).toByte() }
        val key = SecretKeySpec((sha1.digest(b1) + sha1.digest(b2)).copyOf(keyBits / 8), "AES")

        val ecb = Cipher.getInstance("AES/ECB/NoPadding")
        ecb.init(Cipher.DECRYPT_MODE, key)
        val verifier = ecb.doFinal(encVerifier)
        val vh = ecb.doFinal(encHash).copyOf(hashSize.coerceIn(1, 32))
        if (!MessageDigest.isEqual(sha1.digest(verifier).copyOf(vh.size), vh)) throw PasswordRequiredException(wrong = true)

        ecb.init(Cipher.DECRYPT_MODE, key)
        streamPackage(cfb, pkg, out) { _, data, len -> ecb.update(data, 0, len) ?: ByteArray(0) }
    }

    // ───────────────────────── 공통 ─────────────────────────

    /** EncryptedPackage 를 4096 바이트 세그먼트 단위로 읽어 복호화하고 원본 크기만큼 기록 */
    private inline fun streamPackage(cfb: CfbReader, pkg: CfbReader.Entry, out: File, decrypt: (seg: Int, data: ByteArray, len: Int) -> ByteArray) {
        val rr = cfb.randomReader(pkg)
        val small = if (rr == null) cfb.read(pkg) else null
        val readAt: (Long, ByteArray, Int) -> Int = { pos, buf, len ->
            if (rr != null) rr.read(pos, buf, 0, len)
            else {
                val all = small!!
                val n = minOf(len.toLong(), all.size - pos).toInt().coerceAtLeast(0)
                System.arraycopy(all, pos.toInt(), buf, 0, n)
                n
            }
        }
        val head = ByteArray(8)
        if (readAt(0, head, 8) < 8) throw IOException("EncryptedPackage 가 손상되었습니다")
        val plainSize = (le32(head, 0).toLong() and 0xFFFFFFFFL) or (le32(head, 4).toLong() shl 32)
        if (plainSize < 0 || plainSize > pkg.size) throw IOException("EncryptedPackage 크기가 올바르지 않습니다")
        val buf = ByteArray(4096)
        var pos = 8L
        var written = 0L
        var seg = 0
        out.outputStream().buffered(1 shl 16).use { os ->
            while (written < plainSize && pos < pkg.size) {
                var n = readAt(pos, buf, minOf(4096L, pkg.size - pos).toInt())
                if (n <= 0) break
                pos += n
                n -= n % 16 // AES 블록 경계
                if (n == 0) break
                val plain = decrypt(seg++, buf, n)
                val take = minOf(plain.size.toLong(), plainSize - written).toInt()
                os.write(plain, 0, take)
                written += take
            }
        }
        if (written < plainSize) throw IOException("암호화된 패키지가 잘렸습니다")
    }

    private fun fit(b: ByteArray, len: Int, pad: Int): ByteArray =
        if (b.size >= len) b.copyOf(len) else ByteArray(len) { if (it < b.size) b[it] else pad.toByte() }

    private fun putLe32(b: ByteArray, o: Int, v: Int) {
        b[o] = v.toByte(); b[o + 1] = (v ushr 8).toByte(); b[o + 2] = (v ushr 16).toByte(); b[o + 3] = (v ushr 24).toByte()
    }
}
