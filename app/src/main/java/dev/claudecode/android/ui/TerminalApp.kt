package dev.claudecode.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.claudecode.android.agent.Decision
import dev.claudecode.android.agent.Kind
import dev.claudecode.android.agent.Line
import dev.claudecode.android.agent.Mode
import dev.claudecode.android.agent.Todo

private val Bg = Color(0xFF1A1A1A)
private val Accent = Color(0xFFD97757)
private val Dim = Color(0xFF8A8A8A)
private val Fg = Color(0xFFE6E6E6)
private val Mono = FontFamily.Monospace

private fun modeColor(m: Mode) = when (m) {
    Mode.DEFAULT -> Dim
    Mode.ACCEPT_EDITS -> Color(0xFF7FD68A)
    Mode.PLAN -> Color(0xFF7FB7E6)
    Mode.BYPASS -> Color(0xFFE06C75)
}

@Composable
fun TerminalApp(vm: TerminalViewModel = viewModel()) {
    val lines by vm.lines.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val approval by vm.approval.collectAsStateWithLifecycle()
    val mode by vm.mode.collectAsStateWithLifecycle()
    val todos by vm.todos.collectAsStateWithLifecycle()
    val ctx by vm.ctx.collectAsStateWithLifecycle()
    var input by remember { mutableStateOf("") }
    val listState = rememberLazyListState()

    LaunchedEffect(lines) { if (lines.isNotEmpty()) listState.scrollToItem(lines.lastIndex) }

    MaterialTheme(colorScheme = darkColorScheme(primary = Accent, background = Bg, surface = Bg)) {
        Column(
            Modifier.fillMaxSize().background(Bg).statusBarsPadding().navigationBarsPadding().imePadding()
        ) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("✻ Claude Code", color = Accent, fontFamily = Mono, fontSize = 14.sp)
                Spacer(Modifier.weight(1f))
                Text("ctx ${ctx / 1000}k", color = Dim, fontFamily = Mono, fontSize = 12.sp)
                Spacer(Modifier.width(10.dp))
                Text(
                    "⏵ ${mode.label}", color = modeColor(mode), fontFamily = Mono, fontSize = 12.sp,
                    modifier = Modifier.clickable { vm.cycleMode() }
                )
            }
            HorizontalDivider(color = Dim.copy(alpha = 0.3f))
            LazyColumn(Modifier.weight(1f).padding(horizontal = 12.dp), state = listState) {
                items(lines, key = { it.id }) { l -> LineView(l) }
            }
            if (todos.isNotEmpty()) TodoPanel(todos)
            HorizontalDivider(color = Dim.copy(alpha = 0.4f))
            Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Chip(if (busy) "■ Stop" else "/help") { if (busy) vm.cancel() else vm.submit("/help") }
                Chip("/compact") { vm.submit("/compact") }
                Chip("/clear") { vm.submit("/clear") }
                Chip("/resume") { vm.submit("/resume") }
            }
            Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(if (busy) "…" else ">", color = Accent, fontFamily = Mono, fontSize = 16.sp)
                Spacer(Modifier.width(8.dp))
                TextField(
                    value = input,
                    onValueChange = { input = it },
                    modifier = Modifier.weight(1f),
                    textStyle = TextStyle(color = Fg, fontFamily = Mono, fontSize = 14.sp),
                    placeholder = { Text("pesan, /perintah, !shell, #memori", color = Dim, fontFamily = Mono, fontSize = 12.sp) },
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = Bg, unfocusedContainerColor = Bg,
                        focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent
                    ),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { vm.submit(input); input = "" }),
                    maxLines = 5
                )
                TextButton(onClick = { vm.submit(input); input = "" }, enabled = !busy) { Text("Kirim") }
            }
        }

        approval?.let { a ->
            AlertDialog(
                onDismissRequest = { vm.respond(Decision.DENY) },
                title = { Text(a.req.title, fontFamily = Mono, fontSize = 16.sp) },
                text = {
                    Column {
                        Box(Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState())) {
                            SelectionContainer { Text(a.req.detail, fontFamily = Mono, fontSize = 12.sp) }
                        }
                        Spacer(Modifier.height(8.dp))
                        TextButton(onClick = { vm.respond(Decision.ALLOW_ONCE) }) { Text(a.req.allowLabel) }
                        a.req.alwaysLabel?.let { TextButton(onClick = { vm.respond(Decision.ALLOW_ALWAYS) }) { Text(it) } }
                        TextButton(onClick = { vm.respond(Decision.DENY) }) { Text(a.req.denyLabel) }
                    }
                },
                confirmButton = {}
            )
        }
    }
}

@Composable
private fun TodoPanel(todos: List<Todo>) {
    Column(Modifier.fillMaxWidth().background(Color(0xFF222222)).padding(horizontal = 12.dp, vertical = 6.dp)) {
        todos.forEach { t ->
            val (icon, color) = when (t.status) {
                "completed" -> "☒" to Dim
                "in_progress" -> "◐" to Accent
                else -> "☐" to Fg
            }
            val label = if (t.status == "in_progress" && t.activeForm.isNotBlank()) t.activeForm else t.content
            Text("$icon $label", color = color, fontFamily = Mono, fontSize = 12.sp)
        }
    }
}

@Composable
private fun Chip(label: String, onClick: () -> Unit) {
    Text(
        label, color = Accent, fontFamily = Mono, fontSize = 12.sp,
        modifier = Modifier.padding(end = 8.dp).clickable(onClick = onClick)
            .background(Color(0xFF2A2A2A)).padding(horizontal = 10.dp, vertical = 6.dp)
    )
}

@Composable
private fun AssistantText(text: String) {
    val parts = text.split("```")
    Column(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        parts.forEachIndexed { i, seg ->
            if (i % 2 == 1) {
                val code = seg.substringAfter('\n', seg).trimEnd()
                Text(
                    code, color = Color(0xFFCFE8CF), fontFamily = Mono, fontSize = 12.sp, softWrap = false,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp).background(Color(0xFF262626))
                        .horizontalScroll(rememberScrollState()).padding(8.dp)
                )
            } else if (seg.isNotBlank()) {
                Text(seg.trim('\n'), color = Fg, fontFamily = Mono, fontSize = 13.sp, lineHeight = 18.sp)
            }
        }
    }
}

@Composable
private fun LineView(l: Line) {
    if (l.kind == Kind.ASSISTANT) {
        SelectionContainer { AssistantText(l.text) }
        return
    }
    val (prefix, color) = when (l.kind) {
        Kind.USER -> "> " to Accent
        Kind.TOOL -> "● " to Color(0xFF7FB7E6)
        Kind.RESULT -> "  ⎿ " to Dim
        Kind.SYSTEM -> "" to Dim
        Kind.ERROR -> "✗ " to Color(0xFFE06C75)
        Kind.ASSISTANT -> "" to Fg
    }
    SelectionContainer {
        Text(
            prefix + l.text, color = color, fontFamily = Mono, fontSize = 13.sp, lineHeight = 18.sp,
            modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)
        )
    }
}
