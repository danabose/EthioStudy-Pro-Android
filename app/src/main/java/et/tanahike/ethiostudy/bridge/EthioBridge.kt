package et.tanahike.ethiostudy.bridge

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.core.content.FileProvider
import et.tanahike.ethiostudy.ai.LlamaEngine
import et.tanahike.ethiostudy.ai.ModelCatalog
import et.tanahike.ethiostudy.data.PdfIndexer
import et.tanahike.ethiostudy.data.SearchHit
import et.tanahike.ethiostudy.data.StudyDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

class EthioBridge(
    private val activity: Activity,
    private val webView: WebView,
    private val db: StudyDatabase,
    private val llama: LlamaEngine,
    private val catalog: ModelCatalog,
    private val pdfIndexer: PdfIndexer,
    private val onPickDocument: () -> Unit,
    private val onPickGguf: () -> Unit,
    private val onPickKeyFile: () -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var genJob: Job? = null
    private val chatHistory = mutableListOf<Pair<String, String>>()

    fun dispose() { llama.stop(); catalog.cancelDownload(); scope.cancel() }

    private fun emit(event: JSONObject) {
        val quoted = JSONObject.quote(event.toString())
        activity.runOnUiThread {
            webView.evaluateJavascript("if(window.onNativeEvent) window.onNativeEvent(JSON.parse($quoted));", null)
        }
    }

    private fun emitModels() = emit(JSONObject().put("type", "models").put("models", catalog.listModelsJson(llama.activeModelKey)).put("active_key", llama.activeModelKey ?: "").put("loaded", llama.isLoaded()).put("downloading_key", catalog.downloadingKey ?: "").put("ram_mb", llama.totalRamMb()))
    private fun emitSources() = emit(JSONObject().put("type", "sources").put("books", db.listBooksJson()).put("pages_total", db.totalPagesCount()))
    private fun emitNotes() = emit(JSONObject().put("type", "notes").put("notes", db.listNotesJson()))

    private fun isOnlineNow(): Boolean {
        val cm = activity.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.activeNetwork ?: return false
        return cm.getNetworkCapabilities(net)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    @JavascriptInterface
    fun getInitState(): String = JSONObject()
        .put("settings", db.getAllSettingsJson()).put("books", db.listBooksJson()).put("pages_total", db.totalPagesCount())
        .put("notes", db.listNotesJson()).put("models", catalog.listModelsJson(llama.activeModelKey))
        .put("active_model_key", llama.activeModelKey ?: "").put("model_loaded", llama.isLoaded())
        .put("native_available", llama.isLibraryAvailable()).put("online", isOnlineNow()).put("ram_mb", llama.totalRamMb()).toString()

    @JavascriptInterface
    fun saveSetting(key: String, value: String) {
        db.setSetting(key, value)
        if (key.endsWith("_api_key")) emit(JSONObject().put("type", "settings").put("settings", db.getAllSettingsJson()))
    }

    @JavascriptInterface fun pickDocument() { activity.runOnUiThread { onPickDocument() } }
    @JavascriptInterface fun pickLocalGguf() { activity.runOnUiThread { onPickGguf() } }
    @JavascriptInterface fun pickKeyFile() { activity.runOnUiThread { onPickKeyFile() } }

    fun handlePickedDocument(uri: Uri) {
        emit(JSONObject().put("type", "toast").put("text", "Indexing document pages..."))
        scope.launch {
            try {
                val (_, pages) = pdfIndexer.indexUri(uri)
                emitSources(); emit(JSONObject().put("type", "toast").put("text", "Indexed $pages page(s)."))
            } catch (t: Throwable) { emit(JSONObject().put("type", "toast").put("text", "Index error: ${t.message}")) }
        }
    }

    fun handlePickedGguf(uri: Uri) {
        emit(JSONObject().put("type", "toast").put("text", "Importing GGUF model..."))
        scope.launch {
            try {
                val (key, file) = catalog.importLocalGguf(uri)
                emitModels(); emit(JSONObject().put("type", "toast").put("text", "Imported ${file.name}. Loading..."))
                loadModelInternal(key)
            } catch (t: Throwable) { emit(JSONObject().put("type", "toast").put("text", "Import error: ${t.message}")) }
        }
    }

    fun handlePickedKeyFile(uri: Uri) {
        scope.launch {
            try {
                val raw = activity.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: ""
                val saved = mutableListOf<String>()
                Regex("AIza[0-9A-Za-z\\-_]{20,}").find(raw)?.let { db.setSetting("gemini_api_key", it.value); saved.add("Gemini") }
                Regex("sk-[0-9A-Za-z\\-_]{20,}").find(raw)?.let { db.setSetting("openai_api_key", it.value); saved.add("OpenAI") }
                emit(JSONObject().put("type", "settings").put("settings", db.getAllSettingsJson()))
                emit(JSONObject().put("type", "toast").put("text", if (saved.isNotEmpty()) "Saved: ${saved.joinToString(", ")}" else "No Gemini/OpenAI key found."))
            } catch (t: Throwable) { emit(JSONObject().put("type", "toast").put("text", "Key file error: ${t.message}")) }
        }
    }

    @JavascriptInterface
    fun fetchUrl(url: String) {
        emit(JSONObject().put("type", "toast").put("text", "Fetching textbook link..."))
        scope.launch {
            try {
                val (_, pages) = pdfIndexer.indexUrl(url)
                emitSources(); emit(JSONObject().put("type", "toast").put("text", "Indexed $pages page(s) from link."))
            } catch (t: Throwable) { emit(JSONObject().put("type", "toast").put("text", "Fetch failed: ${t.message}")) }
        }
    }

    @JavascriptInterface fun deleteBook(id: Long) { scope.launch { db.deleteBook(id); emitSources() } }
    @JavascriptInterface fun getPage(bid: Long, p: Int): String = db.getPageJson(bid, p).toString()
    @JavascriptInterface fun clearChat() { chatHistory.clear() }

    @JavascriptInterface
    fun listAppFiles(): String {
        val sb = StringBuilder("Indexed Sources:\n")
        val books = db.listBooksJson()
        for (i in 0 until books.length()) {
            val b = books.getJSONObject(i)
            sb.append("- ").append(b.getString("title")).append(" (").append(b.getInt("pages_count")).append("p)\n")
        }
        sb.append("\nLocal GGUF Models:\n")
        catalog.modelsDir.listFiles()?.filter { it.isFile && it.name.endsWith(".gguf") }?.forEach {
            sb.append("- ").append(it.name).append(" (").append(it.length() / (1024 * 1024)).append(" MB)\n")
        }
        return sb.toString()
    }

    @JavascriptInterface
    fun downloadModel(key: String) {
        if (catalog.downloadingKey != null) { emit(JSONObject().put("type", "toast").put("text", "Download already running.")); return }
        scope.launch {
            emitModels()
            try {
                catalog.downloadModel(key) { dl, total, pct ->
                    emit(JSONObject().put("type", "download_progress").put("key", key).put("downloaded_mb", dl / (1024 * 1024)).put("total_mb", (total / (1024 * 1024)).coerceAtLeast(1)).put("pct", pct))
                }
                emitModels(); emit(JSONObject().put("type", "toast").put("text", "Downloaded. Loading via llama.cpp..."))
                loadModelInternal(key)
            } catch (_: InterruptedException) { emitModels(); emit(JSONObject().put("type", "toast").put("text", "Download cancelled.")) }
            catch (t: Throwable) { emitModels(); emit(JSONObject().put("type", "toast").put("text", "Download error: ${t.message}")) }
        }
    }

    @JavascriptInterface fun cancelDownload() { catalog.cancelDownload() }
    @JavascriptInterface fun loadModel(key: String) { scope.launch { loadModelInternal(key) } }

    private suspend fun loadModelInternal(key: String) {
        val file = catalog.fileFor(key) ?: run { emit(JSONObject().put("type", "toast").put("text", "Model file not found.")); return }
        llama.ramWarningForModel(key)?.let { emit(JSONObject().put("type", "toast").put("text", it)) }
        emit(JSONObject().put("type", "toast").put("text", "Loading ${file.name}..."))
        val ok = llama.loadModel(key, file, 2048)
        emitModels()
        emit(JSONObject().put("type", "toast").put("text", if (ok) "Loaded ${file.name} offline." else "Load failed (check RAM/file)."))
    }

    @JavascriptInterface fun deleteModel(key: String) { scope.launch { if (llama.activeModelKey == key) llama.unloadModel(); catalog.deleteModel(key); emitModels() } }
    @JavascriptInterface fun stopGeneration() { llama.stop(); genJob?.cancel() }

    private fun parseIds(json: String): List<Long> = try { val a = JSONArray(json); (0 until a.length()).map { a.getLong(it) } } catch (_: Throwable) { emptyList() }
    private fun citesJson(hits: List<SearchHit>) = JSONArray().apply { hits.forEach { put(JSONObject().put("book_id", it.bookId).put("book", it.bookTitle.take(26)).put("page", it.pageNum)) } }
    private fun buildRag(hits: List<SearchHit>) = hits.joinToString("\n\n") { "<source book='${it.bookTitle}' page='${it.pageNum}'>\n${it.content.take(900)}\n</source>" }
    private fun remember(u: String, a: String) { chatHistory.add(u to a.take(400)); if (chatHistory.size > 5) chatHistory.removeAt(0) }

    @JavascriptInterface
    fun askQuestion(question: String, bookIdsJson: String) {
        genJob?.cancel()
        genJob = scope.launch {
            val hits = db.searchChunks(question, parseIds(bookIdsJson), 4)
            val runMode = db.getSetting("run_mode", "offline")
            val cites = citesJson(hits)
            val rag = buildRag(hits)
            val recent = chatHistory.takeLast(3).joinToString("\n") { "User: ${it.first}\nAssistant: ${it.second}" }
            emit(JSONObject().put("type", "chat_start").put("citations", cites))

            val sys = buildString {
                append("You are EthioStudy Pro built by Daniel Aschalew (Tanahike School).\n")
                append("Reply in the exact same language the user wrote in.\n")
                append("Think BOTH from the uploaded textbook excerpts AND independently using your own reasoning, general knowledge, and clear examples. Never limit yourself only to the excerpts.\n")
                append("ALWAYS format cleanly with ### Overview, ### Detailed Explanation, ### Key Takeaways, **bold:** terms, and lists.\n")
                if (rag.isNotEmpty()) append("Cite [p.X] for facts from <source>, and freely expand beyond the book when helpful.\n")
                if (recent.isNotEmpty()) append("Recent:\n$recent\n")
                if (rag.isNotEmpty()) append("\n$rag")
            }

            if (runMode == "online") {
                try {
                    val reply = callCloudAi(sys, question)
                    remember(question, reply)
                    emit(JSONObject().put("type", "chat_token").put("text", reply))
                    emit(JSONObject().put("type", "chat_done").put("answer", reply).put("citations", cites).put("meta", "Online Cloud AI"))
                } catch (t: Throwable) { emit(JSONObject().put("type", "chat_error").put("text", t.message ?: "Cloud error")) }
                return@launch
            }

            if (!llama.isLoaded()) {
                val msg = if (hits.isNotEmpty()) {
                    buildString {
                        append("### No GGUF Model Loaded (Search Only)\nTap any **Hakim model card** in **Sources** to run real offline AI.\n\n")
                        hits.forEach { append("- **${it.bookTitle} [p.${it.pageNum}]**: ${it.content.take(280)}...\n") }
                    }
                } else "### No Offline AI Model Loaded\nOpen **Sources** and tap any **Hakim model card** (or **Import .gguf**) to run real llama.cpp inference in Airplane Mode."
                emit(JSONObject().put("type", "chat_done").put("answer", msg).put("citations", cites).put("meta", "No model"))
                return@launch
            }

            val acc = StringBuilder()
            try {
                llama.generateStream(LlamaEngine.formatChatML(sys, question), 520, 0.25f)
                    .catch { t -> emit(JSONObject().put("type", "chat_error").put("text", t.message ?: "Failed")) }
                    .collect { chunk -> acc.append(chunk); emit(JSONObject().put("type", "chat_token").put("text", chunk)) }
                val ans = acc.toString().trim()
                remember(question, ans)
                emit(JSONObject().put("type", "chat_done").put("answer", ans).put("citations", cites).put("meta", "llama.cpp - %.1f tok/s".format(llama.lastTokensPerSec)))
            } catch (t: Throwable) { emit(JSONObject().put("type", "chat_error").put("text", t.message ?: "Stopped")) }
        }
    }

    @JavascriptInterface
    fun translateText(text: String, srcLang: String, dstLang: String) {
        scope.launch {
            if (text.isBlank()) { emit(JSONObject().put("type", "translate_error").put("text", "Nothing to translate.")); return@launch }
            val sys = "Translate cleanly from $srcLang to $dstLang. Preserve Markdown ### headings, **bold**, lists, and [p.X] citations. Return ONLY the translated text."
            try {
                val out = when {
                    db.getSetting("run_mode", "offline") == "online" -> callCloudAi(sys, text)
                    llama.isLoaded() -> {
                        val sb = StringBuilder()
                        llama.generateStream(LlamaEngine.formatChatML(sys, text), 620, 0.15f).collect { sb.append(it) }
                        sb.toString().trim()
                    }
                    else -> { emit(JSONObject().put("type", "translate_error").put("text", "Load a Hakim model in Sources (or switch Online) to translate.")); return@launch }
                }
                emit(JSONObject().put("type", "translate_done").put("translated", out))
            } catch (t: Throwable) { emit(JSONObject().put("type", "translate_error").put("text", t.message ?: "Translation failed")) }
        }
    }

    private fun callCloudAi(sys: String, user: String): String {
        val provider = db.getSetting("online_provider", "gemini")
        if (provider == "openai") {
            val key = db.getSetting("openai_api_key", "")
            if (key.isBlank()) throw IllegalStateException("Add your OpenAI API key in Settings.")
            val body = JSONObject().put("model", db.getSetting("openai_model", "gpt-6-luna")).put("messages", JSONArray().put(JSONObject().put("role", "system").put("content", sys)).put(JSONObject().put("role", "user").put("content", user)))
            val conn = (URL("https://api.openai.com/v1/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"; doOutput = true; connectTimeout = 20_000; readTimeout = 45_000
                setRequestProperty("Content-Type", "application/json"); setRequestProperty("Authorization", "Bearer $key")
            }
            OutputStreamWriter(conn.outputStream).use { it.write(body.toString()) }
            val text = if (conn.responseCode in 200..299) conn.inputStream.bufferedReader().use { it.readText() } else throw IllegalStateException("OpenAI HTTP ${conn.responseCode}")
            conn.disconnect()
            return JSONObject(text).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
        } else {
            val key = db.getSetting("gemini_api_key", "")
            if (key.isBlank()) throw IllegalStateException("Add your Gemini API key in Settings.")
            val model = db.getSetting("gemini_model", "gemini-3.1-flash-lite")
            val body = JSONObject().put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sys)))).put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", user)))))
            val conn = (URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"; doOutput = true; connectTimeout = 20_000; readTimeout = 45_000
                setRequestProperty("Content-Type", "application/json"); setRequestProperty("x-goog-api-key", key)
            }
            OutputStreamWriter(conn.outputStream).use { it.write(body.toString()) }
            val text = if (conn.responseCode in 200..299) conn.inputStream.bufferedReader().use { it.readText() } else throw IllegalStateException("Gemini HTTP ${conn.responseCode}")
            conn.disconnect()
            return JSONObject(text).getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts").getJSONObject(0).getString("text")
        }
    }

    @JavascriptInterface
    fun runStudioTask(kind: String, topic: String, bookIdsJson: String) {
        val prompt = when (kind) {
            "quiz" -> "Create 4 Ethiopian ESSLCE MCQs (A-D) with ### Questions and ### Answer Key using **bold** terms on: $topic."
            "guide" -> "Create a structured Study Guide (### Key Concepts, ### Definitions, ### Questions) with **bold terms:** on: $topic."
            "visual" -> "Return ONLY a complete self-contained HTML5 document (<!DOCTYPE html>...</html>) with embedded CSS, SVG/Canvas, and vanilla JS for: $topic. No external CDNs."
            else -> topic
        }
        scope.launch {
            val hits = db.searchChunks(topic, parseIds(bookIdsJson), 4)
            val rag = buildRag(hits)
            val sys = "You are EthioStudy Pro Studio." + if (rag.isNotEmpty()) "\n$rag" else ""
            try {
                val answer = when {
                    db.getSetting("run_mode", "offline") == "online" -> callCloudAi(sys, prompt)
                    llama.isLoaded() -> {
                        val sb = StringBuilder()
                        llama.generateStream(LlamaEngine.formatChatML(sys, prompt), 620, 0.25f).collect { sb.append(it) }
                        sb.toString().trim()
                    }
                    kind == "visual" -> buildVisualFallback(topic, hits)
                    else -> { emit(JSONObject().put("type", "toast").put("text", "Load a Hakim model or switch Online first.")); return@launch }
                }
                if (kind == "visual") {
                    val fence = "\u0060\u0060\u0060"
                    val cleaned = Regex("${fence}html\\s*([\\s\\S]*?)${fence}", RegexOption.IGNORE_CASE).find(answer)?.groupValues?.get(1)?.trim()
                        ?: Regex("(<!doctype\\s+html[\\s\\S]*?</html>|<html[\\s\\S]*?</html>)", RegexOption.IGNORE_CASE).find(answer)?.groupValues?.get(1)
                        ?: buildVisualFallback(topic, hits)
                    db.addNote("Visual: $topic", cleaned, "visual"); emitNotes()
                    emit(JSONObject().put("type", "visual_ready").put("title", topic).put("html", cleaned))
                } else {
                    val prefix = if (kind == "quiz") "ESSLCE Quiz: " else "Study Guide: "
                    db.addNote("$prefix$topic", answer, "text"); emitNotes()
                    emit(JSONObject().put("type", "toast").put("text", "Saved $prefix$topic."))
                }
            } catch (t: Throwable) { emit(JSONObject().put("type", "toast").put("text", "Studio error: ${t.message}")) }
        }
    }

    private fun buildVisualFallback(topic: String, hits: List<SearchHit>): String {
        val safeT = topic.replace("<", "&lt;").replace(">", "&gt;")
        val cards = if (hits.isNotEmpty()) hits.joinToString("") { h ->
            "<div class='card'><div class='tag'>${h.bookTitle.take(24)} - p.${h.pageNum}</div><p>${h.content.take(200).replace("<", "&lt;")}...</p></div>"
        } else "<div class='card'><p>Load a Hakim GGUF model or Online AI for richer diagrams on <b>$safeT</b>.</p></div>"
        return """<!DOCTYPE html><html><head><meta charset="utf-8"><style>body{margin:0;padding:14px;font-family:sans-serif;background:#f7f0df;color:#1e1c1a;}h2{margin:0 0 10px;font-size:16px;color:#1d4ed8;}.card{background:#fffdf7;border:2px solid #1e1c1a;border-top:4px solid #2563eb;border-radius:10px;padding:10px;margin-bottom:8px;font-size:12px;}.tag{font-weight:800;color:#1f9d55;margin-bottom:4px;font-size:11px;}</style></head><body><h2>Visual Summary: $safeT</h2>$cards</body></html>"""
    }

    @JavascriptInterface fun saveNote(t: String, c: String, nt: String) { scope.launch { db.addNote(t, c, nt); emitNotes() } }
    @JavascriptInterface fun deleteNote(id: Long) { scope.launch { db.deleteNote(id); emitNotes() } }

    @JavascriptInterface
    fun exportNotes() {
        scope.launch {
            try {
                val out = File(File(activity.cacheDir, "exports").apply { mkdirs() }, "EthioStudy_Notes.md")
                out.writeText(db.exportNotesMarkdown())
                val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", out)
                activity.runOnUiThread {
                    val share = Intent(Intent.ACTION_SEND).apply { type = "text/markdown"; putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                    activity.startActivity(Intent.createChooser(share, "Export EthioStudy Notes (.md)"))
                }
            } catch (t: Throwable) { emit(JSONObject().put("type", "toast").put("text", "Export failed: ${t.message}")) }
        }
    }

    @JavascriptInterface
    fun openExternal(url: String) {
        activity.runOnUiThread {
            try { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            catch (_: Throwable) { emit(JSONObject().put("type", "toast").put("text", "Could not open link.")) }
        }
    }
}
