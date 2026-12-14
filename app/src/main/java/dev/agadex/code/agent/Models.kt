package dev.agadex.code.agent

import org.json.JSONArray
import org.json.JSONObject

enum class Mode(val label: String) {
    DEFAULT("default"), ACCEPT_EDITS("acceptEdits"), PLAN("plan"), BYPASS("bypass");

    fun next(): Mode = entries[(ordinal + 1) % entries.size]

    companion object {
        fun parse(s: String): Mode? = entries.firstOrNull { it.label.equals(s, ignoreCase = true) }
    }
}

enum class Decision { ALLOW_ONCE, ALLOW_ALWAYS, DENY }

class PermissionRequest(
    val title: String,
    val detail: String,
    val allowLabel: String = "Izinkan",
    val alwaysLabel: String? = null,
    val denyLabel: String = "Tolak"
)

data class Todo(val content: String, val status: String, val activeForm: String)

data class Usage(val input: Int = 0, val cacheWrite: Int = 0, val cacheRead: Int = 0, val output: Int = 0) {
    val context: Int get() = input + cacheWrite + cacheRead
    operator fun plus(o: Usage) =
        Usage(input + o.input, cacheWrite + o.cacheWrite, cacheRead + o.cacheRead, output + o.output)
}

enum class Kind { USER, ASSISTANT, TOOL, RESULT, SYSTEM, ERROR }
data class Line(val id: Long, val kind: Kind, val text: String, val tag: String = "")

interface AgentUi {
    fun assistantStart(): Long
    fun assistantText(id: Long, text: String)
    fun assistantDiscard(id: Long)
    fun toolCall(depth: Int, name: String, text: String)
    fun toolResult(depth: Int, name: String, text: String)
    fun notice(text: String)
    fun usage(u: Usage, main: Boolean)
    fun todos(list: List<Todo>)
    suspend fun ask(req: PermissionRequest): Decision
}

/** Parameter effort (thinking/reasoning/max_tokens) ditolak model; router akan mengulang dengan mode aman. */
class ParamRejected(message: String) : java.io.IOException(message)

/**
 * Tingkat effort Agadex. Memetakan ke: anggaran thinking (Anthropic), reasoning_effort (API gaya OpenAI),
 * batas token keluaran, batas giliran agent, jumlah review otomatis, dan arahan di system prompt.
 */
enum class Effort(
    val label: String,
    val thinkingBudget: Int,
    val maxTokens: Int,
    val reasoning: String?,
    val maxTurns: Int,
    val reviews: Int,
    val guidance: String
) {
    LOW("low", 0, 8192, "low", 12, 0,
        "Effort: LOW. Be fast and minimal. Skip exploration unless required, avoid extra verification, keep answers very short."),
    MEDIUM("medium", 0, 8192, null, 30, 0, ""),
    HIGH("high", 8000, 16000, "high", 40, 0,
        "Effort: HIGH. Explore the relevant files before editing. Verify changes when a cheap check exists " +
            "(re-read the file, run a quick command)."),
    XHIGH("xhigh", 16000, 24000, "high", 60, 0,
        "Effort: XHIGH. Investigate thoroughly, consider alternatives and edge cases, and verify every change " +
            "by reading it back or running checks."),
    ULTRA("ultra", 24000, 32000, "high", 80, 1,
        "Effort: ULTRA. Treat the task as high-stakes. For anything non-trivial: write a todo plan first, use `task` " +
            "subagents for broad exploration, implement, then verify with real checks. An automatic review pass follows your work."),
    ULTRACODE("ultracode+", 32000, 48000, "high", 120, 2,
        "Effort: ULTRACODE+. Maximum rigor for coding tasks. 1) Understand requirements and the codebase " +
            "(use `task` for exploration). 2) Write a todo plan that includes tests. 3) Implement in small steps that match " +
            "project conventions. 4) Run builds/tests/linters/syntax checks whenever possible and fix failures. " +
            "5) Re-read every changed file for bugs, edge cases and security issues. Two automatic review passes follow " +
            "your work; do not skip verification.");

    fun next(): Effort = entries[(ordinal + 1) % entries.size]

    companion object {
        fun parse(s: String): Effort? {
            val k = s.trim().lowercase().replace("-", "").replace("_", "").replace(" ", "")
            return when (k) {
                "low", "l" -> LOW
                "medium", "med", "m" -> MEDIUM
                "high", "h" -> HIGH
                "xhigh", "extrahigh", "xh" -> XHIGH
                "ultra", "u" -> ULTRA
                "ultracode+", "ultracode", "ultracodeplus", "uc+", "uc" -> ULTRACODE
                else -> null
            }
        }
    }
}

fun userMsg(text: String): JSONObject = JSONObject().put("role", "user").put("content", text)

fun JSONArray.clearAll() { while (length() > 0) remove(length() - 1) }
fun JSONArray.addAllFrom(o: JSONArray) { for (i in 0 until o.length()) put(o.get(i)) }
