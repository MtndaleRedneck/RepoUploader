package app.repouploader

import java.io.InputStreamReader
import java.nio.charset.CodingErrorAction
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
                p.size == 4 && p[0] in setOf("BLOCK", "REVIEW", "ALLOW") && p[2].isNotBlank() && p[3].isNotBlank() -> try {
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

    /** The optional check supports strict UTF-8 text. Never approve a file we cannot inspect. */
    fun scanStream(where: String, input: InputStream, rules: List<Rule>, into: MutableList<Hit>) {
        if (rules.isEmpty() || into.size >= MAX_HITS) return
        val unsupported = "Blocked words couldn't check this file completely. It can only check UTF-8 text. Nothing was sent."
        val reader = InputStreamReader(input, Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT))
        val line = StringBuilder()
        var n = 1
        fun flush() {
            scanLine(line.toString(), rules).forEach { if (into.size < MAX_HITS) into += Hit(where, n, it) }
            n++
            line.setLength(0)
        }
        try {
            val buf = CharArray(8192)
            while (true) {
                val read = reader.read(buf)
                if (read < 0) break
                for (i in 0 until read) {
                    val c = buf[i]
                    when {
                        c == '\n' -> flush()
                        c != '\r' && c != '\t' && c.isISOControl() -> throw Stop(unsupported)
                        else -> line.append(c)
                    }
                    if (line.length > 65536) throw Stop("A line was too long for the blocked words check. Nothing was sent.")
                    if (into.size >= MAX_HITS) return
                }
            }
            flush()
        } catch (e: java.nio.charset.CharacterCodingException) { throw Stop(unsupported) }
    }
}
