package dev.agadex.code.ui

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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.agadex.code.agent.Decision
import dev.agadex.code.agent.Effort
import dev.agadex.code.agent.Kind
import dev.agadex.code.agent.Line
import dev.agadex.code.agent.Mode
import dev.agadex.code.agent.Provider
import dev.agadex.code.agent.Todo

private val Bg = Color(0xFF1A1A1A)
private val Accent = Color(0xFFD97757)
private val Dim = Color(0xFF8A8A8A)
private val Fg = Color(0xFFE6E6E6)
private val Mono = FontFamily.Monospace

private fun effortColor(e: Effort) = when (e) {
    Effort.LOW -> Dim
    Effort.MEDIUM -> Fg
    Effort.HIGH -> Color(0xFF7FB7E6)
    Effort.XHIGH -> Color(0xFF7FD68A)
    Effort.ULTRA -> Color(0xFFE5C07B)
    Effort.ULTRACODE -> Accent
}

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
    val pLabel by vm.providerLabel.collectAsStateWithLifecycle()
    val showSettings by vm.showSettings.collectAsStateWithLifecycle()
    val skillNames by vm.skillNames.collectAsStateWithLifecycle()
    val effort by vm.effort.collectAsStateWithLifecycle()
    val hideBash by vm.hideBash.collectAsStateWithLifecycle()
    val skillEditor by vm.skillEditor.collectAsStateWithLifecycle()
    var input by remember { mutableStateOf("") }
    val listState = rememberLazyListState()

    val visible = remember(lines, hideBash) { if (hideBash) lines.filter { it.tag != "bash" } else lines }
    val bashCount = remember(lines) { lines.count { it.tag == "bash" && it.kind == Kind.TOOL } }
    LaunchedEffect(visible) { if (visible.isNotEmpty()) listState.scrollToItem(visible.lastIndex) }

    MaterialTheme(colorScheme = darkColorScheme(primary = Accent, background = Bg, surface = Bg)) {
        Column(
            Modifier.fillMaxSize().background(Bg).statusBarsPadding().navigationBarsPadding().imePadding()
        ) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("✻ Agadex Code", color = Accent, fontFamily = Mono, fontSize = 14.sp)
                Spacer(Modifier.weight(1f))
                Text("ctx ${ctx / 1000}k", color = Dim, fontFamily = Mono, fontSize = 12.sp)
                Spacer(Modifier.width(10.dp))
                Text(
                    "⏵ ${mode.label}", color = modeColor(mode), fontFamily = Mono, fontSize = 12.sp,
                    modifier = Modifier.clickable { vm.cycleMode() }
                )
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "⚙ $pLabel", color = Dim, fontFamily = Mono, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).clickable { vm.openSettings(true) }
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "◆ ${effort.label}", color = effortColor(effort), fontFamily = Mono, fontSize = 11.sp, maxLines = 1,
                    modifier = Modifier.clickable { vm.cycleEffort() }
                )
            }
            HorizontalDivider(color = Dim.copy(alpha = 0.3f))
            LazyColumn(Modifier.weight(1f).padding(horizontal = 12.dp), state = listState) {
                items(visible, key = { it.id }) { l -> LineView(l) }
            }
            if (todos.isNotEmpty()) TodoPanel(todos)
            HorizontalDivider(color = Dim.copy(alpha = 0.4f))
            if (input.startsWith("/") && !input.contains(' ')) {
                val q = input.drop(1).lowercase()
                val m = skillNames.filter { it.startsWith(q) }.take(12)
                if (m.isNotEmpty()) {
                    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 2.dp)) {
                        m.forEach { n -> Chip("/$n") { input = "/$n " } }
                    }
                }
            }
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Chip(if (busy) "■ Stop" else "/help") { if (busy) vm.cancel() else vm.submit("/help") }
                Chip(if (hideBash) "▸ bash ($bashCount)" else "▾ bash") { vm.toggleHideBash() }
                Chip("/skills") { vm.submit("/skills") }
                Chip("+ skill") { vm.submit("/skill new") }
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

        if (showSettings) SettingsDialog(vm)
        skillEditor?.let { SkillEditorDialog(it, vm) }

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
private fun SettingsDialog(vm: TerminalViewModel) {
    var sel by remember { mutableStateOf(vm.activeProvider()) }
    var key by remember { mutableStateOf("") }
    var model by remember { mutableStateOf("") }
    var base by remember { mutableStateOf("") }
    var hasKey by remember { mutableStateOf(false) }
    LaunchedEffect(sel) {
        val f = vm.providerForm(sel)
        model = f.model; base = f.baseUrl; hasKey = f.hasKey; key = ""
    }
    AlertDialog(
        onDismissRequest = { vm.openSettings(false) },
        title = { Text("Provider & API key", fontFamily = Mono, fontSize = 16.sp) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    Provider.entries.forEach { p ->
                        FilterChip(
                            selected = sel == p, onClick = { sel = p },
                            label = { Text(p.id, fontFamily = Mono, fontSize = 12.sp) },
                            modifier = Modifier.padding(end = 6.dp)
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = key, onValueChange = { key = it }, singleLine = true,
                    label = { Text(if (hasKey) "API key (tersimpan; kosong = tetap)" else if (sel == Provider.CUSTOM) "API key (opsional)" else "API key") },
                    visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = model, onValueChange = { model = it }, singleLine = true,
                    label = { Text("Model") }, modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = base, onValueChange = { base = it }, singleLine = true,
                    label = { Text("Base URL") }, modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = { TextButton(onClick = { vm.saveSettings(sel, key, model, base) }) { Text("Simpan") } },
        dismissButton = { TextButton(onClick = { vm.openSettings(false) }) { Text("Batal") } }
    )
}

@Composable
private fun SkillEditorDialog(draft: SkillDraft, vm: TerminalViewModel) {
    var name by remember { mutableStateOf(draft.name) }
    var desc by remember { mutableStateOf(draft.description) }
    var body by remember { mutableStateOf(draft.body) }
    AlertDialog(
        onDismissRequest = { vm.closeSkillEditor() },
        title = { Text(if (draft.isNew) "Skill baru" else "Edit skill", fontFamily = Mono, fontSize = 16.sp) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = name, onValueChange = { name = it }, singleLine = true, enabled = draft.isNew,
                    label = { Text("Nama (dipanggil dengan /nama)") }, modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = desc, onValueChange = { desc = it }, maxLines = 3,
                    label = { Text("Deskripsi: kapan skill ini dipakai") }, modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = body, onValueChange = { body = it }, minLines = 6, maxLines = 12,
                    label = { Text("Instruksi (boleh memakai \$ARGUMENTS)") }, modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = { TextButton(onClick = { vm.saveSkill(name, desc, body) }) { Text("Simpan") } },
        dismissButton = { TextButton(onClick = { vm.closeSkillEditor() }) { Text("Batal") } }
    )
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
