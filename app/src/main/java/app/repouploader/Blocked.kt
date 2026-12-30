package app.repouploader

import java.io.BufferedInputStream
import java.io.InputStream
import java.util.regex.Pattern

/** One rule. [allow] rules excuse a match they overlap. [label] is what the user is shown, never the matched text. */
data class Rule(val label: String, val pattern: Pattern, val allow: Boolean)

/** Where a blocked word was found. */
data class Hit(val where: String, val line: Int, val label: String)

data class Imported(val rules: List<Rule>, val words: List<String>, val unreadable: Int)

/**
 * The optional blocked-words check. Everything runs on the phone.
 * A pattern file has one rule per line: TIER, CATEGORY, LABEL, REGEX separated by tabs. ALLOW lines excuse matches.
 * Any other non-comment line without tabs is a plain word or phrase.
 */
object Blocked {
    private const val FLAGS = Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE
    private const val MAX_HITS = 20

    fun parse(text: String): Imported {
        val rules = mutableListOf<Rule>()
        val words = mutableListOf<String>()
        var bad = 0
        text.removePrefix("\uFEFF").lineSequence().forEach { raw ->
            val line = raw.trimEnd('\r')
            if (line.isBlank() || line.startsWith("#")) return@forEach
            val p = line.split("\t")
            when {
                p.size == 4 -> try {
                    // Python named groups use (?P<name>; Java uses (?<name>.
                    val regex = p[3].replace("(?P<", "(?<")
                    rules += Rule(p[2], Pattern.compile(regex, FLAGS), p[0] == "ALLOW")
                } catch (e: IllegalArgumentException) { bad++ }
                p.size == 1 -> words += line.trim()
                else -> bad++
            }
        }
        return Imported(rules, words.distinct(), bad)
    }

    fun wordRules(words: List<String>): List<Rule> = words.filter { it.isNotBlank() }
        .map { Rule(it, Pattern.compile(Pattern.quote(it.trim()), FLAGS), false) }

    fun scanLine(line: String, rules: List<Rule>): List<String> {
        var allowed: List<IntRange>? = null
        val labels = mutableListOf<String>()
        for (r in rules) {
            if (r.allow) continue
            val m = r.pattern.matcher(line)
            while (m.find()) {
                val spans = allowed ?: rules.filter { it.allow }.flatMap { a ->
                    val am = a.pattern.matcher(line)
                    buildList { while (am.find()) add(am.start() until am.end()) }
                }.also { allowed = it }
                if (spans.none { m.start() <= it.last && it.first < m.end() }) { labels += r.label; break }
            }
        }
        return labels
    }

    fun scanText(where: String, text: String, rules: List<Rule>, into: MutableList<Hit>) {
        if (rules.isEmpty()) return
        var n = 0
        for (line in text.lineSequence()) {
            n++
            for (label in scanLine(line, rules)) {
                if (into.size >= MAX_HITS) return
                into += Hit(where, n, label)
            }
        }
    }

    /** True when the first bytes hold a zero byte, the same test the repository check uses. */
    fun isBinary(head: ByteArray): Boolean = head.take(8000).any { it == 0.toByte() }

    /**
     * Scans a file of any size. Text files go line by line; in other files the readable strings
     * (plain and UTF-16) are pulled out and checked. Compressed contents cannot be read.
     */
    fun scanStream(where: String, input: InputStream, rules: List<Rule>, into: MutableList<Hit>) {
        if (rules.isEmpty()) return
        val stream = BufferedInputStream(input, 1 shl 16)
        stream.mark(8192)
        val head = ByteArray(8000)
        var got = 0
        while (got < head.size) { val r = stream.read(head, got, head.size - got); if (r < 0) break; got += r }
        stream.reset()
        if (!isBinary(head.copyOf(got))) {
            var n = 0
            stream.bufferedReader(Charsets.UTF_8).forEachLine { line ->
                n++
                if (into.size < MAX_HITS) scanLine(line, rules).forEach { if (into.size < MAX_HITS) into += Hit(where, n, it) }
            }
            return
        }
        val plain = StringBuilder()
        val wide = StringBuilder()
        var pending = -1
        fun flush(sb: StringBuilder) {
            if (sb.length >= 4 && into.size < MAX_HITS) scanLine(sb.toString(), rules).forEach {
                if (into.size < MAX_HITS && into.none { h -> h.where == where && h.label == it }) into += Hit(where, 0, it)
            }
            sb.setLength(0)
        }
        val buf = ByteArray(1 shl 16)
        while (true) {
            val r = stream.read(buf)
            if (r < 0) break
            for (i in 0 until r) {
                val b = buf[i].toInt() and 0xFF
                val printable = b in 0x20..0x7E
                if (printable) { plain.append(b.toChar()); if (plain.length > 4096) flush(plain) } else flush(plain)
                if (pending >= 0 && b == 0) { wide.append(pending.toChar()); pending = -1; if (wide.length > 4096) flush(wide) }
                else { if (pending >= 0 || !printable) flush(wide); pending = if (printable) b else -1 }
            }
        }
        flush(plain); flush(wide)
    }
}
