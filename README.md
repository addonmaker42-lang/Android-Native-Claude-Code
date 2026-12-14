# Agadex Code (Android Native) — v0.5

Agent coding bergaya terminal, native Kotlin + Jetpack Compose. Memakai Anthropic Messages API (streaming)
dan menjalankan tool di workspace sandbox aplikasi.

## Build lewat GitHub Actions
1. `git init && git add . && git commit -m "init"`
2. Buat repo di GitHub, lalu `git remote add origin <url> && git push -u origin main`
3. Tab **Actions → Android CI** berjalan otomatis. Unduh APK dari **Artifacts**.
4. Rilis: `git tag v0.2.0 && git push --tags` → APK dilampirkan ke GitHub Release.

Workflow memakai `gradle/actions/setup-gradle` (Gradle 8.9), jadi `gradlew` tidak wajib.
Opsional untuk build lokal: `gradle wrapper --gradle-version 8.9` lalu commit `gradlew*` dan `gradle/wrapper/*`.

## Build lokal
Android Studio (JDK 17) → Open → Run. Minimal Android 8.0 (API 26).

## Fitur
- Agent loop streaming + prompt caching + retry (429/5xx/529) + hitung token
- Tool: read_file, write_file, edit_file, multi_edit, list_dir, glob, grep, bash, web_fetch, todo_write, task (subagent), MCP
- Mode izin: default / acceptEdits / plan / bypass (tap chip di header). Dialog: izinkan sekali / selalu / tolak
- Plan mode + exit_plan_mode (persetujuan rencana)
- AGADEX.md (juga membaca CLAUDE.md; proyek + pengguna), `# catatan`, `/init`, `/memory`
- Sesi tersimpan: `/resume`, `/export`; `/compact` + auto-compact
- Custom slash command: `.agadex/commands/<nama>.md` (atau `.claude/commands/`) (mendukung `$ARGUMENTS`)
- `@path` sisipkan file, `!cmd` shell langsung
- MCP client (Streamable HTTP): `/mcp add <nama> <url> [token]`
- Foreground service agar agent tidak mati saat layar off
- **Effort** (`/effort` atau ketuk `◆ level` di header): low · medium · high · xhigh · ultra · ultracode+
  - Memetakan ke: anggaran extended thinking (Anthropic) / `reasoning_effort` (provider lain), batas token keluaran,
    batas giliran agent, arahan di system prompt, dan review otomatis (ultra: 1x, ultracode+: 2x setelah ada perubahan file/command).
  - Model yang menolak parameter tersebut otomatis dijalankan dalam mode aman. Level tinggi memakai jauh lebih banyak token.
- **Sembunyikan bash**: tombol `▾ bash` / `▸ bash (n)` (atau `/hidebash`) menyembunyikan panggilan bash dan hasilnya dari layar;
  agent tetap melihat hasilnya dan dialog izin tetap muncul.
- **Skills**: folder berisi `SKILL.md` (frontmatter `name`/`description` + instruksi) dan file pendukung.
  - Buat sendiri: `/skill new` (editor), `/skill edit|show|remove <nama>`, atau `/skill import <path-workspace>`
  - Dari repo: `!skill https://github.com/owner/repo` (juga `/tree/<branch>/<subfolder>`, link `.zip`, atau link `SKILL.md`)
  - Pakai: `/<nama> [argumen]` (`$ARGUMENTS` diganti argumen). Agent juga bisa memuat skill sendiri lewat tool `skill`
    berdasarkan deskripsinya (matikan dengan `disable-model-invocation: true` di frontmatter)
  - Lokasi: pribadi `filesDir/skills`, proyek `<workspace>/.agadex/skills` dan `.claude/skills`
- **Multi-provider**: Anthropic, OpenAI, Google Gemini, OpenRouter, DeepSeek, Groq, Mistral, dan Custom
  (server OpenAI-compatible, mis. Ollama/LM Studio di jaringan lokal). Ketuk ⚙ di header atau pakai
  `/provider`, `/key [provider] <apikey>`, `/model`, `/models`, `/baseurl`. Provider bisa diganti di tengah sesi.

Ketik `/help` di aplikasi untuk daftar lengkap.

## Batasan Android
- Shell = /system/bin/sh (toybox); tanpa root/git/node/python bawaan.
- Android 10+ melarang eksekusi biner dari storage aplikasi (W^X).
- MCP hanya HTTP (bukan stdio).
- Belum ada: git (JGit), hooks, skills, thinking, input gambar, WebSearch.
