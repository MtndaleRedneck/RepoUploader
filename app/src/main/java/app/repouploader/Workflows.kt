package app.repouploader

import org.json.JSONObject
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import java.util.Base64

data class Workflow(val id: Long, val name: String, val path: String)

data class Input(val name: String, val description: String, val type: String, val default: String, val required: Boolean, val options: List<String>)

object Workflows {
    fun list(gh: GitHub, repo: Repo): List<Workflow> {
        val a = gh.get("/repos/${repo.fullName}/actions/workflows?per_page=100").getJSONArray("workflows")
        return (0 until a.length()).map { a.getJSONObject(it) }
            .filter { it.optString("state") == "active" && it.optString("path").startsWith(".github/") }
            .map { Workflow(it.getLong("id"), it.getString("name"), it.getString("path")) }
    }

    /** The inputs of a manual run, or null when the workflow cannot be started by hand. */
    fun inputs(yaml: String): List<Input>? {
        val root = try {
            Load(LoadSettings.builder().setMaxAliasesForCollections(20).build()).loadFromString(yaml) as? Map<*, *>
        } catch (e: Exception) { null } ?: return null
        val on = root["on"] ?: root[true] ?: return null
        val dispatch: Any? = when (on) {
            "workflow_dispatch" -> null
            is List<*> -> if ("workflow_dispatch" in on) null else return null
            is Map<*, *> -> if (on.containsKey("workflow_dispatch")) on["workflow_dispatch"] else return null
            else -> return null
        }
        val declared = (dispatch as? Map<*, *>)?.get("inputs") as? Map<*, *> ?: return emptyList()
        return declared.entries.map { (k, v) ->
            val m = v as? Map<*, *> ?: emptyMap<Any, Any>()
            Input(
                k.toString(),
                m["description"]?.toString().orEmpty(),
                m["type"]?.toString() ?: "string",
                m["default"]?.toString().orEmpty(),
                m["required"] == true,
                (m["options"] as? List<*>)?.map { it.toString() }.orEmpty(),
            )
        }
    }

    /** The default branch's current commit. */
    fun head(gh: GitHub, repo: Repo): String =
        gh.get("/repos/${repo.fullName}/git/ref/heads/${GitHub.path(repo.defaultBranch)}").getJSONObject("object").getString("sha")

    fun load(gh: GitHub, repo: Repo, w: Workflow, at: String): List<Input>? {
        val o = gh.get("/repos/${repo.fullName}/contents/${GitHub.path(w.path)}?ref=${GitHub.seg(at)}")
        return inputs(String(Base64.getMimeDecoder().decode(o.getString("content"))))
    }

    fun run(gh: GitHub, repo: Repo, w: Workflow, values: Map<String, String>) {
        val inputs = JSONObject()
        values.forEach { (k, v) -> if (v.isNotEmpty()) inputs.put(k, v) }
        gh.call("POST", "/repos/${repo.fullName}/actions/workflows/${w.id}/dispatches", JSONObject().put("ref", repo.defaultBranch).put("inputs", inputs))
    }
}
