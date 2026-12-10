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
    /** 암호 문서 복호화 결과 (캐시 아님) → 화면을 닫을 때 삭제 */
    var officeTemp = false
    /** 암호 문서 비밀번호: 메모리에만 두고 디스크에 저장하지 않음 ("다시 변환" 용) */
    var password: String? = null

    /** 처음 열 때 마지막 읽은 위치로 한 번만 이동하기 위한 플래그 */
    var positionRestored = false

    fun replaceTextDoc(doc: TextDocument?) {
        textDoc?.close()
        textDoc = doc
        history.clear()
    }

    override fun onCleared() {
        if (officeTemp) officeDir?.let { d -> Thread { d.deleteRecursively() }.start() }
        officeDir = null
        password = null
        textDoc?.close()
        textDoc = null
        pdf?.close()
        pdf = null
    }
}
