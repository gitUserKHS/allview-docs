package com.allview.docs.text

import android.os.SystemClock

/** 청크 단위 되돌리기/다시하기 기록. 연속 타이핑/백스페이스는 하나로 묶는다. */
class EditHistory(private val limit: Int = 2000) {
    class Op(val chunk: Int, var start: Int, var removed: String, var inserted: String, var time: Long)

    private val undo = ArrayDeque<Op>()
    private val redo = ArrayDeque<Op>()

    val canUndo get() = undo.isNotEmpty()
    val canRedo get() = redo.isNotEmpty()

    fun record(chunk: Int, start: Int, removed: String, inserted: String) {
        if (removed.isEmpty() && inserted.isEmpty()) return
        val now = SystemClock.uptimeMillis()
        val last = undo.lastOrNull()
        redo.clear()
        if (last != null && last.chunk == chunk && now - last.time < 1500) {
            // 이어서 입력
            if (removed.isEmpty() && last.removed.isEmpty() && inserted.indexOf('\n') < 0 &&
                last.start + last.inserted.length == start
            ) {
                last.inserted += inserted; last.time = now; return
            }
            // IME 조합 중 교체 (한글 조합: ㅎ → 하 → 한, 영문 자동완성 등)
            if (removed.isNotEmpty() && last.removed.isEmpty() && inserted.indexOf('\n') < 0 &&
                last.inserted.endsWith(removed) && start == last.start + last.inserted.length - removed.length
            ) {
                last.inserted = last.inserted.substring(0, last.inserted.length - removed.length) + inserted
                last.time = now; return
            }
            // 이어서 지우기 (백스페이스)
            if (inserted.isEmpty() && last.inserted.isEmpty() && start + removed.length == last.start) {
                last.removed = removed + last.removed; last.start = start; last.time = now; return
            }
        }
        undo.addLast(Op(chunk, start, removed, inserted, now))
        if (undo.size > limit) undo.removeFirst()
    }

    fun popUndo(): Op? = undo.removeLastOrNull()?.also { redo.addLast(it) }
    fun popRedo(): Op? = redo.removeLastOrNull()?.also { undo.addLast(it) }

    fun clear() { undo.clear(); redo.clear() }
}
