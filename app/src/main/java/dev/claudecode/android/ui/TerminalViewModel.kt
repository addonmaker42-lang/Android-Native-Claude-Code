package dev.claudecode.android.ui

import android.app.Application
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.claudecode.android.KeepAliveService
import dev.claudecode.android.agent.*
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

class Approval(val req: PermissionRequest, val answer: CompletableDeferred<Decision>)

private const val BASE_PROMPT = """You are Claude Code, an interactive coding agent running natively inside an Android app (terminal-style UI).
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
- Follow conventions you find in the codebase and in CLAUDE.md.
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
        if (store.externalWorkspace) externalRoot() ?: internalRoot else internalRoot, http
    )
    private val client = AnthropicClient()
    private val mcp = McpManager(http, store)
    private val perms = PermissionManager(store)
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

    private val ui = object : AgentUi {
        override fun assistantStart(): Long = add(Kind.ASSISTANT, "")
        override fun assistantText(id: Long, text: String) = setText(id, text)
        override fun assistantDiscard(id: Long) = remove(id)
        override fun toolCall(depth: Int, text: String) { add(Kind.TOOL, "  ".repeat(depth) + text) }
        override fun toolResult(depth: Int, text: String) { add(Kind.RESULT, "  ".repeat(depth) + text.take(600)) }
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

    private val agent = Agent(client, tools, mcp, perms, ui, store) { buildSystem() }

    init {
        perms.onChange = { _mode.value = it }
        add(Kind.SYSTEM, "✻ Claude Code untuk Android v0.2\nWorkspace: ${tools.root.path}\nKetik /help untuk bantuan.")
        if (store.apiKey.isEmpty()) add(Kind.SYSTEM, "Belum ada API key. Jalankan: /key sk-ant-...")
    }

    // ---------- helpers ----------
    private fun add(kind: Kind, text: String): Long {
        val id = ids.getAndIncrement()
        _lines.update { it + Line(id, kind, text) }
        return id
    }

    private fun setText(id: Long, text: String) =
        _lines.update { l -> l.map { if (it.id == id) it.copy(text = text) else it } }

    private fun remove(id: Long) = _lines.update { l -> l.filter { it.id != id } }

    private fun memory(): String {
        val parts = mutableListOf<String>()
        File(app.filesDir, "CLAUDE.md").takeIf { it.isFile }?.let { parts.add("## Pengguna\n" + it.readText()) }
        File(tools.root, "CLAUDE.md").takeIf { it.isFile }?.let { parts.add("## Proyek\n" + it.readText()) }
        return parts.joinToString("\n\n").take(20_000)
    }

    private fun buildSystem(): JSONArray {
        val sb = StringBuilder(BASE_PROMPT)
        sb.append("\n\n# Environment\nWorkspace: ${tools.root.path}\nDate: ${LocalDate.now()}")
            .append("\nPlatform: Android ${Build.VERSION.RELEASE} (${Build.MODEL})")
            .append("\nPermission mode: ${perms.mode.label}")
        memory().takeIf { it.isNotBlank() }?.let { sb.append("\n\n# Memory (CLAUDE.md)\n").append(it) }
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
            text.startsWith("!") -> bashDirect(text.drop(1).trim())
            text.startsWith("#") -> addMemory(text.drop(1).trim())
            else -> prompt(text, text)
        }
    }

    private fun prompt(display: String, body: String) {
        if (store.apiKey.isEmpty()) { add(Kind.ERROR, "Set API key dulu: /key sk-ant-..."); return }
        add(Kind.USER, display)
        if (title.isEmpty()) title = display.take(60)
        val expanded = expandMentions(body)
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
        add(Kind.TOOL, "bash($cmd)")
        _busy.value = true
        job = viewModelScope.launch {
            try { add(Kind.RESULT, tools.run("bash", JSONObject().put("command", cmd)).take(4000)) }
            finally { _busy.value = false }
        }
    }

    private fun addMemory(note: String) {
        if (note.isEmpty()) return
        File(tools.root, "CLAUDE.md").appendText("- $note\n")
        add(Kind.SYSTEM, "Ditambahkan ke CLAUDE.md: $note")
    }

    private fun customCommand(name: String): File? =
        listOf(File(tools.root, ".claude/commands/$name.md"), File(app.filesDir, "commands/$name.md"))
            .firstOrNull { it.isFile }

    private fun customCommandNames(): List<String> =
        listOf(File(tools.root, ".claude/commands"), File(app.filesDir, "commands"))
            .flatMap { d -> d.listFiles { f -> f.extension == "md" }.orEmpty().map { it.nameWithoutExtension } }.sorted()

    private fun fmt(ms: Long) = SimpleDateFormat("dd MMM HH:mm", Locale.getDefault()).format(Date(ms))

    private fun command(text: String) {
        val parts = text.split(Regex("\\s+"), limit = 2)
        val cmd = parts[0]
        val arg = parts.getOrNull(1)?.trim().orEmpty()
        when (cmd) {
            "/help" -> add(Kind.SYSTEM, HELP + customCommandNames().let {
                if (it.isEmpty()) "" else "\nCustom: " + it.joinToString(" ") { n -> "/$n" } })
            "/key" -> if (arg.isEmpty()) add(Kind.ERROR, "Pemakaian: /key sk-ant-...")
                else { store.apiKey = arg; add(Kind.SYSTEM, "API key tersimpan (terenkripsi).") }
            "/model" -> if (arg.isEmpty())
                add(Kind.SYSTEM, "Model: ${store.model}\nContoh: claude-opus-5-5, claude-sonnet-5-5, claude-haiku-5-5")
                else { store.model = arg; add(Kind.SYSTEM, "Model diganti ke $arg") }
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
                add(Kind.SYSTEM, if (m.isBlank()) "CLAUDE.md kosong. Tambah catatan dengan: # catatan   atau /init" else m)
            }
            "/init" -> prompt("/init",
                "Analyze this workspace and create a concise CLAUDE.md at its root: project overview, how to build/run/test, " +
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
            "/status" -> add(Kind.SYSTEM, "Model: ${store.model}\nMode: ${perms.mode.label}\nWorkspace: ${tools.root.path}\n" +
                "API key: ${if (store.apiKey.isEmpty()) "belum diset" else "tersimpan"}\nMCP: ${mcp.servers().size} server\n" +
                "Aturan allow: ${perms.rules().size}\nSesi: $sessionId\nKonteks: ${_ctx.value} token")
            "/workspace" -> workspaceCommand(arg)
            "/pwd" -> add(Kind.SYSTEM, tools.root.path)
            "/ls" -> add(Kind.SYSTEM, tools.root.listFiles().orEmpty().sortedBy { it.name }
                .joinToString("\n") { it.name + if (it.isDirectory) "/" else "" }.ifEmpty { "(kosong)" })
            else -> {
                val f = customCommand(cmd.removePrefix("/"))
                if (f == null) add(Kind.ERROR, "Perintah tidak dikenal. /help")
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

    companion object {
        private const val HELP = "/key <apikey>   simpan API key\n/model [nama]   lihat/ganti model\n" +
            "/mode [m]       default | acceptEdits | plan | bypass (tap chip di atas untuk ganti)\n" +
            "/permissions    lihat/hapus aturan allow\n/memory  /init   CLAUDE.md (atau ketik: # catatan)\n" +
            "/compact [hint] padatkan konteks\n/cost  /context  pemakaian token\n/clear  /resume [n]  /export\n" +
            "/mcp [add|remove|reconnect]\n/todos  /status  /workspace  /pwd  /ls\n" +
            "!perintah       jalankan shell langsung\n@path         sisipkan isi file ke prompt"
    }
}
