package dev.agadex.code.agent

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Simpan/muat sesi (riwayat API + isi layar) agar bisa /resume. */
class SessionStore(private val dir: File) {
    data class Meta(val id: String, val title: String, val updated: Long)

    init { dir.mkdirs() }

    fun save(id: String, title: String, history: JSONArray, lines: List<Line>) {
        val ls = JSONArray()
        lines.takeLast(300).forEach {
            ls.put(JSONObject().put("id", it.id).put("kind", it.kind.name).put("text", it.text).put("tag", it.tag))
        }
        val o = JSONObject().put("id", id).put("title", title)
            .put("updated", System.currentTimeMillis()).put("history", history).put("lines", ls)
        File(dir, "$id.json").writeText(o.toString())
    }

    fun list(): List<Meta> = dir.listFiles { f -> f.extension == "json" }.orEmpty()
        .sortedByDescending { it.lastModified() }.take(20)
        .mapNotNull {
            try {
                val o = JSONObject(it.readText())
                Meta(o.getString("id"), o.optString("title"), o.optLong("updated"))
            } catch (_: Exception) { null }
        }.sortedByDescending { it.updated }

    fun load(id: String): Pair<JSONArray, List<Line>>? = try {
        val o = JSONObject(File(dir, "$id.json").readText())
        val ls = o.getJSONArray("lines")
        Pair(o.getJSONArray("history"), (0 until ls.length()).map {
            val l = ls.getJSONObject(it)
            Line(l.getLong("id"), Kind.valueOf(l.getString("kind")), l.getString("text"), l.optString("tag", ""))
        })
    } catch (_: Exception) { null }
}
