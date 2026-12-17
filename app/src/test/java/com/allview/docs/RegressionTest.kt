package com.allview.docs

import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.text.Spanned
import android.text.style.ReplacementSpan
import com.allview.docs.text.Markdown
import com.allview.docs.text.MarkdownMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RegressionTest {

    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    // ── 최근 파일 / 책갈피 손상 데이터 ──

    @Test
    fun recentFiles_survivesCorruptJson() {
        ctx.getSharedPreferences("allview", Context.MODE_PRIVATE).edit()
            .putString("recent", "{not json").commit()
        assertEquals(emptyList<RecentFiles.Item>(), RecentFiles.list(ctx))
    }

    @Test
    fun recentFiles_survivesWrongType() {
        ctx.getSharedPreferences("allview", Context.MODE_PRIVATE).edit()
            .putInt("recent", 42).commit()
        assertEquals(emptyList<RecentFiles.Item>(), RecentFiles.list(ctx))
    }

    @Test
    fun recentFiles_skipsBrokenItemsOnly() {
        val good = """{"u":"content://docs/a.md","n":"a.md","t":"MARKDOWN","s":10,"m":1}"""
        ctx.getSharedPreferences("allview", Context.MODE_PRIVATE).edit()
            .putString("recent", "[$good,{\"n\":\"no-uri\"},123]").commit()
        val items = RecentFiles.list(ctx)
        assertEquals(1, items.size)
        assertEquals("a.md", items[0].name)
    }

    @Test
    fun bookmarks_survivesCorruptData() {
        val uri = Uri.parse("content://docs/a.md")
        ctx.getSharedPreferences("bookmarks", Context.MODE_PRIVATE).edit()
            .putInt(uri.toString(), 7).commit()
        assertEquals(Bookmarks.Entry(null, emptyList()), Bookmarks.get(ctx, uri))

        ctx.getSharedPreferences("bookmarks", Context.MODE_PRIVATE).edit()
            .putString(uri.toString(), """{"marks":[{"p":3,"l":"줄 4","t":1},42]}""").commit()
        assertEquals(1, Bookmarks.get(ctx, uri).marks.size)
    }

    // ── LaTeX ──

    @Test
    fun markdownMath_normalizesSingleDollar() {
        assertEquals("값은 \$\$x^2\$\$ 이다", MarkdownMath.normalize("값은 \$x^2\$ 이다"))
        assertEquals("\$\$x\$\$", MarkdownMath.normalize("\$\$x\$\$"))
        // 금액 표기와 코드 안의 $ 는 건드리지 않는다
        assertEquals("가격 \$5 와 \$10", MarkdownMath.normalize("가격 \$5 와 \$10"))
        assertEquals("`\$x\$`", MarkdownMath.normalize("`\$x\$`"))
        assertEquals("```\n\$x\$\n```", MarkdownMath.normalize("```\n\$x\$\n```"))
    }

    @Test
    fun latex_inlineAndBlock_becomeSpans() {
        val markwon = Markdown.create(ctx, 48f, Color.BLACK)
        val inline = Markdown.render(markwon, "수식 \$x^2 + y^2\$ 끝") as Spanned
        assertTrue(
            "inline latex span missing: ${inline.getSpans(0, inline.length, Any::class.java).toList()}",
            inline.getSpans(0, inline.length, ReplacementSpan::class.java).isNotEmpty()
        )
        // span 아래 원문은 남지만 화면에는 drawable 로 대체되어 보인다
        val span = inline.getSpans(0, inline.length, ReplacementSpan::class.java).first()
        assertTrue(inline.subSequence(inline.getSpanStart(span), inline.getSpanEnd(span)).contains("x^2"))

        val block = Markdown.render(markwon, "\$\$\n\\frac{1}{2}\n\$\$") as Spanned
        assertTrue(
            "block latex span missing",
            block.getSpans(0, block.length, ReplacementSpan::class.java).isNotEmpty()
        )
    }
}
