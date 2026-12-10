package com.allview.docs

import com.allview.docs.io.DocSource

/** 프래그먼트가 액티비티에 요청하는 기능 */
interface ViewerHost {
    fun setSubtitle(text: CharSequence?)
    fun onSourceChanged(source: DocSource)
    fun setFullscreen(on: Boolean)
    fun isFullscreen(): Boolean
}
