package dev.agadex.code.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Memilih klien sesuai provider aktif di pengaturan. */
class LlmRouter(private val store: SecureStore) {
    private val anthropic = AnthropicClient()
    private val openai = OpenAICompatClient()
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()

    suspend fun stream(
        system: JSONArray,
        messages: JSONArray,
        tools: JSONArray,
        toolChoiceNone: Boolean = false,
        onText: (String) -> Unit
    ): AnthropicClient.Result {
        val cfg = store.config()
        return if (cfg.provider.anthropicApi) {
            anthropic.stream(cfg.baseUrl, cfg.key, cfg.model, system, messages, tools, toolChoiceNone, onText)
        } else {
            openai.stream(cfg, system, messages, tools, toolChoiceNone, onText)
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
