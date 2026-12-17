package com.allview.docs

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

/**
 * 문서별 읽은 위치 + 책갈피 저장소.
 *
 * 위치 [Mark.pos] 의 의미는 문서 종류마다 다르다.
 *  - 텍스트/마크다운/HTML: 줄 번호 (0부터)
 *  - PDF: 페이지 번호 (0부터)
 *  - 오피스/한글: 문서 전체 대비 스크롤 비율 (0.0 ~ 1.0)
 * 키는 URI 이므로 파일을 편집해도 책갈피가 유지된다.
 */
object Bookmarks {
    data class Mark(val pos: Double, val label: String, val time: Long, val note: String = "")
    data class Entry(val last: Mark?, val marks: List<Mark>)

    private const val PREFS = "bookmarks"
    private const val MAX_DOCS = 300
    private const val MAX_MARKS = 200

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun get(ctx: Context, uri: Uri): Entry {
        val raw = runCatching { prefs(ctx).getString(uri.toString(), null) }.getOrNull()
            ?: return Entry(null, emptyList())
        val o = runCatching { JSONObject(raw) }.getOrNull() ?: return Entry(null, emptyList())
        val last = o.optJSONObject("last")?.let { runCatching { markOf(it) }.getOrNull() }
        val arr = o.optJSONArray("marks") ?: JSONArray()
        val marks = (0 until arr.length()).mapNotNull { i ->
            runCatching { markOf(arr.getJSONObject(i)) }.getOrNull()
        }
        return Entry(last, marks)
    }

    fun last(ctx: Context, uri: Uri): Mark? = get(ctx, uri).last

    fun setLast(ctx: Context, uri: Uri, mark: Mark) = save(ctx, uri, get(ctx, uri).copy(last = mark))

    fun add(ctx: Context, uri: Uri, mark: Mark) {
        val e = get(ctx, uri)
        // 같은 위치 중복 방지
        val rest = e.marks.filter { it.pos != mark.pos }
        save(ctx, uri, e.copy(marks = (rest + mark).sortedBy { it.pos }.takeLast(MAX_MARKS)))
    }

    fun remove(ctx: Context, uri: Uri, mark: Mark) {
        val e = get(ctx, uri)
        save(ctx, uri, e.copy(marks = e.marks.filter { it != mark }))
    }

    fun forget(ctx: Context, uri: Uri) = prefs(ctx).edit().remove(uri.toString()).apply()

    fun clearAll(ctx: Context) = prefs(ctx).edit().clear().apply()

    private fun save(ctx: Context, uri: Uri, e: Entry) {
        val o = JSONObject()
        e.last?.let { o.put("last", json(it)) }
        o.put("marks", JSONArray().apply { e.marks.forEach { put(json(it)) } })
        o.put("t", System.currentTimeMillis())
        val p = prefs(ctx)
        p.edit().putString(uri.toString(), o.toString()).apply()
        if (p.all.size > MAX_DOCS) trim(ctx)
    }

    /** 오래된 문서 기록부터 정리 */
    private fun trim(ctx: Context) {
        val p = prefs(ctx)
        val byTime = p.all.mapNotNull { (k, v) ->
            val t = (v as? String)?.let { runCatching { JSONObject(it).optLong("t") }.getOrNull() } ?: 0L
            k to t
        }.sortedByDescending { it.second }
        val ed = p.edit()
        byTime.drop(MAX_DOCS).forEach { ed.remove(it.first) }
        ed.apply()
    }

    private fun json(m: Mark) = JSONObject().put("p", m.pos).put("l", m.label).put("t", m.time).put("n", m.note)

    private fun markOf(o: JSONObject) = Mark(o.optDouble("p", 0.0), o.optString("l"), o.optLong("t"), o.optString("n"))
}

/** 책갈피를 지원하는 뷰어 프래그먼트 */
interface BookmarkTarget {
    /** 현재 읽고 있는 위치. 아직 문서가 준비되지 않았으면 null */
    fun currentMark(): Bookmarks.Mark?

    /** 저장된 위치로 이동 */
    fun goToMark(mark: Bookmarks.Mark)
}
