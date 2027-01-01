package app.repouploader

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface Sealer {
    fun seal(plain: String): String
    fun open(sealed: String): String?
}

/** AES-GCM with a key that never leaves the Android Keystore. */
class KeystoreSealer : Sealer {
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build()
        )
        return g.generateKey()
    }

    override fun seal(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val out = c.iv + c.doFinal(plain.toByteArray())
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    override fun open(sealed: String): String? = try {
        val raw = Base64.decode(sealed, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, 12)) }
        String(c.doFinal(raw, 12, raw.size - 12))
    } catch (e: Exception) { null }

    private companion object { const val ALIAS = "repouploader" }
}

/** The blocked-words setup. [ruleText] is an imported pattern list, kept as the user gave it. */
data class BlockedSettings(
    val on: Boolean = false,
    val words: List<String> = emptyList(),
    val ruleText: String = "",
    val fileName: String = "",
) {
    /** Active rules; empty when the check is off. */
    fun rules(): List<Rule> = if (!on) emptyList() else {
        val imported = Blocked.parse(ruleText)
        if (imported.unreadable != 0) throw Stop("Your blocked words list can't be read. Import it again before publishing.")
        val active = imported.rules + Blocked.wordRules(imported.words + words)
        if (active.none { !it.allow }) throw Stop("Blocked words is on but has no rules. Add a word or turn it off before publishing.")
        active
    }
    val importedCount: Int get() = Blocked.parse(ruleText).let { p -> p.rules.count { !it.allow } + p.words.size }
}

/** One finished upload. */
data class Recent(val file: String, val repo: String, val url: String, val at: Long, val end: End = End.MERGED)

/** How an upload ended, as shown beside it. Entries saved before this existed were all merged. */
enum class End(val label: String) { MERGED("Merged"), FAILED("Checks failed"), OPEN("Left open"), UNKNOWN("Unfinished") }

/** Everything the app remembers. Sign-in and blocked words are encrypted. */
class Store(context: Context, private val sealer: Sealer) {
    private val p = context.getSharedPreferences("s", Context.MODE_PRIVATE)

    var session: Session?
        get() = p.getString("session", null)?.let(sealer::open)?.let(Session::fromJson)
        set(v) { p.edit().apply { if (v == null) remove("session") else putString("session", sealer.seal(v.toJson())) }.commit() }

    var blocked: BlockedSettings
        get() {
            val raw = p.getString("blocked", null)
                ?: return if (p.getBoolean("blockedOn", false)) BlockedSettings(on = true, ruleText = UNREADABLE) else BlockedSettings()
            // A list that can no longer be read must not silently switch the check off.
            val json = sealer.open(raw) ?: return BlockedSettings(on = p.getBoolean("blockedOn", false), ruleText = UNREADABLE)
            return try {
                val o = JSONObject(json)
                val w = o.getJSONArray("w")
                BlockedSettings(o.getBoolean("on"), List(w.length()) { w.getString(it) }, o.getString("t"), o.getString("f"))
            } catch (_: Exception) { BlockedSettings(on = p.getBoolean("blockedOn", false), ruleText = UNREADABLE) }
        }
        set(v) {
            val o = JSONObject().put("on", v.on).put("w", JSONArray(v.words)).put("t", v.ruleText).put("f", v.fileName)
            p.edit().putString("blocked", sealer.seal(o.toString())).putBoolean("blockedOn", v.on).commit()
        }

    var repos: List<Repo>
        get() = try {
            val a = JSONArray(p.getString("repos", "[]"))
            List(a.length()) { a.getJSONObject(it).let { o -> Repo(o.getString("n"), o.getString("b"), o.getBoolean("p"), o.getString("t"), o.getLong("id")) } }
        } catch (e: Exception) { emptyList() }
        set(v) {
            val a = JSONArray()
            v.forEach { a.put(JSONObject().put("n", it.fullName).put("b", it.defaultBranch).put("p", it.isPrivate).put("t", it.pushedAt).put("id", it.id)) }
            p.edit().putString("repos", a.toString()).apply()
        }

    var lastRepo: String
        get() = p.getString("repo", "")!!
        set(v) = p.edit().putString("repo", v).apply()

    var pins: Set<String>
        get() = p.getStringSet("pins", emptySet())!!.toSet()
        set(v) = p.edit().putStringSet("pins", v).apply()

    /** The last few finished uploads, newest first. */
    var recent: List<Recent>
        get() = try {
            val a = JSONArray(p.getString("recent", "[]"))
            List(a.length()) { a.getJSONObject(it).let { o -> Recent(o.getString("f"), o.getString("r"), o.getString("u"), o.getLong("t"), End.entries.firstOrNull { it.name == o.optString("e") } ?: End.MERGED) } }
        } catch (e: Exception) { emptyList() }
        set(v) {
            val a = JSONArray()
            v.forEach { a.put(JSONObject().put("f", it.file).put("r", it.repo).put("u", it.url).put("t", it.at).put("e", it.end.name)) }
            p.edit().putString("recent", a.toString()).apply()
        }

    fun duration(repo: String): Long = p.getLong("took:$repo", 0)
    fun setDuration(repo: String, ms: Long) = p.edit().putLong("took:$repo", ms).apply()

    var accent: Int
        get() = p.getInt("accent", 0)
        set(v) = p.edit().putInt("accent", v).apply()
    var vibrate: Boolean
        get() = p.getBoolean("vibrate", true)
        set(v) = p.edit().putBoolean("vibrate", v).apply()

    fun forgetAccount() {
        session = null
        val e = p.edit().remove("repos").remove("repo").remove("pins").remove("recent")
        p.all.keys.filter { it.startsWith("folder:") || it.startsWith("took:") }.forEach { e.remove(it) }
        e.commit()
    }

    private companion object { const val UNREADABLE = "REVIEW\tunreadable\tSaved list unreadable, import it again\t(" }
}

/** Stores only the operation fingerprint and a generated route, never filenames or credentials. */
class PublishJournal(context: Context) {
    private val prefs = context.getSharedPreferences("publish-journal", Context.MODE_PRIVATE)
    data class Entry(val route: String)
    fun get(key: String): Entry? = prefs.getString(key, null)?.let(::Entry)
    fun remove(key: String) { prefs.edit().remove(key).commit() }
    fun save(key: String, route: String) {
        if (!prefs.edit().putString(key, route).commit()) throw Stop("This upload could not be saved. No more changes were sent.")
    }
}
