package dev.claudecode.android.agent

import org.json.JSONObject
import java.net.URI

sealed class Check {
    object Allow : Check()
    class Deny(val msg: String) : Check()
    class Ask(val req: PermissionRequest, val rule: String) : Check()
}

/** Mode izin (default / acceptEdits / plan / bypass) + aturan "selalu izinkan". */
class PermissionManager(private val store: SecureStore) {
    var onChange: ((Mode) -> Unit)? = null

    var mode: Mode = store.mode
        set(v) {
            field = v
            store.mode = if (v == Mode.BYPASS) Mode.DEFAULT else v // bypass tidak dipertahankan antar sesi
            onChange?.invoke(v)
        }

    private val safeBash = setOf(
        "ls", "pwd", "echo", "cat", "head", "tail", "wc", "date", "whoami", "which",
        "du", "df", "stat", "uname", "id", "env", "printenv", "file"
    )

    private fun hasMeta(cmd: String) = cmd.any { it in ";&|<>`\n" } || cmd.contains("$(")
    private fun firstWord(cmd: String) = cmd.trim().split(Regex("\\s+")).firstOrNull().orEmpty()

    fun ruleFor(name: String, input: JSONObject): String = when (name) {
        "bash" -> "bash:" + firstWord(input.optString("command"))
        "web_fetch" -> "web_fetch:" + (try { URI(input.optString("url")).host ?: "" } catch (_: Exception) { "" })
        else -> name
    }

    fun rules(): Set<String> = store.allowRules
    fun addRule(rule: String) { store.allowRules = store.allowRules + rule }
    fun clearRules() { store.allowRules = emptySet() }

    fun check(name: String, input: JSONObject, preview: String): Check {
        if (mode == Mode.BYPASS) return Check.Allow
        val edit = name in ToolRunner.EDIT_TOOLS
        if (mode == Mode.PLAN && (edit || name == "bash")) {
            return Check.Deny("Plan mode aktif: hanya tool baca yang boleh. Selesaikan riset lalu panggil exit_plan_mode.")
        }
        if (name in ToolRunner.READ_ONLY && name != "web_fetch") return Check.Allow
        val rule = ruleFor(name, input)
        val chained = name == "bash" && hasMeta(input.optString("command"))
        if (!chained && rule in store.allowRules) return Check.Allow
        if (edit && mode == Mode.ACCEPT_EDITS) return Check.Allow
        if (name == "bash" && !chained && firstWord(input.optString("command")) in safeBash) return Check.Allow
        val always = if (chained) null else "Selalu izinkan $rule"
        return Check.Ask(PermissionRequest("Izinkan $name?", preview, alwaysLabel = always), rule)
    }
}
