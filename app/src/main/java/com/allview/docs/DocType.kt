package com.allview.docs

import com.allview.docs.io.ByteSource
import com.allview.docs.office.CfbReader

enum class DocType(val label: String, val badgeColor: Int) {
    PDF("PDF", 0xFFE53935.toInt()),
    TEXT("TXT", 0xFF546E7A.toInt()),
    MARKDOWN("MD", 0xFF6D4C41.toInt()),
    HTML("HTML", 0xFFF4511E.toInt()),
    DOCX("DOCX", 0xFF1E88E5.toInt()),
    DOC("DOC", 0xFF1565C0.toInt()),
    PPTX("PPTX", 0xFFD84315.toInt()),
    PPT("PPT", 0xFFBF360C.toInt()),
    HWP("HWP", 0xFF00897B.toInt()),
    HWPX("HWPX", 0xFF00796B.toInt()),
    UNKNOWN("?", 0xFF757575.toInt());

    val isText get() = this == TEXT || this == MARKDOWN || this == HTML
    val isOffice get() = this == DOCX || this == DOC || this == PPTX || this == PPT || this == HWP || this == HWPX

    companion object {
        private val textExt = hashSetOf(
            "txt", "text", "log", "csv", "tsv", "json", "jsonl", "xml", "yaml", "yml", "ini", "conf", "cfg",
            "properties", "java", "kt", "kts", "py", "js", "mjs", "ts", "tsx", "jsx", "c", "h", "cc", "cpp",
            "hpp", "cs", "go", "rs", "rb", "php", "sh", "bash", "zsh", "bat", "ps1", "sql", "css", "scss",
            "gradle", "toml", "srt", "smi", "vtt", "tex", "rst", "adoc", "env", "gitignore", "lua", "swift",
            "dart", "r", "m", "pl", "vue", "svelte", "nfo", "diz", "rtf"
        )

        fun fromName(name: String?, mime: String?): DocType {
            val ext = name?.substringAfterLast('.', "")?.lowercase().orEmpty()
            when (ext) {
                "pdf" -> return PDF
                "md", "markdown", "mdown", "mkd", "mkdn", "mdx" -> return MARKDOWN
                "html", "htm", "xhtml", "shtml", "mhtml" -> return HTML
                "docx", "docm", "dotx" -> return DOCX
                "doc", "dot" -> return DOC
                "pptx", "pptm", "ppsx", "potx" -> return PPTX
                "ppt", "pps", "pot" -> return PPT
                "hwp" -> return HWP
                "hwpx", "hwtx" -> return HWPX
            }
            if (ext in textExt) return TEXT
            val m = mime?.lowercase().orEmpty()
            return when {
                m == "application/pdf" -> PDF
                m == "text/markdown" || m == "text/x-markdown" -> MARKDOWN
                m == "text/html" || m == "application/xhtml+xml" -> HTML
                m.contains("wordprocessingml") -> DOCX
                m == "application/msword" -> DOC
                m.contains("presentationml") -> PPTX
                m == "application/vnd.ms-powerpoint" -> PPT
                m.contains("hwp+zip") || m.contains("hwpx") -> HWPX
                m.contains("hwp") -> HWP
                m.startsWith("text/") || m == "application/json" || m == "application/xml" -> TEXT
                else -> UNKNOWN
            }
        }

        /** 확장자를 믿을 수 없을 때 파일 앞부분(매직 넘버)으로 판별. */
        fun sniff(src: ByteSource): DocType {
            val head = ByteArray(8192)
            val n = src.read(0, head, 0, head.size)
            if (n <= 0) return TEXT
            if (n >= 5 && head[0] == '%'.code.toByte() && head[1] == 'P'.code.toByte() &&
                head[2] == 'D'.code.toByte() && head[3] == 'F'.code.toByte()
            ) return PDF
            if (n >= 8 && (head[0].toInt() and 0xFF) == 0xD0 && (head[1].toInt() and 0xFF) == 0xCF &&
                (head[2].toInt() and 0xFF) == 0x11 && (head[3].toInt() and 0xFF) == 0xE0
            ) {
                return try {
                    val cfb = CfbReader(src)
                    when {
                        cfb.entry("FileHeader") != null -> HWP
                        cfb.entry("WordDocument") != null -> DOC
                        cfb.entry("PowerPoint Document") != null -> PPT
                        // 암호화된 DOCX/PPTX: 실제 종류는 복호화 후에 판별
                        cfb.entry("EncryptedPackage") != null -> DOCX
                        else -> UNKNOWN
                    }
                } catch (e: Exception) {
                    UNKNOWN
                }
            }
            if (n >= 4 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()) {
                val s = String(head, 0, n, Charsets.ISO_8859_1)
                return when {
                    s.contains("hwp+zip") || s.contains("Contents/") -> HWPX
                    s.contains("word/") -> DOCX
                    s.contains("ppt/") -> PPTX
                    else -> UNKNOWN
                }
            }
            // NUL 바이트가 거의 없으면 텍스트로 간주 (UTF-16 은 BOM 으로 판별)
            if (n >= 2 && ((head[0].toInt() and 0xFF) == 0xFF && (head[1].toInt() and 0xFF) == 0xFE ||
                        (head[0].toInt() and 0xFF) == 0xFE && (head[1].toInt() and 0xFF) == 0xFF)
            ) return TEXT
            var zeros = 0
            for (i in 0 until n) if (head[i].toInt() == 0) zeros++
            if (zeros > n / 50) return UNKNOWN
            val s = String(head, 0, minOf(n, 2048), Charsets.ISO_8859_1).lowercase()
            if (s.contains("<!doctype html") || s.contains("<html")) return HTML
            return TEXT
        }
    }
}
