package dev.agadex.code.agent

/** Penyedia LLM. Selain Anthropic, semuanya memakai API gaya OpenAI (/chat/completions). */
enum class Provider(
    val id: String,
    val label: String,
    val baseUrl: String,
    val defaultModel: String,
    val anthropicApi: Boolean = false
) {
    ANTHROPIC("anthropic", "Anthropic", "https://api.anthropic.com", "claude-sonnet-5-5", true),
    OPENAI("openai", "OpenAI", "https://api.openai.com/v1", "gpt-4o"),
    GEMINI("gemini", "Google Gemini", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-2.5-flash"),
    OPENROUTER("openrouter", "OpenRouter", "https://openrouter.ai/api/v1", "anthropic/claude-sonnet-4.5"),
    DEEPSEEK("deepseek", "DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat"),
    GROQ("groq", "Groq", "https://api.groq.com/openai/v1", "llama-3.3-70b-versatile"),
    MISTRAL("mistral", "Mistral", "https://api.mistral.ai/v1", "mistral-large-latest"),
    CUSTOM("custom", "Custom (OpenAI-compatible)", "", "");

    companion object {
        fun parse(s: String): Provider? = entries.firstOrNull { it.id.equals(s.trim(), ignoreCase = true) }
    }
}

data class ProviderConfig(val provider: Provider, val key: String, val model: String, val baseUrl: String)
