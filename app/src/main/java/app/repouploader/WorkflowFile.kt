package app.repouploader

import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings

/** Just enough reading of a workflow file to fill in the branch name and know whether a push will start it. */
object WorkflowFile {
    const val FOLDER = ".github/workflows"

    fun looksLike(name: String, text: String) =
        (name.endsWith(".yml", true) || name.endsWith(".yaml", true)) &&
            Regex("(?m)^[\"']?on[\"']?\\s*:").containsMatchIn(text) && Regex("(?m)^jobs\\s*:").containsMatchIn(text)

    /** True for a file GitHub treats as a workflow: a YAML file directly in the workflows folder. */
    fun isWorkflowPath(path: String) = path.substringBeforeLast('/', "") == FOLDER &&
        (path.endsWith(".yml", true) || path.endsWith(".yaml", true))

    /** The whole file as a map, or null when it cannot be read as YAML. */
    private fun read(text: String): Map<*, *>? = try {
        Load(LoadSettings.builder().build()).loadFromString(text.removePrefix("\uFEFF")) as? Map<*, *>
    } catch (e: Exception) { null }

    /** One name or a list of names. Null when it is anything else. */
    private fun names(value: Any?): List<String>? = when (value) {
        is String -> listOf(value)
        is List<*> -> value.filterIsInstance<String>().takeIf { it.size == value.size && it.isNotEmpty() }
        else -> null
    }

    /**
     * The branch to upload on: the one plain name in the push list other than the default branch, and only when
     * pushing [paths] to it would start the file. Nothing is suggested from a list with a "!" line or from comments.
     */
    fun branch(text: String, defaultBranch: String, paths: List<String> = emptyList()): String? {
        val push = (read(text)?.get("on") as? Map<*, *>)?.get("push") as? Map<*, *> ?: return null
        val listed = names(push["branches"]) ?: return null
        if (listed.any { it.startsWith("!") }) return null
        val one = listed.filter { b -> b != defaultBranch && b.none { it in "*?+![]\\" } }.distinct().singleOrNull() ?: return null
        val valid = try { Paths.branch(one, defaultBranch) == one } catch (e: Stop) { false }
        if (!valid) return null
        // Without the file's path the path filters cannot be judged, so they are left to the caller.
        return one.takeIf { paths.isEmpty() || runsOnPush(text, one, paths) }
    }

    /**
     * Whether pushing [paths] to the new [branch] should start this file. Anything that cannot be read for sure
     * counts as yes, so the upload waits and stops if the run does not show up.
     */
    fun runsOnPush(text: String, branch: String, paths: List<String>): Boolean {
        val file = read(text) ?: return true
        val push = when (val on = file["on"]) {
            is String -> return on == "push"
            is List<*> -> return "push" in on
            is Map<*, *> -> if ("push" in on) on["push"] as? Map<*, *> ?: return true else return false
            else -> return true
        }
        val only = names(push["branches"])
        val skip = names(push["branches-ignore"])
        if ("branches" !in push && "branches-ignore" !in push && ("tags" in push || "tags-ignore" in push)) return false
        // An include list with a "!" line depends on order, so it is not guessed at.
        fun mayMatch(patterns: List<String>, name: String) =
            patterns.any { it.startsWith("!") } || patterns.any { glob(it)?.matches(name) != false }
        // A file is only ruled out when every line of the list is understood: one "!" can undo an earlier match.
        fun surelyMatches(patterns: List<String>, name: String) =
            patterns.all { glob(it) != null } && patterns.any { glob(it)!!.matches(name) }
        if (only != null && !mayMatch(only, branch)) return false
        if (skip != null && surelyMatches(skip, branch)) return false
        val wanted = names(push["paths"])
        if (wanted != null && paths.none { mayMatch(wanted, it) }) return false
        val ignored = names(push["paths-ignore"])
        return ignored == null || !paths.all { surelyMatches(ignored, it) }
    }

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
