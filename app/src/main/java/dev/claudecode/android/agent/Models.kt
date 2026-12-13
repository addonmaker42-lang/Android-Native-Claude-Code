package dev.claudecode.android.agent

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
data class Line(val id: Long, val kind: Kind, val text: String)

interface AgentUi {
    fun assistantStart(): Long
    fun assistantText(id: Long, text: String)
    fun assistantDiscard(id: Long)
    fun toolCall(depth: Int, text: String)
    fun toolResult(depth: Int, text: String)
    fun notice(text: String)
    fun usage(u: Usage, main: Boolean)
    fun todos(list: List<Todo>)
    suspend fun ask(req: PermissionRequest): Decision
}

fun userMsg(text: String): JSONObject = JSONObject().put("role", "user").put("content", text)

fun JSONArray.clearAll() { while (length() > 0) remove(length() - 1) }
fun JSONArray.addAllFrom(o: JSONArray) { for (i in 0 until o.length()) put(o.get(i)) }
