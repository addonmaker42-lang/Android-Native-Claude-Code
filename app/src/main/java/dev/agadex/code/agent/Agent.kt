package dev.agadex.code.agent

import org.json.JSONArray
import org.json.JSONObject

/** Inti agent loop: stream -> tool_use -> izin -> eksekusi -> tool_result. Dipakai juga untuk subagent. */
class Agent(
    private val llm: LlmRouter,
    private val tools: ToolRunner,
    private val mcp: McpManager,
    private val perms: PermissionManager,
    private val ui: AgentUi,
    private val store: SecureStore,
    private val skills: SkillManager,
    private val systemProvider: () -> JSONArray
) {
    var lastContext = 0
    private val REVIEW_PROMPT = "Before finishing, review your work: re-read every file you changed, run any checks that are " +
        "possible here (build, tests, linters, syntax checks) and fix any problems you find. If everything is correct, " +
        "reply with a short final summary and the verification results."
    private val compactAt: Int get() = if (store.provider.anthropicApi) 120_000 else 90_000

    private fun textOf(content: JSONArray): String =
        (0 until content.length()).map { content.getJSONObject(it) }
            .filter { it.getString("type") == "text" }
            .joinToString("\n") { it.getString("text") }

    private fun definitions(depth: Int, readOnly: Boolean): JSONArray {
        val out = JSONArray()
        for (d in tools.defs) {
            val n = d.getString("name")
            if (readOnly && n !in ToolRunner.READ_ONLY) continue
            if (perms.mode == Mode.PLAN && n in ToolRunner.MUTATING) continue
            out.put(d)
        }
        if (!readOnly) {
            mcp.definitions().forEach { out.put(it) }
            if (skills.list().any { it.auto }) out.put(tools.skillDef)
            if (depth == 0) {
                out.put(tools.taskDef)
                if (perms.mode == Mode.PLAN) out.put(tools.exitPlanDef)
            }
        }
        return out
    }

    suspend fun run(history: JSONArray, depth: Int = 0, readOnly: Boolean = false, maxTurns: Int = 0): String {
        // Subagent tidak lebih tinggi dari HIGH agar hemat token.
        val eff = if (depth > 0 && store.effort.ordinal > Effort.HIGH.ordinal) Effort.HIGH else store.effort
        val limit = if (maxTurns > 0) maxTurns else eff.maxTurns
        var reviewsLeft = if (depth == 0) eff.reviews else 0
        var mutated = false
        var finalText = ""
        var turns = 0
        while (turns++ < limit) {
            if (depth == 0 && lastContext > compactAt && history.length() > 2) compact(history, "")
            val show = depth == 0
            val id = if (show) ui.assistantStart() else -1L
            val sb = StringBuilder()
            val res = llm.stream(systemProvider(), history, definitions(depth, readOnly), effort = eff) {
                sb.append(it)
                if (show) ui.assistantText(id, sb.toString())
            }
            if (show && sb.isEmpty()) ui.assistantDiscard(id)
            if (depth == 0) lastContext = res.usage.context
            ui.usage(res.usage, depth == 0)
            history.put(JSONObject().put("role", "assistant").put("content", res.content))
            finalText = textOf(res.content)

            val calls = (0 until res.content.length()).map { res.content.getJSONObject(it) }
                .filter { it.getString("type") == "tool_use" }
            if (calls.isEmpty()) {
                if (reviewsLeft > 0 && mutated) {
                    reviewsLeft--
                    mutated = false
                    ui.notice("Review otomatis ${eff.reviews - reviewsLeft}/${eff.reviews}…")
                    history.put(userMsg(REVIEW_PROMPT))
                    continue
                }
                break
            }

            val results = JSONArray()
            for (b in calls) {
                val name = b.getString("name")
                val (out, isErr) = handleTool(name, b.getJSONObject("input"), depth, readOnly)
                if (!isErr && name in ToolRunner.MUTATING) mutated = true
                val r = JSONObject().put("type", "tool_result").put("tool_use_id", b.getString("id")).put("content", out)
                if (isErr) r.put("is_error", true)
                results.put(r)
            }
            history.put(JSONObject().put("role", "user").put("content", results))
        }
        return finalText
    }

    private suspend fun handleTool(name: String, input: JSONObject, depth: Int, readOnly: Boolean): Pair<String, Boolean> {
        ui.toolCall(depth, name, "$name(${tools.describe(name, input)})")
        val result: Pair<String, Boolean> = when {
            readOnly && name !in ToolRunner.READ_ONLY -> "Error: tool tidak tersedia untuk subagent" to true
            name == "todo_write" -> todo(input)
            name == "task" -> subagent(input, depth)
            name == "exit_plan_mode" -> exitPlan(input)
            name == "skill" -> skillTool(input)
            else -> generic(name, input)
        }
        ui.toolResult(depth, name, result.first)
        return result
    }

    private fun skillTool(input: JSONObject): Pair<String, Boolean> {
        val n = input.optString("name").removePrefix("/")
        val all = skills.list().filter { it.auto }
        val s = all.firstOrNull { it.name == SkillManager.normalizeName(n) }
        if (s == null) return ("Error: skill '$n' tidak ditemukan. Tersedia: " + all.joinToString { it.name }) to true
        return skills.render(s, input.optString("args")) to false
    }

    private fun todo(input: JSONObject): Pair<String, Boolean> {
        val arr = input.optJSONArray("todos") ?: JSONArray()
        val list = (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Todo(o.optString("content"), o.optString("status", "pending"), o.optString("activeForm"))
        }
        ui.todos(list)
        return "Todo diperbarui (${list.size} item)" to false
    }

    private suspend fun subagent(input: JSONObject, depth: Int): Pair<String, Boolean> {
        if (depth > 0) return "Error: subagent tidak boleh membuat subagent" to true
        val prompt = "Kamu subagent riset read-only. Selidiki tugas berikut dan beri laporan akhir yang ringkas " +
            "dan konkret (path file, temuan).\n\n" + input.optString("prompt")
        val sub = JSONArray().put(userMsg(prompt))
        val out = run(sub, depth + 1, readOnly = true, maxTurns = 15)
        return out.ifBlank { "(subagent tidak mengembalikan hasil)" } to false
    }

    private suspend fun exitPlan(input: JSONObject): Pair<String, Boolean> {
        if (perms.mode != Mode.PLAN) return "Error: tidak sedang dalam plan mode" to true
        val req = PermissionRequest(
            "Setujui rencana?", input.optString("plan"),
            allowLabel = "Setuju, tanya tiap edit",
            alwaysLabel = "Setuju, auto-accept edit",
            denyLabel = "Lanjut merencanakan"
        )
        return when (ui.ask(req)) {
            Decision.DENY -> "Pengguna belum menyetujui rencana. Perbaiki rencana atau tanyakan apa yang kurang." to true
            Decision.ALLOW_ALWAYS -> { perms.mode = Mode.ACCEPT_EDITS; "Rencana disetujui. Mode acceptEdits aktif; mulai implementasi." to false }
            Decision.ALLOW_ONCE -> { perms.mode = Mode.DEFAULT; "Rencana disetujui. Mulai implementasi." to false }
        }
    }

    private suspend fun generic(name: String, input: JSONObject): Pair<String, Boolean> {
        when (val c = perms.check(name, input, tools.preview(name, input))) {
            is Check.Deny -> return c.msg to true
            is Check.Ask -> when (ui.ask(c.req)) {
                Decision.DENY -> return "Ditolak oleh pengguna." to true
                Decision.ALLOW_ALWAYS -> perms.addRule(c.rule)
                Decision.ALLOW_ONCE -> {}
            }
            Check.Allow -> {}
        }
        val out = if (mcp.isMcp(name)) mcp.call(name, input) else tools.run(name, input)
        return out to out.startsWith("Error:")
    }

    private fun appendUserText(history: JSONArray, text: String) {
        val last = if (history.length() > 0) history.getJSONObject(history.length() - 1) else null
        val c = last?.opt("content")
        if (last != null && last.getString("role") == "user" && c is JSONArray) {
            c.put(JSONObject().put("type", "text").put("text", text))
        } else {
            history.put(userMsg(text))
        }
    }

    /** Ringkas riwayat menjadi satu pesan. Mengembalikan true bila berhasil. */
    suspend fun compact(history: JSONArray, hint: String): Boolean {
        if (history.length() < 2) return false
        ui.notice("Memadatkan konteks…")
        val msgs = JSONArray(history.toString())
        appendUserText(msgs, "Ringkas seluruh percakapan di atas agar pekerjaan bisa dilanjutkan: tujuan pengguna, " +
            "keputusan penting, file yang dibuat/diubah (path), status todo, dan langkah berikutnya. " +
            "Jangan memanggil tool. $hint")
        val res = llm.stream(systemProvider(), msgs, definitions(0, false), toolChoiceNone = true, effort = Effort.MEDIUM) { }
        ui.usage(res.usage, false)
        val summary = textOf(res.content)
        if (summary.isBlank()) { ui.notice("Compact gagal: ringkasan kosong."); return false }
        history.clearAll()
        history.put(userMsg("Ringkasan percakapan sebelumnya (dipadatkan otomatis):\n\n$summary\n\nLanjutkan dari sini."))
        lastContext = 0
        ui.notice("Konteks dipadatkan.")
        return true
    }
}
