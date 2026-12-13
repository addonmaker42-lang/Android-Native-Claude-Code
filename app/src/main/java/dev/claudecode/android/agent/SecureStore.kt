package dev.claudecode.android.agent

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

    var apiKey: String
        get() = prefs.getString("api_key", "") ?: ""
        set(v) = prefs.edit().putString("api_key", v).apply()

    var model: String
        get() = prefs.getString("model", "claude-sonnet-5-5") ?: "claude-sonnet-5-5"
        set(v) = prefs.edit().putString("model", v).apply()

    var mode: Mode
        get() = Mode.parse(prefs.getString("mode", "") ?: "") ?: Mode.DEFAULT
        set(v) = prefs.edit().putString("mode", v.label).apply()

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
