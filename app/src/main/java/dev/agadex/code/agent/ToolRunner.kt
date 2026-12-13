package dev.agadex.code.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Paths
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Tool bawaan. Semua akses file dikurung di dalam workspace. */
class ToolRunner(initialRoot: File, private val http: OkHttpClient, readRoots: List<File> = emptyList()) {
    private val extraRead: List<File> = readRoots.map { it.apply { mkdirs() }.canonicalFile }

    var root: File = initialRoot.apply { mkdirs() }.canonicalFile
        private set

    fun setRoot(f: File) { f.mkdirs(); root = f.canonicalFile }

    companion object {
        const val MAX_OUT = 20_000
        val EDIT_TOOLS = setOf("write_file", "edit_file", "multi_edit")
        val MUTATING = EDIT_TOOLS + "bash"
        val READ_ONLY = setOf("read_file", "list_dir", "glob", "grep", "web_fetch")
    }

    private fun def(name: String, desc: String, props: JSONObject, required: List<String>) =
        JSONObject().put("name", name).put("description", desc).put(
            "input_schema",
            JSONObject().put("type", "object").put("properties", props).put("required", JSONArray(required))
        )

    private fun p(type: String, d: String) = JSONObject().put("type", type).put("description", d)

    private val editItem = JSONObject().put("type", "object").put(
        "properties",
        JSONObject().put("old_string", p("string", "Exact text to replace"))
            .put("new_string", p("string", "Replacement text"))
            .put("replace_all", p("boolean", "Replace every occurrence"))
    ).put("required", JSONArray(listOf("old_string", "new_string")))

    val defs: List<JSONObject> = listOf(
        def("read_file", "Read a text file with line numbers. Use offset/limit for large files.",
            JSONObject().put("path", p("string", "Path relative to workspace"))
                .put("offset", p("integer", "1-based start line"))
                .put("limit", p("integer", "Max lines (default 2000)")), listOf("path")),
        def("write_file", "Create or overwrite a file. Read existing files before overwriting.",
            JSONObject().put("path", p("string", "File path")).put("content", p("string", "Full file content")),
            listOf("path", "content")),
        def("edit_file", "Replace exact text in a file. old_string must be unique unless replace_all is true.",
            JSONObject().put("path", p("string", "File path"))
                .put("old_string", p("string", "Exact text to replace"))
                .put("new_string", p("string", "Replacement"))
                .put("replace_all", p("boolean", "Replace all occurrences")),
            listOf("path", "old_string", "new_string")),
        def("multi_edit", "Apply several edits to one file atomically, in order.",
            JSONObject().put("path", p("string", "File path"))
                .put("edits", JSONObject().put("type", "array").put("items", editItem)
                    .put("description", "Edits applied sequentially")),
            listOf("path", "edits")),
        def("list_dir", "List directory entries.",
            JSONObject().put("path", p("string", "Directory (default .)")), emptyList()),
        def("glob", "Find files by glob pattern, e.g. **/*.kt",
            JSONObject().put("pattern", p("string", "Glob pattern")), listOf("pattern")),
        def("grep", "Search file contents with a regex.",
            JSONObject().put("pattern", p("string", "Regex"))
                .put("path", p("string", "Restrict to this file/dir")), listOf("pattern")),
        def("bash", "Run a shell command with Android /system/bin/sh (toybox) in the workspace. " +
            "No root, no package manager. Default timeout 60s.",
            JSONObject().put("command", p("string", "Shell command"))
                .put("timeout_ms", p("integer", "Timeout in ms (max 300000)")), listOf("command")),
        def("web_fetch", "Fetch a URL (http/https) and return its text content (HTML is stripped).",
            JSONObject().put("url", p("string", "URL")), listOf("url")),
        def("todo_write", "Create/update the task list for multi-step work. Send the full list each time. " +
            "Exactly one item should be in_progress at a time.",
            JSONObject().put("todos", JSONObject().put("type", "array").put("items",
                JSONObject().put("type", "object").put("properties",
                    JSONObject().put("content", p("string", "Task in imperative form"))
                        .put("status", JSONObject().put("type", "string")
                            .put("enum", JSONArray(listOf("pending", "in_progress", "completed"))))
                        .put("activeForm", p("string", "Present-continuous form")))
                    .put("required", JSONArray(listOf("content", "status", "activeForm"))))),
            listOf("todos"))
    )

    val taskDef: JSONObject = def("task",
        "Launch a read-only research subagent with a fresh context for broad searches or exploration. " +
            "It returns one final report. Use it to keep the main context small.",
        JSONObject().put("description", p("string", "Short title (3-5 words)"))
            .put("prompt", p("string", "Detailed instructions; say exactly what to report back")),
        listOf("description", "prompt"))

    val skillDef: JSONObject = def("skill",
        "Load the full instructions of a skill by name. Use it when the user's request matches a skill " +
            "listed under 'Available skills' in the system prompt. Then follow the returned instructions.",
        JSONObject().put("name", p("string", "Skill name"))
            .put("args", p("string", "Optional arguments for the skill")), listOf("name"))

    val exitPlanDef: JSONObject = def("exit_plan_mode",
        "In plan mode only: present your finished plan to the user for approval.",
        JSONObject().put("plan", p("string", "The plan in markdown")), listOf("plan"))

    /** Tulis hanya di workspace; baca juga boleh di direktori skill. */
    fun resolve(path: String, forWrite: Boolean = false): File {
        val f = (if (path.startsWith("/")) File(path) else File(root, path)).canonicalFile
        fun within(b: File) = f.path == b.path || f.path.startsWith(b.path + File.separator)
        if (within(root)) return f
        if (!forWrite && extraRead.any { within(it) }) return f
        throw IllegalArgumentException("Path di luar workspace ditolak: $path")
    }

    fun describe(name: String, i: JSONObject): String = when (name) {
        "bash" -> i.optString("command")
        "write_file", "edit_file", "multi_edit", "read_file" -> i.optString("path")
        "glob", "grep" -> i.optString("pattern")
        "web_fetch" -> i.optString("url")
        "task" -> i.optString("description")
        "skill" -> i.optString("name")
        "todo_write" -> "${i.optJSONArray("todos")?.length() ?: 0} item"
        "exit_plan_mode" -> "rencana"
        "list_dir" -> i.optString("path", ".")
        else -> i.toString().take(120)
    }.take(160)

    fun preview(name: String, i: JSONObject): String = when (name) {
        "bash" -> i.optString("command")
        "write_file" -> i.optString("path") + "\n\n" + i.optString("content").take(500)
        "edit_file" -> i.optString("path") + "\n\n- " + i.optString("old_string").take(250) +
            "\n+ " + i.optString("new_string").take(250)
        "multi_edit" -> i.optString("path") + "\n${i.optJSONArray("edits")?.length() ?: 0} edit"
        "web_fetch" -> i.optString("url")
        else -> i.toString().take(500)
    }

    suspend fun run(name: String, input: JSONObject): String = withContext(Dispatchers.IO) {
        try {
            when (name) {
                "read_file" -> readFile(input)
                "write_file" -> {
                    val f = resolve(input.getString("path"), forWrite = true)
                    f.parentFile?.mkdirs()
                    val c = input.getString("content")
                    f.writeText(c)
                    "Menulis ${c.length} karakter ke ${rel(f)}"
                }
                "edit_file" -> {
                    val f = resolve(input.getString("path"), forWrite = true)
                    require(f.isFile) { "File tidak ditemukan" }
                    f.writeText(applyEdit(f.readText(), input.getString("old_string"),
                        input.getString("new_string"), input.optBoolean("replace_all", false)))
                    "Mengedit ${rel(f)}"
                }
                "multi_edit" -> multiEdit(input)
                "list_dir" -> {
                    val d = resolve(input.optString("path", "."))
                    require(d.isDirectory) { "Bukan direktori" }
                    d.listFiles().orEmpty().sortedBy { it.name }
                        .joinToString("\n") { (if (it.isDirectory) "[d] " else "[f] ") + it.name }
                        .ifEmpty { "(kosong)" }
                }
                "glob" -> glob(input.getString("pattern"))
                "grep" -> grep(input)
                "bash" -> bash(input.getString("command"), input.optLong("timeout_ms", 60_000))
                "web_fetch" -> webFetch(input.getString("url"))
                else -> "Error: tool tidak dikenal: $name"
            }
        } catch (e: Exception) {
            "Error: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    fun bashDirect(cmd: String): String = try { bash(cmd, 60_000) } catch (e: Exception) { "Error: ${e.message}" }

    private fun rel(f: File) = f.relativeTo(root).path.ifEmpty { "." }

    private fun readFile(i: JSONObject): String {
        val f = resolve(i.getString("path"))
        require(f.isFile) { "File tidak ditemukan" }
        val off = i.optInt("offset", 1).coerceAtLeast(1)
        val lim = i.optInt("limit", 2000).coerceIn(1, 5000)
        val sb = StringBuilder()
        f.useLines { seq ->
            seq.drop(off - 1).take(lim).forEachIndexed { n, l -> sb.append(off + n).append('\t').append(l).append('\n') }
        }
        return sb.toString().take(MAX_OUT).ifEmpty { "(file kosong)" }
    }

    private fun countOcc(t: String, s: String): Int {
        var c = 0
        var i = t.indexOf(s)
        while (i >= 0) { c++; i = t.indexOf(s, i + s.length) }
        return c
    }

    private fun applyEdit(text: String, old: String, new: String, all: Boolean): String {
        require(old.isNotEmpty()) { "old_string kosong" }
        val count = countOcc(text, old)
        require(count > 0) { "old_string tidak ditemukan" }
        require(all || count == 1) { "old_string muncul $count kali; beri konteks lebih atau pakai replace_all" }
        return text.replace(old, new)
    }

    private fun multiEdit(i: JSONObject): String {
        val f = resolve(i.getString("path"), forWrite = true)
        require(f.isFile) { "File tidak ditemukan" }
        var text = f.readText()
        val edits = i.getJSONArray("edits")
        for (k in 0 until edits.length()) {
            val e = edits.getJSONObject(k)
            text = applyEdit(text, e.getString("old_string"), e.getString("new_string"), e.optBoolean("replace_all", false))
        }
        f.writeText(text)
        return "Mengedit ${rel(f)} (${edits.length()} edit)"
    }

    private fun glob(pattern: String): String {
        val m = FileSystems.getDefault().getPathMatcher("glob:$pattern")
        return root.walkTopDown().filter { it.isFile }
            .map { it.relativeTo(root).path }
            .filter { m.matches(Paths.get(it)) }
            .take(200).joinToString("\n").ifEmpty { "(tidak ada hasil)" }
    }

    private fun grep(i: JSONObject): String {
        val re = Regex(i.getString("pattern"))
        val base = resolve(i.optString("path", "."))
        val out = ArrayList<String>()
        for (f in base.walkTopDown()) {
            if (out.size >= 100) break
            if (!f.isFile || f.length() > 1_000_000) continue
            try {
                f.useLines { seq ->
                    seq.forEachIndexed { n, l ->
                        if (out.size < 100 && re.containsMatchIn(l)) out.add("${rel(f)}:${n + 1}: ${l.take(200)}")
                    }
                }
            } catch (_: Exception) { }
        }
        return out.joinToString("\n").ifEmpty { "(tidak ada hasil)" }
    }

    private fun bash(cmd: String, timeoutMs: Long): String {
        val pb = ProcessBuilder("/system/bin/sh", "-c", cmd).directory(root).redirectErrorStream(true)
        pb.environment()["HOME"] = root.path
        val proc = pb.start()
        val buf = StringBuilder()
        val reader = thread {
            try {
                proc.inputStream.bufferedReader().use { r ->
                    val c = CharArray(4096)
                    while (true) {
                        val n = r.read(c)
                        if (n < 0) break
                        if (buf.length < MAX_OUT) buf.append(c, 0, n)
                    }
                }
            } catch (_: Exception) { }
        }
        val limit = timeoutMs.coerceIn(1_000, 300_000)
        val done = proc.waitFor(limit, TimeUnit.MILLISECONDS)
        if (!done) proc.destroyForcibly()
        reader.join(2000)
        val tail = if (done) "\n[exit ${proc.exitValue()}]" else "\n[timeout ${limit / 1000}s, proses dihentikan]"
        return buf.toString().take(MAX_OUT) + tail
    }

    private fun webFetch(url: String): String {
        require(url.startsWith("http://") || url.startsWith("https://")) { "URL harus http(s)" }
        val req = Request.Builder().url(url).header("User-Agent", "AgadexCode/0.4").build()
        http.newCall(req).execute().use { r ->
            val ct = r.header("Content-Type") ?: ""
            var t = r.peekBody(2_000_000).string()
            if (ct.contains("html", ignoreCase = true)) {
                t = t.replace(Regex("(?is)<(script|style|noscript)[^>]*>.*?</\\1>"), " ")
                    .replace(Regex("(?s)<!--.*?-->"), " ")
                    .replace(Regex("(?s)<[^>]+>"), " ")
                    .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<")
                    .replace("&gt;", ">").replace("&quot;", "\"")
                    .replace(Regex("[ \\t]+"), " ")
                    .replace(Regex("\\n\\s*\\n+"), "\n\n")
            }
            return "HTTP ${r.code}\n" + t.trim().take(30_000)
        }
    }
}
