package et.tanahike.ethiostudy.ai

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets

class LlamaEngine(private val context: Context) {
    interface TokenCallback { fun onTokenBytes(bytes: ByteArray) }
    companion object {
        private var libraryLoaded = false
        init {
            try { System.loadLibrary("ethio_llama"); libraryLoaded = true }
            catch (t: Throwable) { Log.e("LlamaEngine", "Native load failed", t) }
        }
        fun formatChatML(sys: String, user: String): String =
            "<|im_start|>system\n$sys<|im_end|>\n<|im_start|>user\n$user<|im_end|>\n<|im_start|>assistant\n"
    }

    @Volatile var activeModelKey: String? = null; private set
    @Volatile var lastTokensPerSec: Float = 0f; private set

    private external fun nativeLoadModel(path: String, nCtx: Int, nThreads: Int): Boolean
    private external fun nativeUnloadModel()
    private external fun nativeIsLoaded(): Boolean
    private external fun nativeStop()
    private external fun nativeGenerate(prompt: String, maxTokens: Int, temperature: Float, callback: TokenCallback): Int

    fun isLibraryAvailable(): Boolean = libraryLoaded
    fun isLoaded(): Boolean = libraryLoaded && nativeIsLoaded()

    fun totalRamMb(): Long {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.totalMem / (1024L * 1024L)
    }

    fun ramWarningForModel(key: String): String? {
        val ram = totalRamMb()
        return when {
            key == "hakim-3b" && ram < 4200 -> "Phone RAM is ${ram} MB. Hakim 3B may be slow; Hakim 0.5B or 1.5B is safer."
            key == "hakim-1.5b" && ram < 2600 -> "Phone RAM is ${ram} MB. Hakim 0.5B is recommended."
            else -> null
        }
    }

    suspend fun loadModel(key: String, file: File, nCtx: Int = 2048): Boolean = withContext(Dispatchers.IO) {
        if (!libraryLoaded || !file.exists()) return@withContext false
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6).let { if (it >= 6) 4 else it }
        val ok = nativeLoadModel(file.absolutePath, nCtx, threads)
        activeModelKey = if (ok) key else null
        ok
    }

    suspend fun unloadModel() = withContext(Dispatchers.IO) {
        if (libraryLoaded) nativeUnloadModel()
        activeModelKey = null
    }

    fun stop() { if (libraryLoaded) nativeStop() }

    fun generateStream(prompt: String, maxTokens: Int = 520, temperature: Float = 0.25f): Flow<String> = channelFlow {
        if (!isLoaded()) throw IllegalStateException("No offline GGUF model loaded.")
        val start = System.nanoTime()
        val buf = ByteArrayOutputStream()
        var countTokens = 0
        val cb = object : TokenCallback {
            override fun onTokenBytes(bytes: ByteArray) {
                buf.write(bytes)
                val raw = buf.toByteArray()
                val safe = completeUtf8Len(raw)
                if (safe > 0) {
                    val text = String(raw, 0, safe, StandardCharsets.UTF_8)
                    buf.reset()
                    if (safe < raw.size) buf.write(raw, safe, raw.size - safe)
                    countTokens++; trySend(text)
                }
            }
        }
        val n = withContext(Dispatchers.IO) { nativeGenerate(prompt, maxTokens, temperature, cb) }
        if (buf.size() > 0) trySend(String(buf.toByteArray(), StandardCharsets.UTF_8))
        val secs = ((System.nanoTime() - start) / 1_000_000_000.0).coerceAtLeast(0.05)
        lastTokensPerSec = (if (n > 0) n else countTokens) / secs.toFloat()
    }

    private fun completeUtf8Len(b: ByteArray): Int {
        var i = 0
        while (i < b.size) {
            val v = b[i].toInt() and 0xFF
            val len = when { v < 0x80 -> 1; (v and 0xE0) == 0xC0 -> 2; (v and 0xF0) == 0xE0 -> 3; (v and 0xF8) == 0xF0 -> 4; else -> 1 }
            if (i + len > b.size) break
            i += len
        }
        return i
    }
}
