package dev.agadex.code.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Memilih klien sesuai provider aktif dan menerapkan tingkat effort (dengan fallback aman). */
class LlmRouter(private val store: SecureStore) {
    private val anthropic = AnthropicClient()
    private val openai = OpenAICompatClient()
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()

    /** Model yang menolak thinking/max_tokens besar, atau reasoning_effort. Diingat selama proses hidup. */
    private val badThinking = HashSet<String>()
    private val noReasoning = HashSet<String>()
    var onNotice: ((String) -> Unit)? = null

    suspend fun stream(
        system: JSONArray,
        messages: JSONArray,
        tools: JSONArray,
        toolChoiceNone: Boolean = false,
        effort: Effort? = null,
        onText: (String) -> Unit
    ): AnthropicClient.Result {
        val cfg = store.config()
        val eff = effort ?: store.effort
        val key = "${cfg.provider.id}/${cfg.model}"
        if (cfg.provider.anthropicApi) {
            val safe = key in badThinking
            val budget = if (safe) 0 else eff.thinkingBudget
            val maxTok = if (safe) minOf(eff.maxTokens, 8192) else eff.maxTokens
            return try {
                anthropic.stream(cfg.baseUrl, cfg.key, cfg.model, maxTok, budget, system, messages, tools, toolChoiceNone, onText)
            } catch (e: ParamRejected) {
                if (budget == 0 && maxTok <= 8192) throw IOException(e.message)
                badThinking.add(key)
                onNotice?.invoke("Model ${cfg.model} menolak parameter effort (thinking/max_tokens). Memakai mode aman (tanpa thinking, 8k token).")
                anthropic.stream(cfg.baseUrl, cfg.key, cfg.model, 8192, 0, system, messages, tools, toolChoiceNone, onText)
            }
        }
        val reasoning = if (key in noReasoning) null else eff.reasoning
        return try {
            openai.stream(cfg, system, messages, tools, toolChoiceNone, reasoning, onText)
        } catch (e: ParamRejected) {
            if (reasoning == null) throw IOException(e.message)
            noReasoning.add(key)
            onNotice?.invoke("Model ${cfg.model} tidak mendukung reasoning_effort; dilanjutkan tanpa parameter itu.")
            openai.stream(cfg, system, messages, tools, toolChoiceNone, null, onText)
        }
    }

    /** Daftar model dari endpoint /models provider aktif. */
    suspend fun listModels(): List<String> = withContext(Dispatchers.IO) {
        val cfg = store.config()
        if (cfg.baseUrl.isBlank()) throw IOException("Base URL belum diset")
        val rb = Request.Builder()
        if (cfg.provider.anthropicApi) {
            rb.url(cfg.baseUrl.trimEnd('/') + "/v1/models?limit=100")
                .header("x-api-key", cfg.key).header("anthropic-version", "2023-06-01")
        } else {
            rb.url(cfg.baseUrl.trimEnd('/') + "/models")
            if (cfg.key.isNotEmpty()) rb.header("Authorization", "Bearer ${cfg.key}")
        }
        http.newCall(rb.build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            val arr = JSONObject(r.body!!.string()).optJSONArray("data") ?: JSONArray()
            (0 until arr.length()).map { arr.getJSONObject(it).optString("id") }.filter { it.isNotEmpty() }
        }
    }
}
