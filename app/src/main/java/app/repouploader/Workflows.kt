package app.repouploader

data class Workflow(val id: Long, val name: String, val path: String)

/** Workflows are listed here and started on GitHub's own page, which shows exactly what will run. */
object Workflows {
    fun list(gh: GitHub, repo: Repo): List<Workflow> {
        val a = gh.get("/repos/${repo.fullName}/actions/workflows?per_page=100").getJSONArray("workflows")
        return (0 until a.length()).map { a.getJSONObject(it) }
            .filter { it.optString("state") == "active" && it.optString("path").startsWith(".github/") }
            .map { Workflow(it.getLong("id"), it.getString("name"), it.getString("path")) }
    }

    fun page(repo: Repo, w: Workflow) =
        "https://github.com/${repo.fullName}/actions/workflows/${GitHub.seg(w.path.substringAfterLast('/'))}"
}
