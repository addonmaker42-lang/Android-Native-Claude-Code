package dev.agadex.code.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * Klien untuk API gaya OpenAI (/chat/completions) dengan streaming + tool calling.
 * Riwayat internal berformat Anthropic; di sini dikonversi bolak-balik sehingga
 * provider bisa diganti di tengah sesi.
 */
class OpenAICompatClient {
    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .build()

    private class PendingCall(var id: String, var name: String, val args: StringBuilder)

    suspend fun stream(
        cfg: ProviderConfig,
        system: JSONArray,
        messages: JSONArray,
        tools: JSONArray,
        toolChoiceNone: Boolean,
        reasoning: String?,
        onText: (String) -> Unit
    ): AnthropicClient.Result = withContext(Dispatchers.IO) {
        if (cfg.baseUrl.isBlank()) throw IOException("Base URL belum diset untuk ${cfg.provider.label}")
        if (cfg.model.isBlank()) throw IOException("Model belum diset untuk ${cfg.provider.label} (/model <id> atau /models)")

        val body = JSONObject()
            .put("model", cfg.model)
            .put("stream", true)
            .put("messages", convertMessages(system, messages))
        if (reasoning != null) {
            if (cfg.provider == Provider.OPENROUTER) body.put("reasoning", JSONObject().put("effort", reasoning))
            else body.put("reasoning_effort", reasoning)
        }
        if (cfg.provider != Provider.CUSTOM) body.put("stream_options", JSONObject().put("include_usage", true))
        if (tools.length() > 0) {
            body.put("tools", convertTools(tools))
            if (toolChoiceNone) body.put("tool_choice", "none")
        }
        val payload = body.toString().toRequestBody("application/json".toMediaType())
        val url = cfg.baseUrl.trimEnd('/') + "/chat/completions"
        fun newRequest(): Request {
            val rb = Request.Builder().url(url).post(payload)
            if (cfg.key.isNotEmpty()) rb.header("Authorization", "Bearer ${cfg.key}")
            return rb.build()
        }

        var current: Call? = null
        coroutineContext[Job]?.invokeOnCompletion { if (it != null) current?.cancel() }
        fun retryable(r: Response) = r.code == 429 || r.code == 529 || r.code >= 500
        fun open(): Response {
            val call = http.newCall(newRequest())
            current = call
            return call.execute()
        }

        var attempt = 0
        var resp = open()
        while (retryable(resp) && attempt < 3) {
            resp.close()
            attempt++
            delay(1500L * attempt)
            resp = open()
        }

        resp.use { r ->
            if (!r.isSuccessful) {
                val eb = r.body?.string()?.take(800) ?: ""
                if (r.code == 400 && reasoning != null && eb.lowercase().contains("reasoning")) {
                    throw ParamRejected("HTTP 400: ${eb.take(300)}")
                }
                throw IOException("HTTP ${r.code}: ${eb.take(500)}")
            }
            val source = r.body!!.source()
            val text = StringBuilder()
            val calls = sortedMapOf<Int, PendingCall>()
            var finish: String? = null
            var inT = 0; var cr = 0; var outT = 0
            var auto = 0
            var lastIdx = 0
            while (true) {
                val line = source.readUtf8Line() ?: break
                if (!line.startsWith("data:")) continue
                val data = line.removePrefix("data:").trim()
                if (data.isEmpty()) continue
                if (data == "[DONE]") break
                val ev = try { JSONObject(data) } catch (_: Exception) { continue }
                ev.optJSONObject("error")?.let { throw IOException(it.optString("message", it.toString())) }
                ev.optJSONObject("usage")?.let { u ->
                    val pt = u.optInt("prompt_tokens")
                    cr = u.optJSONObject("prompt_tokens_details")?.optInt("cached_tokens") ?: 0
                    inT = (pt - cr).coerceAtLeast(0)
                    outT = u.optInt("completion_tokens")
                }
                val choices = ev.optJSONArray("choices") ?: continue
                if (choices.length() == 0) continue
                val ch = choices.getJSONObject(0)
                ch.optJSONObject("delta")?.also { d ->
                    if (!d.isNull("content")) {
                        val c = d.getString("content")
                        if (c.isNotEmpty()) { text.append(c); onText(c) }
                    }
                    val arr = d.optJSONArray("tool_calls")
                    if (arr != null) for (k in 0 until arr.length()) {
                        val tc = arr.getJSONObject(k)
                        val newId = if (tc.isNull("id")) "" else tc.optString("id")
                        var idx = when {
                            tc.has("index") && !tc.isNull("index") -> tc.getInt("index")
                            newId.isNotEmpty() -> auto++
                            else -> lastIdx
                        }
                        val existing = calls[idx]
                        if (existing != null && existing.id.isNotEmpty() && newId.isNotEmpty() && newId != existing.id) {
                            idx = calls.lastKey() + 1
                        }
                        lastIdx = idx
                        val pc = calls.getOrPut(idx) { PendingCall("", "", StringBuilder()) }
                        if (newId.isNotEmpty()) pc.id = newId
                        val fn = tc.optJSONObject("function")
                        if (fn != null) {
                            if (!fn.isNull("name") && fn.optString("name").isNotEmpty()) pc.name = fn.getString("name")
                            if (!fn.isNull("arguments")) pc.args.append(fn.getString("arguments"))
                        }
                    }
                }
                if (!ch.isNull("finish_reason")) finish = ch.getString("finish_reason")
            }

            val out = JSONArray()
            if (text.isNotEmpty()) out.put(JSONObject().put("type", "text").put("text", text.toString()))
            var n = 0
            for (pc in calls.values) {
                if (pc.name.isEmpty()) continue
                val input = try {
                    if (pc.args.isBlank()) JSONObject() else JSONObject(pc.args.toString())
                } catch (_: Exception) { JSONObject() }
                out.put(JSONObject().put("type", "tool_use")
                    .put("id", pc.id.ifEmpty { "call_${System.nanoTime()}_${n++}" })
                    .put("name", pc.name).put("input", input))
            }
            val hasCalls = (0 until out.length()).any { out.getJSONObject(it).getString("type") == "tool_use" }
            val stop = when {
                hasCalls -> "tool_use"
                finish == "length" -> "max_tokens"
                else -> "end_turn"
            }
            AnthropicClient.Result(out, stop, Usage(inT, 0, cr, outT))
        }
    }

    private fun convertTools(tools: JSONArray): JSONArray {
        val out = JSONArray()
        for (i in 0 until tools.length()) {
            val t = tools.getJSONObject(i)
            val schema = JSONObject(t.getJSONObject("input_schema").toString())
            if (schema.optJSONArray("required")?.length() == 0) schema.remove("required")
            out.put(JSONObject().put("type", "function").put("function",
                JSONObject().put("name", t.getString("name"))
                    .put("description", t.optString("description"))
                    .put("parameters", schema)))
        }
        return out
    }

    private fun convertMessages(system: JSONArray, messages: JSONArray): JSONArray {
        val out = JSONArray()
        val sys = (0 until system.length()).joinToString("\n\n") { system.getJSONObject(it).optString("text") }
        if (sys.isNotBlank()) out.put(JSONObject().put("role", "system").put("content", sys))
        for (i in 0 until messages.length()) {
            val m = messages.getJSONObject(i)
            val role = m.getString("role")
            val c = m.opt("content")
            if (c is String) { out.put(JSONObject().put("role", role).put("content", c)); continue }
            val blocks = c as? JSONArray ?: continue
            if (role == "assistant") {
                val text = StringBuilder()
                val calls = JSONArray()
                for (k in 0 until blocks.length()) {
                    val b = blocks.getJSONObject(k)
                    when (b.optString("type")) {
                        "text" -> text.append(b.optString("text"))
                        "tool_use" -> calls.put(JSONObject().put("id", b.getString("id")).put("type", "function")
                            .put("function", JSONObject().put("name", b.getString("name"))
                                .put("arguments", b.optJSONObject("input")?.toString() ?: "{}")))
                    }
                }
                val msg = JSONObject().put("role", "assistant")
                msg.put("content", if (text.isEmpty()) JSONObject.NULL else text.toString())
                if (calls.length() > 0) msg.put("tool_calls", calls)
                out.put(msg)
            } else {
                val texts = StringBuilder()
                for (k in 0 until blocks.length()) {
                    val b = blocks.getJSONObject(k)
                    when (b.optString("type")) {
                        "tool_result" -> {
                            val rc = b.opt("content")
                            val s = if (rc is String) rc else rc?.toString() ?: ""
                            out.put(JSONObject().put("role", "tool")
                                .put("tool_call_id", b.getString("tool_use_id")).put("content", s))
                        }
                        "text" -> texts.append(b.optString("text")).append('\n')
                    }
                }
                if (texts.isNotBlank()) out.put(JSONObject().put("role", "user").put("content", texts.toString().trim()))
            }
        }
        return out
    }
}
