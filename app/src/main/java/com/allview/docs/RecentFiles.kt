package com.allview.docs

import android.content.Context
import android.net.Uri
import com.allview.docs.io.DocSource
import com.allview.docs.ui.prefs
import org.json.JSONArray
import org.json.JSONObject

object RecentFiles {
    data class Item(val uri: Uri, val name: String, val type: DocType, val size: Long, val time: Long)

    private const val KEY = "recent"
    private const val MAX = 40

    fun list(ctx: Context): List<Item> {
        // 저장값 타입이 바뀌었거나 손상됐어도 최근 목록 화면에서 크래시하지 않는다
        val raw = runCatching { ctx.prefs().getString(KEY, null) }.getOrNull() ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            runCatching {
                val o = arr.getJSONObject(i)
                val uri = Uri.parse(o.getString("u"))
                if (uri.toString().isBlank()) return@runCatching null
                Item(
                    uri, o.optString("n"),
                    runCatching { DocType.valueOf(o.optString("t")) }.getOrDefault(DocType.UNKNOWN),
                    o.optLong("s", -1), o.optLong("m")
                )
            }.getOrNull()
        }
    }

    fun add(ctx: Context, src: DocSource, type: DocType) {
        val items = list(ctx).filter { it.uri != src.uri }.toMutableList()
        items.add(0, Item(src.uri, src.name, type, src.size, System.currentTimeMillis()))
        save(ctx, items.take(MAX))
    }

    fun remove(ctx: Context, uri: Uri) = save(ctx, list(ctx).filter { it.uri != uri })

    fun clear(ctx: Context) = save(ctx, emptyList())

    private fun save(ctx: Context, items: List<Item>) {
        val arr = JSONArray()
        for (it in items) arr.put(JSONObject().put("u", it.uri.toString()).put("n", it.name).put("t", it.type.name).put("s", it.size).put("m", it.time))
        ctx.prefs().edit().putString(KEY, arr.toString()).apply()
    }
}
