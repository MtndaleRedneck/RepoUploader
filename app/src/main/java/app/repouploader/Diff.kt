package app.repouploader

/** One line of a change preview: ' ' unchanged, '+' added, '-' removed. */
data class DiffLine(val tag: Char, val text: String)

object Diff {
    private const val MAX_CELLS = 4_000_000L

    fun lines(s: String): List<String> = if (s.isEmpty()) emptyList() else s.removeSuffix("\n").split("\n").map { it.removeSuffix("\r") }

    /** Line diff. Returns null when the changed region is too large to compare on a phone. */
    fun diff(old: String, new: String): List<DiffLine>? {
        val a = lines(old); val b = lines(new)
        var start = 0
        while (start < a.size && start < b.size && a[start] == b[start]) start++
        var end = 0
        while (end < a.size - start && end < b.size - start && a[a.size - 1 - end] == b[b.size - 1 - end]) end++
        val am = a.subList(start, a.size - end); val bm = b.subList(start, b.size - end)
        if (am.size.toLong() * bm.size > MAX_CELLS) return null
        val w = bm.size + 1
        val t = IntArray((am.size + 1) * w)
        for (i in am.size - 1 downTo 0) for (j in bm.size - 1 downTo 0)
            t[i * w + j] = if (am[i] == bm[j]) t[(i + 1) * w + j + 1] + 1 else maxOf(t[(i + 1) * w + j], t[i * w + j + 1])
        val out = ArrayList<DiffLine>()
        a.subList(0, start).forEach { out += DiffLine(' ', it) }
        var i = 0; var j = 0
        while (i < am.size || j < bm.size) {
            when {
                i < am.size && j < bm.size && am[i] == bm[j] -> { out += DiffLine(' ', am[i]); i++; j++ }
                i < am.size && (j == bm.size || t[(i + 1) * w + j] >= t[i * w + j + 1]) -> { out += DiffLine('-', am[i]); i++ }
                else -> { out += DiffLine('+', bm[j]); j++ }
            }
        }
        a.subList(a.size - end, a.size).forEach { out += DiffLine(' ', it) }
        return out
    }

    private val encoded = Regex("[A-Za-z0-9+/=]+")

    /** Folds packed data, such as the patch inside a publish file, into one line that says so. */
    fun readable(all: List<DiffLine>): List<DiffLine> {
        val out = ArrayList<DiffLine>()
        var run = 0
        var changed = false
        fun close() {
            if (run > 0) out += DiffLine('@', "$run lines of packed data" + if (changed) ", changed" else "")
            run = 0; changed = false
        }
        for (l in all) {
            val t = l.text.trim()
            // The last line of a packed block is usually shorter than the rest.
            if (encoded.matches(t) && (t.length >= 60 || (run > 0 && t.length >= 8))) { run++; changed = changed || l.tag != ' ' }
            else { close(); out += l }
        }
        close()
        return out
    }

    /** Keeps changed lines with [context] lines around them; a '@' line marks each skipped stretch. */
    fun hunks(all: List<DiffLine>, context: Int = 3): List<DiffLine> {
        val keep = BooleanArray(all.size)
        all.forEachIndexed { i, l -> if (l.tag != ' ') for (k in maxOf(0, i - context)..minOf(all.size - 1, i + context)) keep[k] = true }
        val out = ArrayList<DiffLine>()
        var skipped = 0
        all.forEachIndexed { i, l ->
            if (keep[i]) {
                if (skipped > 0) out += DiffLine('@', "$skipped unchanged lines")
                skipped = 0
                out += l
            } else skipped++
        }
        if (skipped > 0 && out.isNotEmpty()) out += DiffLine('@', "$skipped unchanged lines")
        return out
    }
}
