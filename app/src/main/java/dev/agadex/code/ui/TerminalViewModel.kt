package dev.agadex.code.ui

import android.app.Application
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.agadex.code.KeepAliveService
import dev.agadex.code.agent.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

data class SkillDraft(val name: String, val description: String, val body: String, val isNew: Boolean)

data class ProviderForm(val hasKey: Boolean, val model: String, val baseUrl: String)

class Approval(val req: PermissionRequest, val answer: CompletableDeferred<Decision>)

private const val BASE_PROMPT = """You are Agadex Code, an interactive coding agent running natively inside an Android app (terminal-style UI).
You help the user with software engineering tasks inside a sandboxed workspace directory on their phone.

# Tools
read_file, write_file, edit_file, multi_edit, list_dir, glob, grep, bash (Android sh/toybox, no root), web_fetch,
todo_write, task (read-only research subagent), plus any MCP tools.

# Guidelines
- Be concise: output is shown on a small phone screen. No long preambles or recaps.
- Read a file before editing it. Prefer edit_file/multi_edit over rewriting whole files.
- For multi-step work, keep a todo list with todo_write and mark items completed as you go.
- Use task for broad exploration so the main context stays small.
- Never create files the user did not ask for. Never invent file contents or command output.
- Follow conventions you find in the codebase and in AGADEX.md / CLAUDE.md.
- If a tool call is denied, do not retry the same call; ask or adapt.
- Reply in the same language the user writes in."""

private const val PLAN_NOTE = """

# Plan mode is active
Research with read-only tools only. When your plan is ready, call exit_plan_mode with the full plan.
Do not modify files or run commands until the user approves."""

class TerminalViewModel(private val app: Application) : AndroidViewModel(app) {
    private val store = SecureStore(app)
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    private val internalRoot = File(app.filesDir, "workspace").apply { mkdirs() }
    private fun externalRoot(): File? = app.getExternalFilesDir(null)?.let { File(it, "workspace") }
    private val tools = ToolRunner(
        if (store.externalWorkspace) externalRoot() ?: internalRoot else internalRoot, http,
        listOf(File(app.filesDir, "skills"))
    )
    private val llm = LlmRouter(store)
    private val mcp = McpManager(http, store)
    private val perms = PermissionManager(store)
    private val skills = SkillManager(
        File(app.filesDir, "skills"),
        { listOf(File(tools.root, ".agadex/skills"), File(tools.root, ".claude/skills")) },
        http
    )
    private val sessions = SessionStore(File(app.filesDir, "sessions"))
    private val history = JSONArray()
    private var sessionId = UUID.randomUUID().toString().take(8)
    private var title = ""
    private var job: Job? = null
    private val ids = AtomicLong()

    private val _lines = MutableStateFlow<List<Line>>(emptyList())
    val lines: StateFlow<List<Line>> = _lines
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy
    private val _approval = MutableStateFlow<Approval?>(null)
    val approval: StateFlow<Approval?> = _approval
    private val _mode = MutableStateFlow(perms.mode)
    val mode: StateFlow<Mode> = _mode
    private val _todos = MutableStateFlow<List<Todo>>(emptyList())
    val todos: StateFlow<List<Todo>> = _todos
    private val _ctx = MutableStateFlow(0)
    val ctx: StateFlow<Int> = _ctx
    private val _total = MutableStateFlow(Usage())
    private val _effort = MutableStateFlow(store.effort)
    val effort: StateFlow<Effort> = _effort
    private val _hideBash = MutableStateFlow(store.hideBash)
    val hideBash: StateFlow<Boolean> = _hideBash
    private val _skillNames = MutableStateFlow<List<String>>(emptyList())
    val skillNames: StateFlow<List<String>> = _skillNames
    private val _skillEditor = MutableStateFlow<SkillDraft?>(null)
    val skillEditor: StateFlow<SkillDraft?> = _skillEditor
    private val _providerLabel = MutableStateFlow("")
    val providerLabel: StateFlow<String> = _providerLabel
    private val _showSettings = MutableStateFlow(false)
    val showSettings: StateFlow<Boolean> = _showSettings

    private val ui = object : AgentUi {
        override fun assistantStart(): Long = add(Kind.ASSISTANT, "")
        override fun assistantText(id: Long, text: String) = setText(id, text)
        override fun assistantDiscard(id: Long) = remove(id)
        override fun toolCall(depth: Int, name: String, text: String) { add(Kind.TOOL, "  ".repeat(depth) + text, tagOf(name)) }
        override fun toolResult(depth: Int, name: String, text: String) { add(Kind.RESULT, "  ".repeat(depth) + text.take(600), tagOf(name)) }
        override fun notice(text: String) { add(Kind.SYSTEM, text) }
        override fun usage(u: Usage, main: Boolean) {
            _total.update { it + u }
            if (main) _ctx.value = u.context
        }
        override fun todos(list: List<Todo>) { _todos.value = list }
        override suspend fun ask(req: PermissionRequest): Decision {
            val d = CompletableDeferred<Decision>()
            _approval.value = Approval(req, d)
            try { return d.await() } finally { _approval.value = null }
        }
    }

    private val agent = Agent(llm, tools, mcp, perms, ui, store, skills) { buildSystem() }

    init {
        perms.onChange = { _mode.value = it }
        llm.onNotice = { add(Kind.SYSTEM, it) }
        refreshLabel()
        refreshSkills()
        add(Kind.SYSTEM, "✻ Agadex Code v0.5\nWorkspace: ${tools.root.path}\nKetik /help untuk bantuan.")
        if (!ready()) add(Kind.SYSTEM, "Provider aktif: ${store.provider.label}. Belum ada API key — ketuk ⚙ di header atau /key <apikey>. /provider untuk ganti penyedia.")
    }

    // ---------- helpers ----------
    private fun add(kind: Kind, text: String, tag: String = ""): Long {
        val id = ids.getAndIncrement()
        _lines.update { it + Line(id, kind, text, tag) }
        return id
    }

    private fun setText(id: Long, text: String) =
        _lines.update { l -> l.map { if (it.id == id) it.copy(text = text) else it } }

    private fun remove(id: Long) = _lines.update { l -> l.filter { it.id != id } }

    private fun memory(): String {
        val parts = mutableListOf<String>()
        for (n in listOf("AGADEX.md", "CLAUDE.md")) {
            File(app.filesDir, n).takeIf { it.isFile }?.let { parts.add("## Pengguna ($n)\n" + it.readText()) }
            File(tools.root, n).takeIf { it.isFile }?.let { parts.add("## Proyek ($n)\n" + it.readText()) }
        }
        return parts.joinToString("\n\n").take(20_000)
    }

    private fun buildSystem(): JSONArray {
        val sb = StringBuilder(BASE_PROMPT)
        sb.append("\n\n# Environment\nWorkspace: ${tools.root.path}\nDate: ${LocalDate.now()}")
            .append("\nPlatform: Android ${Build.VERSION.RELEASE} (${Build.MODEL})")
            .append("\nPermission mode: ${perms.mode.label}")
            .append("\nUnderlying model: ${store.model} (provider: ${store.provider.label})")
        memory().takeIf { it.isNotBlank() }?.let { sb.append("\n\n# Memory (AGADEX.md / CLAUDE.md)\n").append(it) }
        val auto = skills.list().filter { it.auto }
        if (auto.isNotEmpty()) {
            sb.append("\n\n# Available skills\nCall the `skill` tool with a skill name to load its full instructions " +
                "when the user's request matches. The user can also invoke skills directly with /<name>.\n")
            auto.take(40).forEach { sb.append("- ${it.name}: ${it.description.take(200)}\n") }
        }
        store.effort.guidance.takeIf { it.isNotBlank() }?.let { sb.append("\n\n# Effort level\n").append(it) }
        if (perms.mode == Mode.PLAN) sb.append(PLAN_NOTE)
        return JSONArray().put(
            JSONObject().put("type", "text").put("text", sb.toString())
                .put("cache_control", JSONObject().put("type", "ephemeral"))
        )
    }

    private fun startKeepAlive() {
        try { ContextCompat.startForegroundService(app, Intent(app, KeepAliveService::class.java)) } catch (_: Exception) { }
    }

    private fun stopKeepAlive() {
        try { app.stopService(Intent(app, KeepAliveService::class.java)) } catch (_: Exception) { }
    }

    private fun persist() {
        if (history.length() == 0) return
        try { sessions.save(sessionId, title.ifEmpty { "(tanpa judul)" }, history, _lines.value) } catch (_: Exception) { }
    }

    private fun repairHistory() {
        val n = history.length()
        if (n == 0) return
        val last = history.getJSONObject(n - 1)
        if (last.getString("role") != "assistant") return
        val c = last.optJSONArray("content") ?: return
        for (i in 0 until c.length()) if (c.getJSONObject(i).getString("type") == "tool_use") {
            history.remove(n - 1); return
        }
    }

    private fun launchAgent(block: suspend () -> Unit) {
        _busy.value = true
        startKeepAlive()
        job = viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                repairHistory(); add(Kind.SYSTEM, "Dibatalkan."); throw e
            } catch (e: Exception) {
                repairHistory(); add(Kind.ERROR, e.message ?: e.javaClass.simpleName)
            } finally {
                _busy.value = false
                persist()
                refreshSkills()
                viewModelScope.launch { delay(1500); if (!_busy.value) stopKeepAlive() }
            }
        }
    }

    // ---------- input ----------
    fun cycleMode() { perms.mode = perms.mode.next() }
    fun cancel() { job?.cancel() }
    fun respond(d: Decision) { _approval.value?.answer?.complete(d) }

    fun submit(raw: String) {
        val text = raw.trim()
        if (text.isEmpty() || _busy.value) return
        when {
            text.startsWith("/") -> command(text)
            text == "!skill" || text.startsWith("!skill ") -> installSkill(text.drop(6).trim())
            text.startsWith("!") -> bashDirect(text.drop(1).trim())
            text.startsWith("#") -> addMemory(text.drop(1).trim())
            else -> prompt(text, text)
        }
    }

    private fun prompt(display: String, body: String, mentions: Boolean = true) {
        if (!ready()) { add(Kind.ERROR, "Lengkapi pengaturan provider dulu: ketuk ⚙ atau /key <apikey>"); return }
        add(Kind.USER, display)
        if (title.isEmpty()) title = display.take(60)
        val expanded = if (mentions) expandMentions(body) else body
        launchAgent {
            mcp.refresh().forEach { add(Kind.ERROR, it) }
            history.put(userMsg(expanded))
            agent.run(history)
        }
    }

    private fun expandMentions(text: String): String {
        val sb = StringBuilder(text)
        Regex("(?<![\\w])@([\\w./\\-]+)").findAll(text).map { it.groupValues[1] }.distinct().forEach { p ->
            try {
                val f = tools.resolve(p)
                if (f.isFile && f.length() < 200_000) sb.append("\n\n<file path=\"$p\">\n").append(f.readText().take(20_000)).append("\n</file>")
            } catch (_: Exception) { }
        }
        return sb.toString()
    }

    private fun bashDirect(cmd: String) {
        if (cmd.isEmpty()) return
        add(Kind.TOOL, "bash($cmd)", "bash")
        _busy.value = true
        job = viewModelScope.launch {
            try { add(Kind.RESULT, tools.run("bash", JSONObject().put("command", cmd)).take(4000), "bash") }
            finally { _busy.value = false }
        }
    }

    private fun addMemory(note: String) {
        if (note.isEmpty()) return
        File(tools.root, "AGADEX.md").appendText("- $note\n")
        add(Kind.SYSTEM, "Ditambahkan ke AGADEX.md: $note")
    }

    private fun customCommand(name: String): File? =
        listOf(File(tools.root, ".agadex/commands/$name.md"), File(tools.root, ".claude/commands/$name.md"), File(app.filesDir, "commands/$name.md"))
            .firstOrNull { it.isFile }

    private fun customCommandNames(): List<String> =
        listOf(File(tools.root, ".agadex/commands"), File(tools.root, ".claude/commands"), File(app.filesDir, "commands"))
            .flatMap { d -> d.listFiles { f -> f.extension == "md" }.orEmpty().map { it.nameWithoutExtension } }.sorted()

    private fun fmt(ms: Long) = SimpleDateFormat("dd MMM HH:mm", Locale.getDefault()).format(Date(ms))

    private fun command(text: String) {
        val parts = text.split(Regex("\\s+"), limit = 2)
        val cmd = parts[0]
        val arg = parts.getOrNull(1)?.trim().orEmpty()
        when (cmd) {
            "/help" -> add(Kind.SYSTEM, HELP + customCommandNames().let {
                if (it.isEmpty()) "" else "\nCustom: " + it.joinToString(" ") { n -> "/$n" } })
            "/key" -> {
                val a = arg.split(Regex("\\s+")).filter { it.isNotEmpty() }
                val p = if (a.size >= 2) Provider.parse(a[0]) else null
                val k = if (p != null) a.drop(1).joinToString("") else arg
                if (k.isEmpty()) add(Kind.ERROR, "Pemakaian: /key <apikey>  atau  /key <provider> <apikey>")
                else {
                    val t = p ?: store.provider
                    store.setKey(t, k); refreshLabel()
                    add(Kind.SYSTEM, "API key ${t.label} tersimpan (terenkripsi).")
                }
            }
            "/provider" -> {
                val p = Provider.parse(arg)
                if (p == null) {
                    val list = Provider.entries.joinToString("\n") {
                        (if (it == store.provider) "* " else "  ") + it.id.padEnd(11) +
                            (if (store.keyFor(it).isNotEmpty()) "[key ok]  " else "[no key]  ") + store.modelFor(it)
                    }
                    add(Kind.SYSTEM, list + "\n/provider <id> ganti | /key <provider> <apikey> | /baseurl <url> | /models")
                } else {
                    store.provider = p; refreshLabel()
                    add(Kind.SYSTEM, "Provider: ${p.label} · ${store.model}" + if (ready()) "" else "\nLengkapi API key/model/base URL (ketuk ⚙).")
                }
            }
            "/baseurl" -> if (arg.isEmpty()) add(Kind.SYSTEM, "Base URL ${store.provider.id}: ${store.baseUrlFor(store.provider).ifEmpty { "(kosong)" }}")
                else { store.setBaseUrl(store.provider, arg); add(Kind.SYSTEM, "Base URL diset: $arg") }
            "/model" -> if (arg.isEmpty())
                add(Kind.SYSTEM, "Provider: ${store.provider.label}\nModel: ${store.model.ifEmpty { "(kosong)" }}\n/models untuk daftar dari provider, /model <id> untuk ganti")
                else { store.model = arg; refreshLabel(); add(Kind.SYSTEM, "Model diganti ke $arg") }
            "/models" -> {
                _busy.value = true
                job = viewModelScope.launch {
                    try {
                        val ids = llm.listModels()
                        add(Kind.SYSTEM, if (ids.isEmpty()) "(tidak ada model)" else ids.take(60).joinToString("\n") + "\n/model <id> untuk memilih")
                    } catch (e: Exception) {
                        add(Kind.ERROR, "Gagal mengambil daftar model: ${e.message}")
                    } finally { _busy.value = false }
                }
            }
            "/settings" -> _showSettings.value = true
            "/mode" -> {
                val m = Mode.parse(arg)
                if (m == null) add(Kind.SYSTEM, "Mode: ${perms.mode.label}\nPilihan: default, acceptEdits, plan, bypass")
                else { perms.mode = m; add(Kind.SYSTEM, "Mode: ${m.label}" + if (m == Mode.BYPASS) " (semua aksi tanpa konfirmasi, hati-hati)" else "") }
            }
            "/permissions" -> if (arg == "clear") { perms.clearRules(); add(Kind.SYSTEM, "Aturan allow dihapus.") }
                else add(Kind.SYSTEM, "Mode: ${perms.mode.label}\nAturan allow:\n" +
                    (perms.rules().sorted().joinToString("\n") { "  $it" }.ifEmpty { "  (kosong)" }) + "\n/permissions clear untuk menghapus")
            "/memory" -> {
                val m = memory()
                add(Kind.SYSTEM, if (m.isBlank()) "AGADEX.md kosong. Tambah catatan dengan: # catatan   atau /init" else m)
            }
            "/init" -> prompt("/init",
                "Analyze this workspace and create a concise AGADEX.md at its root: project overview, how to build/run/test, " +
                    "code style and conventions, and key directories. If the workspace is empty, say so and create a minimal template instead.")
            "/compact" -> {
                if (history.length() < 2) add(Kind.SYSTEM, "Belum ada percakapan untuk dipadatkan.")
                else launchAgent { agent.compact(history, arg) }
            }
            "/cost", "/context" -> {
                val t = _total.value
                add(Kind.SYSTEM, "Konteks saat ini: ${_ctx.value} token\nTotal sesi — input ${t.input}, cache tulis ${t.cacheWrite}, " +
                    "cache baca ${t.cacheRead}, output ${t.output}\n(tidak ada estimasi biaya; lihat tarif model di console Anthropic)")
            }
            "/clear" -> {
                _lines.value = emptyList(); history.clearAll(); _todos.value = emptyList(); _ctx.value = 0
                agent.lastContext = 0; sessionId = UUID.randomUUID().toString().take(8); title = ""
            }
            "/resume", "/sessions" -> resume(arg)
            "/export" -> {
                val f = File(tools.root, "transcript-$sessionId.md")
                f.writeText(_lines.value.joinToString("\n\n") { "[${it.kind}] ${it.text}" })
                add(Kind.SYSTEM, "Transkrip: ${f.name}")
            }
            "/mcp" -> mcpCommand(arg)
            "/todos" -> add(Kind.SYSTEM, _todos.value.joinToString("\n") { "${it.status}: ${it.content}" }.ifEmpty { "(tidak ada todo)" })
            "/status" -> add(Kind.SYSTEM, "Provider: ${store.provider.label}\nModel: ${store.model}\nEffort: ${store.effort.label}\nMode: ${perms.mode.label}\nWorkspace: ${tools.root.path}\n" +
                "API key: ${if (store.apiKey.isEmpty()) "belum diset" else "tersimpan"}\nMCP: ${mcp.servers().size} server\n" +
                "Aturan allow: ${perms.rules().size}\nSesi: $sessionId\nKonteks: ${_ctx.value} token")
            "/workspace" -> workspaceCommand(arg)
            "/pwd" -> add(Kind.SYSTEM, tools.root.path)
            "/ls" -> add(Kind.SYSTEM, tools.root.listFiles().orEmpty().sortedBy { it.name }
                .joinToString("\n") { it.name + if (it.isDirectory) "/" else "" }.ifEmpty { "(kosong)" })
            "/effort" -> {
                val e = Effort.parse(arg)
                if (e == null) add(Kind.SYSTEM, "Effort: ${store.effort.label}\nPilihan: " +
                    Effort.entries.joinToString(" | ") { it.label } + "\n" + describeEffort(store.effort))
                else setEffort(e)
            }
            "/hidebash" -> toggleHideBash()
            "/skills" -> listSkills()
            "/skill" -> skillCommand(arg)
            else -> {
                val nm = cmd.removePrefix("/")
                val sk = skills.find(nm)
                val f = if (sk == null) customCommand(nm) else null
                if (sk != null) prompt(text, skills.render(sk, arg), mentions = false)
                else if (f == null) add(Kind.ERROR, "Perintah atau skill tidak dikenal. /help, /skills")
                else {
                    var body = f.readText()
                    if (body.startsWith("---")) body = body.substringAfter("---", "").substringAfter("---", body).trim()
                    prompt(text, body.replace("\$ARGUMENTS", arg))
                }
            }
        }
    }

    private fun workspaceCommand(arg: String) {
        when (arg) {
            "internal" -> { tools.setRoot(internalRoot); store.externalWorkspace = false }
            "external" -> {
                val e = externalRoot()
                if (e == null) { add(Kind.ERROR, "Penyimpanan eksternal tidak tersedia."); return }
                tools.setRoot(e); store.externalWorkspace = true
            }
            else -> { add(Kind.SYSTEM, "Workspace: ${tools.root.path}\n/workspace internal | external\n" +
                "external = Android/data/<app>/files/workspace (terlihat dari file manager/USB)"); return }
        }
        add(Kind.SYSTEM, "Workspace: ${tools.root.path}")
    }

    private fun resume(arg: String) {
        val list = sessions.list().take(10)
        if (arg.isEmpty()) {
            add(Kind.SYSTEM, if (list.isEmpty()) "Belum ada sesi tersimpan." else
                list.mapIndexed { i, m -> "${i + 1}. ${m.title.ifEmpty { "(tanpa judul)" }}  [${fmt(m.updated)}]" }
                    .joinToString("\n") + "\nGunakan /resume <nomor>")
            return
        }
        val m = arg.toIntOrNull()?.let { list.getOrNull(it - 1) }
        if (m == null) { add(Kind.ERROR, "Nomor sesi tidak valid."); return }
        val s = sessions.load(m.id)
        if (s == null) { add(Kind.ERROR, "Gagal memuat sesi."); return }
        history.clearAll(); history.addAllFrom(s.first)
        _lines.value = s.second
        ids.set((s.second.maxOfOrNull { it.id } ?: 0L) + 1)
        sessionId = m.id; title = m.title; _todos.value = emptyList()
        add(Kind.SYSTEM, "Sesi dilanjutkan: ${m.title}")
    }

    private fun mcpCommand(arg: String) {
        val a = arg.split(Regex("\\s+")).filter { it.isNotEmpty() }
        when (a.firstOrNull()) {
            "add" -> if (a.size < 3) add(Kind.ERROR, "Pemakaian: /mcp add <nama> <url> [token]")
                else { mcp.add(McpManager.Server(a[1], a[2], a.getOrElse(3) { "" })); add(Kind.SYSTEM, "Server MCP '${a[1]}' ditambahkan.") }
            "remove" -> add(Kind.SYSTEM, if (a.size > 1 && mcp.remove(a[1])) "Dihapus." else "Server tidak ditemukan.")
            "reconnect" -> { mcp.reconnect(); add(Kind.SYSTEM, "Akan terhubung ulang pada pesan berikutnya.") }
            else -> {
                _busy.value = true
                job = viewModelScope.launch {
                    try {
                        mcp.refresh().forEach { add(Kind.ERROR, it) }
                        val s = mcp.servers()
                        add(Kind.SYSTEM, if (s.isEmpty()) "Belum ada server MCP.\n/mcp add <nama> <url> [token]"
                            else s.joinToString("\n") { "${it.name}  ${it.url}  — ${mcp.status(it.name)}" })
                    } finally { _busy.value = false }
                }
            }
        }
    }

    // ---------- effort & tampilan ----------
    private fun tagOf(name: String) = if (name == "bash") "bash" else ""

    private fun describeEffort(e: Effort): String =
        "thinking ${if (e.thinkingBudget > 0) "${e.thinkingBudget / 1000}k" else "off"}, maks ${e.maxTokens / 1000}k token, " +
            "${e.maxTurns} giliran" + (if (e.reviews > 0) ", ${e.reviews}x review otomatis" else "") +
            (if (e.ordinal >= Effort.ULTRA.ordinal) " (boros token)" else "")

    fun setEffort(e: Effort) {
        if (_busy.value) return
        store.effort = e
        _effort.value = e
        add(Kind.SYSTEM, "Effort: ${e.label} — ${describeEffort(e)}")
    }

    fun cycleEffort() = setEffort(store.effort.next())

    fun toggleHideBash() {
        val v = !_hideBash.value
        _hideBash.value = v
        store.hideBash = v
    }

    // ---------- skills ----------
    private fun refreshSkills() { _skillNames.value = skills.list().map { it.name } }

    fun closeSkillEditor() { _skillEditor.value = null }

    fun saveSkill(name: String, description: String, body: String) {
        try {
            val s = skills.save(name, description, body)
            refreshSkills(); _skillEditor.value = null
            add(Kind.SYSTEM, "Skill disimpan: /${s.name}")
        } catch (e: Exception) {
            add(Kind.ERROR, e.message ?: "Gagal menyimpan skill")
        }
    }

    private fun listSkills() {
        val l = skills.list()
        add(Kind.SYSTEM, if (l.isEmpty())
            "Belum ada skill.\n/skill new — buat skill\n!skill <url-repo> — pasang dari GitHub\n/skill import <path> — impor dari workspace"
        else l.joinToString("\n") { "/${it.name}  " + (if (it.userLevel) "" else "[proyek] ") + "— " + it.description.take(90) } +
            "\n\n/skill new | edit | show | remove | import | install")
    }

    private fun skillCommand(arg: String) {
        val a = arg.split(Regex("\\s+"), limit = 2)
        val rest = a.getOrNull(1)?.trim().orEmpty()
        when (a.firstOrNull().orEmpty()) {
            "new" -> _skillEditor.value = SkillDraft("", "", "", true)
            "edit" -> {
                val s = skills.find(rest)?.takeIf { it.userLevel }
                if (s == null) add(Kind.ERROR, "Skill pribadi '$rest' tidak ditemukan")
                else _skillEditor.value = SkillDraft(s.name, s.description, s.body, false)
            }
            "show" -> {
                val s = skills.find(rest)
                if (s == null) add(Kind.ERROR, "Skill '$rest' tidak ditemukan")
                else add(Kind.SYSTEM, "/${s.name} — ${s.description}\n${s.dir.path}\n\n${s.body.take(3000)}")
            }
            "remove", "rm" -> {
                add(Kind.SYSTEM, if (skills.remove(rest)) "Skill dihapus." else "Skill pribadi '$rest' tidak ditemukan.")
                refreshSkills()
            }
            "import" -> try {
                val s = skills.importPath(tools.resolve(rest))
                refreshSkills(); add(Kind.SYSTEM, "Skill diimpor: /${s.name}")
            } catch (e: Exception) { add(Kind.ERROR, e.message ?: "Gagal impor") }
            "install" -> installSkill(rest)
            else -> listSkills()
        }
    }

    private fun installSkill(url: String) {
        if (url.isBlank()) {
            add(Kind.SYSTEM, "Pemakaian: !skill <url>\n  !skill https://github.com/owner/repo\n" +
                "  !skill https://github.com/owner/repo/tree/main/skills/nama\n  !skill https://.../SKILL.md  atau  .zip")
            return
        }
        _busy.value = true
        job = viewModelScope.launch {
            try {
                add(Kind.TOOL, "skill install(${url.take(120)})")
                val res = skills.installFromUrl(url.split(Regex("\\s+")).first()) { add(Kind.RESULT, it) }
                refreshSkills()
                add(Kind.SYSTEM, "Terpasang ${res.size} skill: " + res.joinToString(" ") { "/${it.name}" } +
                    "\nSkill dari sumber luar memuat instruksi untuk agent. Periksa dengan /skill show <nama>; " +
                    "izin edit/bash tetap diminta sesuai mode.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                add(Kind.ERROR, "Gagal memasang skill: ${e.message}")
            } finally { _busy.value = false }
        }
    }

    // ---------- provider ----------
    private fun ready(): Boolean {
        val c = store.config()
        return (c.key.isNotEmpty() || c.provider == Provider.CUSTOM) && c.baseUrl.isNotEmpty() && c.model.isNotEmpty()
    }

    private fun refreshLabel() {
        _providerLabel.value = "${store.provider.id} · ${store.model.ifEmpty { "?" }}"
    }

    fun activeProvider(): Provider = store.provider
    fun providerForm(p: Provider) = ProviderForm(store.keyFor(p).isNotEmpty(), store.modelFor(p), store.baseUrlFor(p))
    fun openSettings(open: Boolean) { _showSettings.value = open }

    fun saveSettings(p: Provider, key: String, model: String, baseUrl: String) {
        store.provider = p
        if (key.isNotBlank()) store.setKey(p, key.trim())
        store.setModel(p, model.trim())
        val b = baseUrl.trim()
        store.setBaseUrl(p, if (b == p.baseUrl) "" else b)
        refreshLabel()
        _showSettings.value = false
        add(Kind.SYSTEM, "Provider: ${p.label} · ${store.model.ifEmpty { "?" }}" +
            if (ready()) "" else "\n(lengkapi API key/model/base URL)")
    }

    companion object {
        private const val HELP = "/provider [id]  lihat/ganti penyedia (anthropic, openai, gemini, openrouter, deepseek, groq, mistral, custom)\n" +
            "/key [provider] <apikey>  simpan API key\n/model [id]  /models  /baseurl <url>  /settings (atau ketuk ⚙)\n" +
            "/mode [m]       default | acceptEdits | plan | bypass (tap chip di atas untuk ganti)\n" +
            "/permissions    lihat/hapus aturan allow\n/memory  /init   AGADEX.md (atau ketik: # catatan)\n" +
            "/compact [hint] padatkan konteks\n/cost  /context  pemakaian token\n/clear  /resume [n]  /export\n" +
            "/mcp [add|remove|reconnect]\n/todos  /status  /workspace  /pwd  /ls\n" +
            "/effort [low|medium|high|xhigh|ultra|ultracode+]  /hidebash (sembunyikan bash)\n" +
            "/skills  /skill new|edit|show|remove|import  /<nama-skill> [argumen]\n!skill <url>   pasang skill dari repo GitHub/.zip/SKILL.md\n" +
            "!perintah       jalankan shell langsung\n@path         sisipkan isi file ke prompt"
    }
}
