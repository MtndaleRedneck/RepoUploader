package app.repouploader

/** Just enough reading of a workflow file to fill in the branch name and know whether a push will start it. */
object WorkflowFile {
    const val FOLDER = ".github/workflows"

    fun looksLike(name: String, text: String) =
        (name.endsWith(".yml", true) || name.endsWith(".yaml", true)) &&
            Regex("(?m)^[\"']?on[\"']?\\s*:").containsMatchIn(text) && Regex("(?m)^jobs\\s*:").containsMatchIn(text)

    private fun clean(s: String) = s.substringBefore(" #").trim().trim('"', '\'')

    /** The branches named under `push:`, or null when push has no branch list. */
    private fun pushBranches(text: String): List<String>? {
        val lines = text.lines().filter { it.isNotBlank() && !it.trimStart().startsWith("#") }
        fun indent(s: String) = s.length - s.trimStart().length
        val push = lines.indexOfFirst { it.trim().substringBefore(" #").trim() == "push:" && indent(it) > 0 }
        if (push < 0) return null
        val block = lines.drop(push + 1).takeWhile { indent(it) > indent(lines[push]) }
        val at = block.indexOfFirst { it.trim().startsWith("branches:") }
        if (at < 0) return null
        val inline = block[at].substringAfter("branches:").substringBefore(" #").trim()
        if (inline.startsWith("[")) return inline.removePrefix("[").substringBefore("]").split(',').map(::clean).filter { it.isNotEmpty() }
        if (inline.isNotEmpty()) return listOf(clean(inline))
        return block.drop(at + 1).takeWhile { it.trimStart().startsWith("- ") }.map { clean(it.trim().removePrefix("- ")) }
    }

    /** The one branch the file runs for, when it names exactly one that is not a pattern or the default branch. */
    fun branch(text: String, defaultBranch: String): String? =
        pushBranches(text)?.singleOrNull()?.takeIf { b -> b != defaultBranch && b.none { it in "*?![" } }

    /**
     * Whether pushing [paths] to the new [branch] should start this file. Anything that cannot be read for sure
     * counts as yes, so the upload waits and stops if no run shows up.
     */
    fun runsOnPush(text: String, branch: String, paths: List<String>): Boolean {
        val lines = text.removePrefix("\uFEFF").lines().filter { it.isNotBlank() && !it.trimStart().startsWith("#") }
            .map { it.substringBefore(" #").trimEnd() }
        fun indent(s: String) = s.length - s.trimStart().length
        val word = Regex("(?<![A-Za-z0-9_-])push(?![A-Za-z0-9_-])")
        val on = lines.indexOfFirst { Regex("^[\"']?on[\"']?\\s*:.*").matches(it) }
        if (on < 0) return false
        val value = lines[on].substringAfter(':').trim()
        val block = lines.drop(on + 1).takeWhile { indent(it) > 0 || it.startsWith("-") }
        if (value.startsWith("&") || value.startsWith("*")) return true
        if (value.startsWith("[") || value.startsWith("{")) return (listOf(value) + block).any { word.containsMatchIn(it) }
        if (value.isNotEmpty()) return clean(value) == "push"
        val first = block.firstOrNull() ?: return false
        if (first.trimStart().startsWith("-")) return block.any { clean(it.trim().removePrefix("-")) == "push" }
        val events = block.filter { indent(it) == indent(first) }
        val push = events.firstOrNull { clean(it.trim().substringBefore(':')) == "push" }
            // A merged or aliased block could hold anything.
            ?: return events.any { it.trim().startsWith("<<") }
        val inline = push.substringAfter(':', "").trim()
        if (inline !in listOf("", "null", "~", "{}")) return true
        val body = block.drop(block.indexOfFirst { it === push } + 1).takeWhile { indent(it) > indent(push) }
        val level = body.firstOrNull()?.let(::indent) ?: return true
        val filters = HashMap<String, MutableList<String>>()
        var key = ""
        for (line in body) {
            val t = line.trim()
            if (t.startsWith("-")) filters[key]?.add(item(t.removePrefix("-")))
            else if (indent(line) == level) {
                key = clean(t.substringBefore(':'))
                val v = t.substringAfter(':', "").trim()
                filters[key] = when {
                    v.startsWith("[") -> v.removePrefix("[").substringBefore("]").split(',').filter { it.isNotBlank() }.map(::item).toMutableList()
                    v.isNotEmpty() -> mutableListOf(item(v))
                    else -> mutableListOf()
                }
            }
        }
        fun list(name: String) = filters[name]?.takeIf { it.isNotEmpty() }
        val only = list("branches")
        val skip = list("branches-ignore")
        if (only == null && skip == null && (list("tags") != null || list("tags-ignore") != null)) return false
        // An include list with a "!" line depends on order, so it is not guessed at.
        fun mayMatch(patterns: List<String>, name: String) =
            patterns.any { it.startsWith("!") } || patterns.any { glob(it)?.matches(name) != false }
        fun surelyMatches(patterns: List<String>, name: String) = patterns.any { glob(it)?.matches(name) == true }
        if (only != null && !mayMatch(only, branch)) return false
        if (skip != null && surelyMatches(skip, branch)) return false
        val wanted = list("paths")
        if (wanted != null && paths.none { mayMatch(wanted, it) }) return false
        val ignored = list("paths-ignore")
        return ignored == null || !paths.all { surelyMatches(ignored, it) }
    }

    /** A list entry. An unquoted alias cannot be followed here, so it becomes a pattern that counts as unknown. */
    private fun item(s: String) = s.trim().let { if (it.startsWith("*") || it.startsWith("&")) "+" else clean(it) }

    /** GitHub's filter pattern, or null when it uses something not handled here. */
    private fun glob(pattern: String): Regex? {
        if (pattern.any { it in "?+[]!\\" }) return null
        val out = StringBuilder()
        var i = 0
        while (i < pattern.length) {
            when {
                pattern.startsWith("**/", i) -> { out.append("(?:.*/)?"); i += 3 }
                pattern.startsWith("**", i) -> { out.append(".*"); i += 2 }
                pattern[i] == '*' -> { out.append("[^/]*"); i++ }
                else -> { out.append(Regex.escape(pattern[i].toString())); i++ }
            }
        }
        return Regex(out.toString())
    }
}
