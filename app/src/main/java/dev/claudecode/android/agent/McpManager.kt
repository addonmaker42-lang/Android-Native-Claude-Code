package dev.claudecode.android.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/** Klien MCP minimal (Streamable HTTP, JSON-RPC): initialize, tools/list, tools/call. */
class McpManager(private val http: OkHttpClient, private val store: SecureStore) {
    data class Server(val name: String, val url: String, val token: String)

    private class Conn(val server: Server) {
        var session: String? = null
        var tools = JSONArray()
        var nextId = 1
    }

    private val jsonType = "application/json".toMediaType()
    private val conns = LinkedHashMap<String, Conn>()
    private val failed = HashSet<String>()
    private val routes = HashMap<String, Pair<String, String>>()

    fun servers(): List<Server> {
        val arr = try { JSONArray(store.mcpJson) } catch (_: Exception) { JSONArray() }
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Server(o.getString("name"), o.getString("url"), o.optString("token"))
        }
    }

    private fun save(list: List<Server>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("name", it.name).put("url", it.url).put("token", it.token)) }
        store.mcpJson = arr.toString()
    }

    fun add(s: Server) { save(servers().filter { it.name != s.name } + s); conns.remove(s.name); failed.remove(s.name) }

    fun remove(name: String): Boolean {
        val before = servers()
        val after = before.filter { it.name != name }
        save(after); conns.remove(name); failed.remove(name)
        return after.size != before.size
    }

    fun reconnect() { conns.clear(); failed.clear(); routes.clear() }

    fun status(name: String): String = when {
        conns.containsKey(name) -> "terhubung (${conns[name]!!.tools.length()} tool)"
        name in failed -> "gagal"
        else -> "belum terhubung"
    }

    private fun san(s: String) = s.replace(Regex("[^a-zA-Z0-9_-]"), "_")
    private fun apiName(server: String, tool: String) = ("mcp__" + san(server) + "__" + san(tool)).take(64)

    suspend fun refresh(): List<String> {
        val errors = mutableListOf<String>()
        val current = servers()
        conns.keys.retainAll(current.map { it.name }.toSet())
        for (s in current) {
            if (conns.containsKey(s.name) || s.name in failed) continue
            try { conns[s.name] = connect(s) } catch (e: Exception) {
                failed.add(s.name); errors.add("MCP ${s.name}: ${e.message}")
            }
        }
        routes.clear()
        for (c in conns.values) for (i in 0 until c.tools.length()) {
            val t = c.tools.getJSONObject(i)
            routes[apiName(c.server.name, t.getString("name"))] = c.server.name to t.getString("name")
        }
        return errors
    }

    fun isMcp(name: String) = routes.containsKey(name)

    fun definitions(): List<JSONObject> = conns.values.flatMap { c ->
        (0 until c.tools.length()).map { i ->
            val t = c.tools.getJSONObject(i)
            JSONObject().put("name", apiName(c.server.name, t.getString("name")))
                .put("description", "[MCP ${c.server.name}] " + t.optString("description"))
                .put("input_schema", t.optJSONObject("inputSchema")
                    ?: JSONObject().put("type", "object").put("properties", JSONObject()))
        }
    }

    private suspend fun connect(s: Server): Conn = withContext(Dispatchers.IO) {
        val c = Conn(s)
        rpc(c, "initialize", JSONObject().put("protocolVersion", "2025-03-26")
            .put("capabilities", JSONObject())
            .put("clientInfo", JSONObject().put("name", "claude-code-android").put("version", "0.2.0")))
        post(c, JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized"), null)
        c.tools = rpc(c, "tools/list", JSONObject()).optJSONArray("tools") ?: JSONArray()
        c
    }

    suspend fun call(apiName: String, input: JSONObject): String = withContext(Dispatchers.IO) {
        val route = routes[apiName] ?: return@withContext "Error: tool MCP tidak dikenal"
        val c = conns[route.first] ?: return@withContext "Error: server MCP tidak terhubung"
        try {
            val r = rpc(c, "tools/call", JSONObject().put("name", route.second).put("arguments", input))
            val content = r.optJSONArray("content") ?: JSONArray()
            val sb = StringBuilder()
            for (i in 0 until content.length()) {
                val b = content.getJSONObject(i)
                if (b.optString("type") == "text") sb.append(b.optString("text")).append('\n')
                else sb.append("[${b.optString("type")}]\n")
            }
            (if (r.optBoolean("isError")) "Error: " else "") + sb.toString().trim().take(ToolRunner.MAX_OUT)
        } catch (e: Exception) {
            "Error: ${e.message}"
        }
    }

    private fun rpc(c: Conn, method: String, params: JSONObject): JSONObject {
        val id = c.nextId++
        val resp = post(c, JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", method).put("params", params), id)
            ?: throw IOException("respons kosong")
        resp.optJSONObject("error")?.let { throw IOException(it.optString("message")) }
        return resp.optJSONObject("result") ?: JSONObject()
    }

    private fun post(c: Conn, body: JSONObject, expectId: Int?): JSONObject? {
        val rb = Request.Builder().url(c.server.url)
            .header("Accept", "application/json, text/event-stream")
            .post(body.toString().toRequestBody(jsonType))
        c.session?.let { rb.header("Mcp-Session-Id", it) }
        if (c.server.token.isNotEmpty()) rb.header("Authorization", "Bearer ${c.server.token}")
        http.newCall(rb.build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            r.header("Mcp-Session-Id")?.let { c.session = it }
            if (expectId == null) return null
            val ct = r.header("Content-Type") ?: ""
            val text = r.body?.string() ?: ""
            if (ct.contains("event-stream")) {
                for (line in text.lines()) {
                    if (!line.startsWith("data:")) continue
                    val d = line.removePrefix("data:").trim()
                    if (d.isEmpty()) continue
                    val o = try { JSONObject(d) } catch (_: Exception) { continue }
                    if (o.optInt("id", -1) == expectId && (o.has("result") || o.has("error"))) return o
                }
                throw IOException("tidak ada respons JSON-RPC")
            }
            return JSONObject(text)
        }
    }
}
