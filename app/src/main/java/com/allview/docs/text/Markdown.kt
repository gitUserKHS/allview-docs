package com.allview.docs.text

import android.content.Context
import androidx.core.text.PrecomputedTextCompat
import androidx.core.widget.TextViewCompat
import io.noties.markwon.Markwon
import io.noties.markwon.ext.latex.JLatexMathPlugin
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin
import io.noties.markwon.ext.tables.TablePlugin
import io.noties.markwon.ext.tasklist.TaskListPlugin
import io.noties.markwon.inlineparser.MarkwonInlineParserPlugin
import io.noties.markwon.linkify.LinkifyPlugin

/** 마크다운 미리보기용 Markwon 구성. 수식 크기는 [textSizePx] 를 따르므로 글자 크기 변경 시 재생성해야 한다. */
object Markdown {

    fun create(ctx: Context, textSizePx: Float, textColor: Int): Markwon =
        Markwon.builder(ctx)
            .usePlugin(MarkwonInlineParserPlugin.create())
            .usePlugin(StrikethroughPlugin.create())
            .usePlugin(TablePlugin.create(ctx))
            .usePlugin(TaskListPlugin.create(ctx))
            .usePlugin(LinkifyPlugin.create())
            .usePlugin(JLatexMathPlugin.create(textSizePx) { builder ->
                builder.inlinesEnabled(true)
                builder.theme().textColor(textColor)
            })
            .textSetter { textView, markdown, bufferType, onComplete ->
                if (markdown is PrecomputedTextCompat) {
                    try { TextViewCompat.setPrecomputedText(textView, markdown) } catch (_: Exception) { textView.text = markdown }
                } else textView.setText(markdown, bufferType)
                onComplete.run()
            }
            .build()

    /** `$...$` 표기를 Markwon 이 인식하는 형태로 바꾼 뒤 렌더링한다. */
    fun render(markwon: Markwon, markdown: String): CharSequence =
        markwon.toMarkdown(MarkdownMath.normalize(markdown))
}
