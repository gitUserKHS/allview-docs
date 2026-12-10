package com.allview.docs

import androidx.lifecycle.ViewModel
import com.allview.docs.io.DocSource
import com.allview.docs.pdf.PdfEngine
import com.allview.docs.text.EditHistory
import com.allview.docs.text.TextDocument
import java.io.File

/** 화면 회전/재생성에도 대용량 문서를 다시 읽지 않도록 무거운 객체를 보관. */
class DocViewModel : ViewModel() {
    var source: DocSource? = null
    var type: DocType = DocType.UNKNOWN

    // 텍스트
    var textDoc: TextDocument? = null
    val history = EditHistory()
    var textScrollPos = 0
    var textScrollOffset = 0

    // PDF
    var pdf: PdfEngine? = null
    var pdfPage = 0

    // 오피스 변환 결과
    var officeDir: File? = null

    fun replaceTextDoc(doc: TextDocument?) {
        textDoc?.close()
        textDoc = doc
        history.clear()
    }

    override fun onCleared() {
        textDoc?.close()
        textDoc = null
        pdf?.close()
        pdf = null
    }
}
