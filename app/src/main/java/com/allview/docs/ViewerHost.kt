package com.allview.docs

import com.allview.docs.io.DocSource

/** 프래그먼트가 액티비티에 요청하는 기능 */
interface ViewerHost {
    fun setSubtitle(text: CharSequence?)
    fun onSourceChanged(source: DocSource)
    fun setFullscreen(on: Boolean)
    fun isFullscreen(): Boolean
    /** 문서 표시 준비 완료 → 처음 열 때 마지막 읽은 위치 복원 */
    fun onDocumentReady()
}
