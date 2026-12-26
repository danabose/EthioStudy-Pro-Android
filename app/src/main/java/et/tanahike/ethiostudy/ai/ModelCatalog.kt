package et.tanahike.ethiostudy.ai

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

data class HakimSpec(
    val key: String, val name: String, val persona: String,
    val repo: String, val filename: String, val sizeLabel: String, val approxBytes: Long
) {
    val url: String get() = "https://huggingface.co/$repo/resolve/main/$filename"
}

class ModelCatalog(private val context: Context) {
    val modelsDir: File = File(context.filesDir, "models").apply { mkdirs() }
    val catalog: List<HakimSpec> = listOf(
        HakimSpec("hakim-0.5b", "1. Hakim (0.5B) - Fast", "Fast local Q&A - Best for 3-4 GB RAM", "Qwen/Qwen2.5-0.5B-Instruct-GGUF", "qwen2.5-0.5b-instruct-q4_k_m.gguf", "~400 MB", 400_000_000L),
        HakimSpec("hakim-0.6b", "2. Hakim (0.6B) - Think", "Deep Thinker - Step-by-step reasoning", "unsloth/Qwen3-0.6B-GGUF", "Qwen3-0.6B-Q4_K_M.gguf", "~409 MB", 410_000_000L),
        HakimSpec("hakim-1.5b", "3. Hakim (1.5B) - Balanced", "Balanced Scholar - Grades 9-12 Tutor", "Qwen/Qwen2.5-1.5B-Instruct-GGUF", "qwen2.5-1.5b-instruct-q4_k_m.gguf", "~1.0 GB", 1_050_000_000L),
        HakimSpec("hakim-3b", "4. Hakim (3B) - Pro", "Pro Desktop - Deepest local reasoning", "Qwen/Qwen2.5-3B-Instruct-GGUF", "qwen2.5-3b-instruct-q4_k_m.gguf", "~2.0 GB", 2_050_000_000L)
    )
    private val cancelFlag = AtomicBoolean(false)
    @Volatile var downloadingKey: String? = null; private set

    fun fileFor(key: String): File? {
        if (key.startsWith("local:")) return File(modelsDir, key.removePrefix("local:")).takeIf { it.exists() }
        val spec = catalog.firstOrNull { it.key == key } ?: return null
        return File(modelsDir, spec.filename)
    }

    fun cancelDownload() { cancelFlag.set(true) }
    fun deleteModel(key: String): Boolean {
        val f = fileFor(key) ?: return false
        File(f.parentFile, f.name + ".part").delete()
        return f.delete()
    }

    fun importLocalGguf(uri: Uri): Pair<String, File> {
        var name = "custom_model.gguf"
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) name = c.getString(0) ?: name
        }
        val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_").let { if (it.lowercase().endsWith(".gguf")) it else "$it.gguf" }
        val dest = File(modelsDir, safe)
        context.contentResolver.openInputStream(uri)?.use { inp ->
            FileOutputStream(dest).use { out ->
                val buf = ByteArray(65536); var n: Int
                while (inp.read(buf).also { n = it } != -1) out.write(buf, 0, n)
            }
        } ?: throw IllegalStateException("Could not read file.")
        return "local:$safe" to dest
    }

    fun downloadModel(key: String, onProgress: (Long, Long, Int) -> Unit): File {
        val spec = catalog.firstOrNull { it.key == key } ?: throw IllegalArgumentException("Unknown model")
        val target = File(modelsDir, spec.filename)
        val part = File(modelsDir, "${spec.filename}.part")
        cancelFlag.set(false); downloadingKey = key
        try {
            var existing = if (part.exists()) part.length() else 0L
            var curUrl = spec.url
            for (hop in 0 until 6) {
                val conn = (URL(curUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false; connectTimeout = 20_000; readTimeout = 30_000
                    setRequestProperty("User-Agent", "EthioStudyPro-Android/1.6")
                    if (existing > 0) setRequestProperty("Range", "bytes=$existing-")
                }
                val code = conn.responseCode
                if (code in 301..308) {
                    val loc = conn.getHeaderField("Location") ?: break
                    conn.disconnect(); curUrl = loc; continue
                }
                if (code == 416) { conn.disconnect(); part.renameTo(target); return target }
                if (code !in 200..299) { conn.disconnect(); throw IllegalStateException("HTTP $code") }
                val partial = (code == 206)
                if (!partial) existing = 0L
                val total = if (conn.contentLengthLong > 0) existing + conn.contentLengthLong else spec.approxBytes
                var dl = existing; var lastMs = 0L
                conn.inputStream.use { inp ->
                    FileOutputStream(part, partial).use { out ->
                        val buf = ByteArray(65536); var n: Int
                        while (inp.read(buf).also { n = it } != -1) {
                            if (cancelFlag.get()) throw InterruptedException("Cancelled")
                            out.write(buf, 0, n); dl += n
                            val now = System.currentTimeMillis()
                            if (now - lastMs >= 350) {
                                lastMs = now
                                onProgress(dl, total, ((dl * 100L) / total.coerceAtLeast(1L)).toInt().coerceIn(0, 99))
                            }
                        }
                    }
                }
                conn.disconnect()
                if (target.exists()) target.delete()
                if (!part.renameTo(target)) throw IllegalStateException("Rename failed")
                onProgress(dl, dl, 100)
                return target
            }
            throw IllegalStateException("Too many redirects")
        } finally { downloadingKey = null }
    }

    fun listModelsJson(activeKey: String?): JSONArray {
        val arr = JSONArray()
        for (s in catalog) {
            val f = File(modelsDir, s.filename)
            val cached = f.exists() && f.length() > 10_000_000L
            arr.put(JSONObject().put("key", s.key).put("name", s.name).put("persona", s.persona).put("size_label", s.sizeLabel).put("cached", cached).put("active", cached && activeKey == s.key).put("downloading", downloadingKey == s.key))
        }
        val known = catalog.map { it.filename }.toSet()
        modelsDir.listFiles()?.filter { it.isFile && it.name.lowercase().endsWith(".gguf") && it.name !in known }?.forEach { f ->
            val key = "local:${f.name}"
            arr.put(JSONObject().put("key", key).put("name", "Imported: ${f.name}").put("persona", "Custom local GGUF model").put("size_label", "${f.length() / (1024 * 1024)} MB").put("cached", true).put("active", activeKey == key).put("downloading", false))
        }
        return arr
    }
}
