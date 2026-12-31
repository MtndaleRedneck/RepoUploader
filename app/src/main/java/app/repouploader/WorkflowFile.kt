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

    /** True only when the file clearly runs on a push to [branch]. */
    fun runsOnPush(text: String, branch: String): Boolean =
        pushBranches(text)?.contains(branch) == true ||
            Regex("(?m)^[\"']?on[\"']?\\s*:\\s*(push\\s*$|\\[[^\\]]*\\bpush\\b)").containsMatchIn(text)
}
