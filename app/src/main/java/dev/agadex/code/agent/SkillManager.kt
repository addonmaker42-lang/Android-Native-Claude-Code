package dev.agadex.code.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.zip.ZipInputStream

data class Skill(
    val name: String,
    val description: String,
    val dir: File,
    val body: String,
    val auto: Boolean,          // boleh dipanggil otomatis oleh model lewat tool `skill`
    val argumentHint: String,
    val userLevel: Boolean      // true = skill pribadi (bisa diedit/dihapus)
)

private class ParsedSkill(val meta: Map<String, String>, val body: String)

/** Parser frontmatter sederhana: baris "key: value" + lanjutan berindentasi. */
private fun parseSkill(text: String): ParsedSkill {
    val t = text.replace("\r\n", "\n")
    if (!t.startsWith("---\n")) return ParsedSkill(emptyMap(), t.trim())
    val end = t.indexOf("\n---", 3)
    if (end < 0) return ParsedSkill(emptyMap(), t.trim())
    val head = t.substring(4, end)
    val nl = t.indexOf('\n', end + 1)
    val body = if (nl < 0) "" else t.substring(nl + 1).trim()
    val meta = LinkedHashMap<String, String>()
    var key: String? = null
    for (line in head.lines()) {
        if (line.isNotEmpty() && !line[0].isWhitespace() && line.contains(':')) {
            key = line.substringBefore(':').trim().lowercase()
            val v = line.substringAfter(':').trim()
            meta[key] = if (v in listOf(">", "|", ">-", "|-")) "" else v.trim('"', '\'')
        } else if (key != null && line.isNotBlank()) {
            meta[key] = ((meta[key] ?: "") + " " + line.trim()).trim()
        }
    }
    return ParsedSkill(meta, body)
}

/**
 * Skill = folder berisi SKILL.md (frontmatter name/description + instruksi) dan file pendukung.
 * Lokasi: filesDir/skills (pribadi), serta <workspace>/.agadex/skills dan .claude/skills (proyek).
 */
class SkillManager(
    private val userDir: File,
    private val projectDirs: () -> List<File>,
    private val http: OkHttpClient
) {
    init { userDir.mkdirs() }

    companion object {
        /** Nama perintah bawaan; skill dengan nama ini diberi akhiran -skill. */
        val RESERVED = setOf(
            "help", "key", "provider", "baseurl", "model", "models", "settings", "mode", "permissions",
            "memory", "init", "compact", "cost", "context", "clear", "resume", "sessions", "export",
            "mcp", "todos", "status", "workspace", "pwd", "ls", "skill", "skills"
        )
        private const val MAX_ZIP = 30L * 1024 * 1024
        private const val MAX_TOTAL = 50L * 1024 * 1024

        fun normalizeName(raw: String): String =
            raw.trim().lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(64)
    }

    private fun safeName(raw: String): String {
        var n = normalizeName(raw)
        if (n in RESERVED) n += "-skill"
        return n
    }

    private fun load(dir: File, userLevel: Boolean): Skill? {
        val f = dir.listFiles()?.firstOrNull { it.isFile && it.name.equals("SKILL.md", ignoreCase = true) } ?: return null
        val text = try { f.readText() } catch (_: Exception) { return null }
        val p = parseSkill(text)
        val name = normalizeName(p.meta["name"] ?: dir.name)
        if (name.isEmpty()) return null
        val desc = (p.meta["description"]?.takeIf { it.isNotBlank() }
            ?: p.body.lineSequence().firstOrNull { it.isNotBlank() }?.trim('#', ' ') ?: "").take(300)
        val auto = p.meta["disable-model-invocation"]?.trim()?.lowercase() != "true"
        return Skill(name, desc, dir, p.body, auto, p.meta["argument-hint"] ?: "", userLevel)
    }

    fun list(): List<Skill> {
        val out = LinkedHashMap<String, Skill>()
        fun scan(base: File, user: Boolean) {
            base.listFiles { f -> f.isDirectory }?.sortedBy { it.name }?.forEach { d ->
                load(d, user)?.let { out.putIfAbsent(it.name, it) }
            }
        }
        scan(userDir, true)
        projectDirs().forEach { scan(it, false) }
        return out.values.toList()
    }

    fun find(name: String): Skill? {
        val n = normalizeName(name)
        return list().firstOrNull { it.name == n }
    }

    fun render(s: Skill, args: String): String {
        val b = when {
            s.body.contains("\$ARGUMENTS") -> s.body.replace("\$ARGUMENTS", args)
            args.isNotBlank() -> s.body + "\n\nARGUMENTS: $args"
            else -> s.body
        }
        return "# Skill: ${s.name}\nDirektori skill: ${s.dir.path} " +
            "(file pendukung dibaca dengan read_file; skrip dijalankan lewat bash)\n\n$b"
    }

    /** Buat/timpa skill pribadi dari editor. */
    fun save(name: String, description: String, body: String): Skill {
        val n = safeName(name)
        require(n.isNotEmpty()) { "Nama skill kosong" }
        require(body.isNotBlank()) { "Instruksi skill kosong" }
        val d = File(userDir, n).apply { mkdirs() }
        val desc = description.replace('\n', ' ').trim()
        File(d, "SKILL.md").writeText("---\nname: $n\ndescription: $desc\n---\n\n${body.trim()}\n")
        return load(d, true) ?: throw IOException("Gagal menyimpan skill")
    }

    fun remove(name: String): Boolean {
        val s = find(name)?.takeIf { it.userLevel } ?: return false
        return s.dir.deleteRecursively()
    }

    /** Impor folder (berisi SKILL.md) atau satu file .md dari workspace. */
    fun importPath(src: File): Skill {
        if (src.isFile) {
            require(src.extension.equals("md", true)) { "Hanya file .md atau folder berisi SKILL.md" }
            val p = parseSkill(src.readText())
            val n = safeName(p.meta["name"] ?: src.nameWithoutExtension)
            require(n.isNotEmpty()) { "Nama skill kosong" }
            val d = File(userDir, n).apply { deleteRecursively(); mkdirs() }
            File(d, "SKILL.md").writeText(src.readText())
            return load(d, true) ?: throw IOException("SKILL.md tidak valid")
        }
        require(src.isDirectory) { "Path tidak ditemukan" }
        val meta = load(src, true) ?: throw IOException("Tidak ada SKILL.md di ${src.name}")
        val dest = File(userDir, safeName(meta.name)).apply { deleteRecursively() }
        src.copyRecursively(dest, overwrite = true)
        return load(dest, true) ?: throw IOException("SKILL.md tidak valid")
    }

    // ---------- instal dari URL ----------

    private class Source(val zips: List<String>, val raw: String?, val sub: String, val hint: String)

    private fun hintFor(segs: List<String>): String =
        segs.lastOrNull()?.takeIf { !it.equals("SKILL.md", true) } ?: segs.getOrNull(segs.size - 2) ?: "skill"

    private fun resolveSource(input: String): Source {
        val url = input.trim()
        val uri = try { URI(url) } catch (_: Exception) { throw IOException("URL tidak valid") }
        if (uri.scheme != "https" && uri.scheme != "http") throw IOException("URL harus http(s)")
        val host = (uri.host ?: "").lowercase()
        val path = uri.path ?: ""
        val lower = path.lowercase()
        val segs = path.trim('/').split('/').filter { it.isNotEmpty() }

        if (host == "github.com" && segs.size >= 5 && segs[2] == "blob" && lower.endsWith(".md")) {
            val raw = "https://raw.githubusercontent.com/${segs[0]}/${segs[1]}/${segs[3]}/${segs.drop(4).joinToString("/")}"
            return Source(emptyList(), raw, "", hintFor(segs))
        }
        if (lower.endsWith(".md")) return Source(emptyList(), url, "", hintFor(segs))
        if (lower.endsWith(".zip")) return Source(listOf(url), null, "", (segs.lastOrNull() ?: "skill").removeSuffix(".zip"))
        if (host == "github.com" && segs.size >= 2) {
            val owner = segs[0]
            val repo = segs[1].removeSuffix(".git")
            var ref = "HEAD"
            var sub = ""
            if (segs.size >= 4 && segs[2] == "tree") { ref = segs[3]; sub = segs.drop(4).joinToString("/") }
            val zips = if (ref == "HEAD") listOf(
                "https://github.com/$owner/$repo/archive/HEAD.zip",
                "https://github.com/$owner/$repo/archive/refs/heads/main.zip",
                "https://github.com/$owner/$repo/archive/refs/heads/master.zip"
            ) else listOf("https://github.com/$owner/$repo/archive/$ref.zip")
            return Source(zips, null, sub, repo)
        }
        if (host == "gitlab.com" && segs.size >= 2) {
            val repo = segs[1].removeSuffix(".git")
            return Source(listOf("https://gitlab.com/${segs[0]}/$repo/-/archive/HEAD/$repo-HEAD.zip"), null, "", repo)
        }
        throw IOException("URL tidak didukung. Pakai URL repo GitHub/GitLab, link .zip, atau link SKILL.md")
    }

    private fun download(urls: List<String>, maxBytes: Long): ByteArray {
        var last = "tidak ada URL"
        for (u in urls) {
            val req = Request.Builder().url(u).header("User-Agent", "AgadexCode/0.4").build()
            http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) { last = "HTTP ${r.code} ($u)"; return@use }
                val buf = ByteArrayOutputStream()
                r.body!!.byteStream().use { ins ->
                    val b = ByteArray(8192)
                    var total = 0L
                    while (true) {
                        val n = ins.read(b)
                        if (n < 0) break
                        total += n
                        if (total > maxBytes) throw IOException("File terlalu besar (>${maxBytes / 1_000_000} MB)")
                        buf.write(b, 0, n)
                    }
                }
                return buf.toByteArray()
            }
        }
        throw IOException("Gagal mengunduh: $last (repo private atau URL salah?)")
    }

    private fun extract(data: ByteArray, tmp: File) {
        val root = tmp.canonicalPath
        var total = 0L
        var count = 0
        ZipInputStream(data.inputStream()).use { zin ->
            var e = zin.nextEntry
            while (e != null) {
                val out = File(tmp, e.name).canonicalFile
                if (out.path != root && !out.path.startsWith(root + File.separator)) throw IOException("Zip tidak aman (path traversal)")
                if (++count > 5000) throw IOException("Terlalu banyak file di zip")
                if (e.isDirectory) out.mkdirs() else {
                    out.parentFile?.mkdirs()
                    out.outputStream().use { o ->
                        val b = ByteArray(8192)
                        while (true) {
                            val n = zin.read(b)
                            if (n < 0) break
                            total += n
                            if (total > MAX_TOTAL) throw IOException("Isi zip terlalu besar")
                            o.write(b, 0, n)
                        }
                    }
                }
                e = zin.nextEntry
            }
        }
    }

    suspend fun installFromUrl(url: String, progress: (String) -> Unit): List<Skill> = withContext(Dispatchers.IO) {
        val src = resolveSource(url)
        if (src.raw != null) listOf(installRaw(src, progress)) else installZip(src, progress)
    }

    private fun installRaw(src: Source, progress: (String) -> Unit): Skill {
        progress("Mengunduh SKILL.md…")
        val text = String(download(listOf(src.raw!!), 1_000_000), Charsets.UTF_8)
        val p = parseSkill(text)
        val name = safeName(p.meta["name"] ?: src.hint.removeSuffix(".md").removeSuffix(".MD"))
        if (name.isEmpty()) throw IOException("Nama skill tidak bisa ditentukan")
        val dir = File(userDir, name).apply { deleteRecursively(); mkdirs() }
        File(dir, "SKILL.md").writeText(text)
        progress("• $name")
        return load(dir, true) ?: throw IOException("SKILL.md tidak valid")
    }

    private fun installZip(src: Source, progress: (String) -> Unit): List<Skill> {
        progress("Mengunduh…")
        val data = download(src.zips, MAX_ZIP)
        progress("Mengekstrak ${data.size / 1024} KB…")
        val tmp = File(userDir.parentFile, "skill_tmp_${System.nanoTime()}").apply { mkdirs() }
        try {
            extract(data, tmp)
            val kids = tmp.listFiles().orEmpty()
            val top = if (kids.size == 1 && kids[0].isDirectory) kids[0] else tmp
            val base = if (src.sub.isEmpty()) top else File(top, src.sub).canonicalFile
            if (base.path != top.canonicalPath && !base.path.startsWith(top.canonicalPath + File.separator)) {
                throw IOException("Subpath tidak valid")
            }
            if (!base.exists()) throw IOException("Subpath tidak ditemukan di repo: ${src.sub}")
            val found = base.walkTopDown().onEnter { it.name != ".git" }
                .filter { it.isFile && it.name.equals("SKILL.md", ignoreCase = true) }.take(50).toList()
            if (found.isEmpty()) throw IOException("Tidak ada SKILL.md di sumber ini")
            val out = mutableListOf<Skill>()
            for (f in found) {
                val dir = f.parentFile!!
                val meta = parseSkill(f.readText()).meta
                val atRoot = dir.canonicalPath == top.canonicalPath || dir.canonicalPath == tmp.canonicalPath
                val name = safeName(meta["name"] ?: if (atRoot) src.hint else dir.name)
                if (name.isEmpty()) continue
                val dest = File(userDir, name)
                dest.deleteRecursively()
                dir.copyRecursively(dest, overwrite = true)
                load(dest, true)?.let { out.add(it); progress("• ${it.name} — ${it.description.take(70)}") }
            }
            if (out.isEmpty()) throw IOException("Tidak ada skill valid yang terpasang")
            return out
        } finally {
            tmp.deleteRecursively()
        }
    }
}
