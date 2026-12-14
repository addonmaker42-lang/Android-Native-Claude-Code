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

/** Klien Messages API: streaming SSE, extended thinking, usage, prompt caching, retry 429/5xx/529. */
class AnthropicClient {
    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .build()

    class Result(val content: JSONArray, val stopReason: String?, val usage: Usage)

    /** Buang blok thinking dari riwayat bila thinking tidak aktif pada permintaan ini. */
    private fun stripThinking(messages: JSONArray): JSONArray {
        var found = false
        val out = JSONArray()
        for (i in 0 until messages.length()) {
            val m = messages.getJSONObject(i)
            val c = m.opt("content")
            if (m.getString("role") == "assistant" && c is JSONArray) {
                val kept = JSONArray()
                for (k in 0 until c.length()) {
                    val b = c.getJSONObject(k)
                    val t = b.optString("type")
                    if (t == "thinking" || t == "redacted_thinking") found = true else kept.put(b)
                }
                if (kept.length() > 0) out.put(JSONObject().put("role", "assistant").put("content", kept))
            } else {
                out.put(m)
            }
        }
        return if (found) out else messages
    }

    suspend fun stream(
        baseUrl: String,
        apiKey: String,
        model: String,
        maxTokens: Int,
        thinkingBudget: Int,
        system: JSONArray,
        messages: JSONArray,
        tools: JSONArray,
        toolChoiceNone: Boolean = false,
        onText: (String) -> Unit
    ): Result = withContext(Dispatchers.IO) {
        val thinking = thinkingBudget >= 1024
        val effectiveMax = if (thinking) maxOf(maxTokens, thinkingBudget + 2048) else maxTokens
        val body = JSONObject()
            .put("model", model)
            .put("max_tokens", effectiveMax)
            .put("stream", true)
            .put("system", system)
            .put("messages", if (thinking) messages else stripThinking(messages))
        if (thinking) body.put("thinking", JSONObject().put("type", "enabled").put("budget_tokens", thinkingBudget))
        if (tools.length() > 0) body.put("tools", tools)
        if (toolChoiceNone) body.put("tool_choice", JSONObject().put("type", "none"))
        val payload = body.toString().toRequestBody("application/json".toMediaType())
        fun newRequest() = Request.Builder()
            .url(baseUrl.trimEnd('/') + "/v1/messages")
            .header("x-api-key", apiKey)
            .header("anthropic-version", "2023-06-01")
            .post(payload)
            .build()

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
                val l = eb.lowercase()
                if (r.code == 400 && (l.contains("thinking") || l.contains("budget_tokens") || l.contains("max_tokens"))) {
                    throw ParamRejected("HTTP 400: ${eb.take(300)}")
                }
                throw IOException("HTTP ${r.code}: ${eb.take(500)}")
            }
            val source = r.body!!.source()
            val blocks = sortedMapOf<Int, JSONObject>()
            val partial = mutableMapOf<Int, StringBuilder>()
            val sigs = mutableMapOf<Int, StringBuilder>()
            var stop: String? = null
            var inT = 0; var cw = 0; var cr = 0; var outT = 0
            while (true) {
                val line = source.readUtf8Line() ?: break
                if (!line.startsWith("data:")) continue
                val data = line.removePrefix("data:").trim()
                if (data.isEmpty()) continue
                val ev = JSONObject(data)
                when (ev.getString("type")) {
                    "message_start" -> ev.optJSONObject("message")?.optJSONObject("usage")?.let {
                        inT = it.optInt("input_tokens"); cw = it.optInt("cache_creation_input_tokens")
                        cr = it.optInt("cache_read_input_tokens"); outT = it.optInt("output_tokens")
                    }
                    "content_block_start" -> {
                        val i = ev.getInt("index")
                        val cb = ev.getJSONObject("content_block")
                        val type = cb.getString("type")
                        val b = JSONObject().put("type", type)
                        if (type == "tool_use") b.put("id", cb.getString("id")).put("name", cb.getString("name"))
                        if (type == "redacted_thinking") b.put("data", cb.optString("data"))
                        blocks[i] = b
                        partial[i] = StringBuilder()
                    }
                    "content_block_delta" -> {
                        val i = ev.getInt("index")
                        val d = ev.getJSONObject("delta")
                        when (d.getString("type")) {
                            "text_delta" -> { val t = d.getString("text"); partial[i]?.append(t); onText(t) }
                            "input_json_delta" -> partial[i]?.append(d.getString("partial_json"))
                            "thinking_delta" -> partial[i]?.append(d.optString("thinking"))
                            "signature_delta" -> sigs.getOrPut(i) { StringBuilder() }.append(d.optString("signature"))
                        }
                    }
                    "content_block_stop" -> {
                        val i = ev.getInt("index")
                        val b = blocks[i] ?: continue
                        val s = partial[i].toString()
                        when (b.getString("type")) {
                            "text" -> b.put("text", s)
                            "tool_use" -> b.put("input", try {
                                if (s.isBlank()) JSONObject() else JSONObject(s)
                            } catch (_: Exception) { JSONObject() })
                            "thinking" -> b.put("thinking", s).put("signature", sigs[i]?.toString() ?: "")
                        }
                    }
                    "message_delta" -> {
                        val sr = ev.getJSONObject("delta").optString("stop_reason", "")
                        if (sr.isNotEmpty() && sr != "null") stop = sr
                        ev.optJSONObject("usage")?.let { outT = it.optInt("output_tokens", outT) }
                    }
                    "error" -> throw IOException(ev.getJSONObject("error").optString("message"))
                }
            }
            val out = JSONArray()
            for (b in blocks.values) {
                when (b.getString("type")) {
                    "text" -> if (b.optString("text").isNotEmpty()) out.put(b)
                    "tool_use", "thinking", "redacted_thinking" -> out.put(b)
                }
            }
            Result(out, stop, Usage(inT, cw, cr, outT))
        }
    }
}
