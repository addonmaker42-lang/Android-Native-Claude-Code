package dev.agadex.code.agent

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/** Penyimpanan terenkripsi: API key, mode izin, aturan allow, server MCP. */
class SecureStore(ctx: Context) {
    private val prefs = EncryptedSharedPreferences.create(
        ctx,
        "secure_prefs",
        MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    var provider: Provider
        get() = Provider.parse(prefs.getString("provider", "") ?: "") ?: Provider.ANTHROPIC
        set(v) = prefs.edit().putString("provider", v.id).apply()

    fun keyFor(p: Provider): String {
        val k = prefs.getString("key_${p.id}", null)
        if (k != null) return k
        return if (p == Provider.ANTHROPIC) prefs.getString("api_key", "") ?: "" else ""
    }

    fun setKey(p: Provider, v: String) = prefs.edit().putString("key_${p.id}", v).apply()

    fun modelFor(p: Provider): String {
        val m = prefs.getString("model_${p.id}", null)?.takeIf { it.isNotBlank() }
        if (m != null) return m
        if (p == Provider.ANTHROPIC) prefs.getString("model", "")?.takeIf { it.isNotBlank() }?.let { return it }
        return p.defaultModel
    }

    fun setModel(p: Provider, v: String) = prefs.edit().putString("model_${p.id}", v).apply()

    fun baseUrlFor(p: Provider): String =
        prefs.getString("base_${p.id}", null)?.takeIf { it.isNotBlank() } ?: p.baseUrl

    fun setBaseUrl(p: Provider, v: String) = prefs.edit().putString("base_${p.id}", v).apply()

    fun config() = ProviderConfig(provider, keyFor(provider), modelFor(provider), baseUrlFor(provider))

    /** Key & model milik provider aktif. */
    var apiKey: String
        get() = keyFor(provider)
        set(v) = setKey(provider, v)

    var model: String
        get() = modelFor(provider)
        set(v) = setModel(provider, v)

    var mode: Mode
        get() = Mode.parse(prefs.getString("mode", "") ?: "") ?: Mode.DEFAULT
        set(v) = prefs.edit().putString("mode", v.label).apply()

    var effort: Effort
        get() = Effort.parse(prefs.getString("effort", "") ?: "") ?: Effort.MEDIUM
        set(v) = prefs.edit().putString("effort", v.label).apply()

    var hideBash: Boolean
        get() = prefs.getBoolean("hide_bash", false)
        set(v) = prefs.edit().putBoolean("hide_bash", v).apply()

    var allowRules: Set<String>
        get() = (prefs.getStringSet("allow", emptySet()) ?: emptySet()).toSet()
        set(v) = prefs.edit().putStringSet("allow", v.toSet()).apply()

    var mcpJson: String
        get() = prefs.getString("mcp", "[]") ?: "[]"
        set(v) = prefs.edit().putString("mcp", v).apply()

    var externalWorkspace: Boolean
        get() = prefs.getBoolean("ext_ws", false)
        set(v) = prefs.edit().putBoolean("ext_ws", v).apply()
}
