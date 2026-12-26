package et.tanahike.ethiostudy.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.math.ln

data class SearchHit(val bookId: Long, val bookTitle: String, val pageNum: Int, val content: String, val score: Double)

class StudyDatabase(context: Context) : SQLiteOpenHelper(context, "ethio_study.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE books (id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL, source_type TEXT NOT NULL, pages_count INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE chunks (id INTEGER PRIMARY KEY AUTOINCREMENT, book_id INTEGER NOT NULL, page_num INTEGER NOT NULL, content TEXT NOT NULL, FOREIGN KEY(book_id) REFERENCES books(id) ON DELETE CASCADE)")
        db.execSQL("CREATE INDEX idx_chunks_book ON chunks(book_id, page_num)")
        db.execSQL("CREATE TABLE notes (id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL, content TEXT NOT NULL, note_type TEXT NOT NULL DEFAULT 'text', created_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE settings (k TEXT PRIMARY KEY, v TEXT NOT NULL)")
        mapOf(
            "theme" to "notebooklm", "offline_theme" to "notebooklm",
            "language" to "Amharic", "run_mode" to "offline",
            "online_provider" to "gemini", "gemini_model" to "gemini-3.1-flash-lite",
            "openai_model" to "gpt-6-luna", "agentic_mode" to "on"
        ).forEach { (k, v) ->
            db.insertWithOnConflict("settings", null, ContentValues().apply { put("k", k); put("v", v) }, SQLiteDatabase.CONFLICT_IGNORE)
        }
    }

    override fun onConfigure(db: SQLiteDatabase) { super.onConfigure(db); db.setForeignKeyConstraintsEnabled(true) }
    override fun onUpgrade(db: SQLiteDatabase, oldV: Int, newV: Int) {}

    private fun aesKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey("ethio_api_aes", null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder("ethio_api_aes", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return gen.generateKey()
    }

    private fun encryptSecret(plain: String): String {
        if (plain.isBlank()) return ""
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, aesKey()) }
        return "enc:" + Base64.encodeToString(c.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(c.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }

    private fun decryptSecret(stored: String): String {
        if (!stored.startsWith("enc:")) return stored
        return try {
            val parts = stored.split(":", limit = 3)
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, aesKey(), GCMParameterSpec(128, Base64.decode(parts[1], Base64.NO_WRAP)))
            }
            String(c.doFinal(Base64.decode(parts[2], Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (_: Throwable) { "" }
    }

    fun getSetting(key: String, fallback: String = ""): String {
        readableDatabase.rawQuery("SELECT v FROM settings WHERE k = ?", arrayOf(key)).use { c ->
            if (!c.moveToFirst()) return fallback
            val raw = c.getString(0)
            return if (key.endsWith("_api_key")) decryptSecret(raw) else raw
        }
    }

    fun setSetting(key: String, value: String) {
        val stored = if (key.endsWith("_api_key")) encryptSecret(value.trim()) else value
        writableDatabase.insertWithOnConflict("settings", null, ContentValues().apply { put("k", key); put("v", stored) }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getAllSettingsJson(): JSONObject {
        val obj = JSONObject()
        readableDatabase.rawQuery("SELECT k, v FROM settings", null).use { c ->
            while (c.moveToNext()) {
                val k = c.getString(0); val v = c.getString(1)
                when (k) {
                    "gemini_api_key" -> obj.put("has_gemini_key", v.isNotBlank())
                    "openai_api_key" -> obj.put("has_openai_key", v.isNotBlank())
                    else -> obj.put(k, v)
                }
            }
        }
        return obj
    }

    fun addBookWithPages(title: String, sourceType: String, pages: List<Pair<Int, String>>): Long {
        val db = writableDatabase; db.beginTransaction()
        try {
            val bid = db.insert("books", null, ContentValues().apply { put("title", title); put("source_type", sourceType); put("pages_count", pages.size); put("created_at", System.currentTimeMillis()) })
            for ((p, txt) in pages) db.insert("chunks", null, ContentValues().apply { put("book_id", bid); put("page_num", p); put("content", txt) })
            db.setTransactionSuccessful(); return bid
        } finally { db.endTransaction() }
    }

    fun listBooksJson(): JSONArray {
        val arr = JSONArray()
        readableDatabase.rawQuery("SELECT id, title, source_type, pages_count FROM books ORDER BY id DESC", null).use { c ->
            while (c.moveToNext()) arr.put(JSONObject().put("id", c.getLong(0)).put("title", c.getString(1)).put("source_type", c.getString(2)).put("pages_count", c.getInt(3)))
        }
        return arr
    }

    fun totalPagesCount(): Int = readableDatabase.rawQuery("SELECT COALESCE(SUM(pages_count),0) FROM books", null).use { if (it.moveToFirst()) it.getInt(0) else 0 }
    fun deleteBook(id: Long) { writableDatabase.delete("chunks", "book_id=?", arrayOf(id.toString())); writableDatabase.delete("books", "id=?", arrayOf(id.toString())) }

    fun getPageJson(bookId: Long, pageNum: Int): JSONObject {
        readableDatabase.rawQuery("SELECT b.title, c.page_num, c.content FROM chunks c JOIN books b ON b.id=c.book_id WHERE c.book_id=? AND c.page_num=? LIMIT 1", arrayOf(bookId.toString(), pageNum.toString())).use { c ->
            if (c.moveToFirst()) return JSONObject().put("title", c.getString(0)).put("page_num", c.getInt(1)).put("content", c.getString(2))
        }
        return JSONObject().put("title", "Not found").put("page_num", pageNum).put("content", "Page not found.")
    }

    fun addNote(title: String, content: String, noteType: String = "text"): Long =
        writableDatabase.insert("notes", null, ContentValues().apply { put("title", title); put("content", content); put("note_type", noteType); put("created_at", System.currentTimeMillis()) })

    fun listNotesJson(): JSONArray {
        val arr = JSONArray()
        readableDatabase.rawQuery("SELECT id, title, content, note_type FROM notes ORDER BY id DESC", null).use { c ->
            while (c.moveToNext()) arr.put(JSONObject().put("id", c.getLong(0)).put("title", c.getString(1)).put("content", c.getString(2)).put("note_type", c.getString(3)))
        }
        return arr
    }

    fun exportNotesMarkdown(): String {
        val fence = "\u0060\u0060\u0060"
        val sb = StringBuilder("# EthioStudy Pro - Study Notes\n_Daniel Aschalew - Tanahike School_\n\n")
        readableDatabase.rawQuery("SELECT title, content, note_type FROM notes ORDER BY id DESC", null).use { c ->
            while (c.moveToNext()) {
                sb.append("## ").append(c.getString(0)).append("\n\n")
                if (c.getString(2) == "visual") sb.append(fence).append("html\n").append(c.getString(1)).append("\n").append(fence).append("\n\n")
                else sb.append(c.getString(1)).append("\n\n")
                sb.append("---\n\n")
            }
        }
        return sb.toString()
    }

    fun deleteNote(id: Long) { writableDatabase.delete("notes", "id=?", arrayOf(id.toString())) }

    private fun tokenize(text: String): List<String> = text.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 2 }

    fun searchChunks(query: String, bookIds: List<Long>, limit: Int = 4): List<SearchHit> {
        val qTerms = tokenize(query).toSet()
        if (qTerms.isEmpty() || bookIds.isEmpty()) return emptyList()
        val ph = bookIds.joinToString(",") { "?" }; val args = bookIds.map { it.toString() }.toTypedArray()
        data class Doc(val bid: Long, val title: String, val page: Int, val content: String, val tokens: List<String>)
        val docs = mutableListOf<Doc>()
        readableDatabase.rawQuery("SELECT c.book_id, b.title, c.page_num, c.content FROM chunks c JOIN books b ON b.id=c.book_id WHERE c.book_id IN ($ph)", args).use { c ->
            while (c.moveToNext()) { val txt = c.getString(3); docs.add(Doc(c.getLong(0), c.getString(1), c.getInt(2), txt, tokenize(txt))) }
        }
        if (docs.isEmpty()) return emptyList()
        val avgLen = docs.map { it.tokens.size }.average().coerceAtLeast(1.0)
        val df = qTerms.associateWith { t -> docs.count { t in it.tokens } }
        val unitM = Regex("\\b(?:unit|chapter)\\s+(\\d{1,2})\\b", RegexOption.IGNORE_CASE).find(query)
        val unitPat = unitM?.let { Regex("\\b(?:unit|chapter)\\s+${it.groupValues[1]}\\b", RegexOption.IGNORE_CASE) }
        val n = docs.size.toDouble()
        return docs.mapNotNull { d ->
            var score = 0.0
            val freqs = d.tokens.groupingBy { it }.eachCount()
            val dLen = d.tokens.size.toDouble().coerceAtLeast(1.0)
            for (t in qTerms) {
                val tf = (freqs[t] ?: 0).toDouble(); if (tf <= 0.0) continue
                val idf = ln((n - (df[t] ?: 0) + 0.5) / ((df[t] ?: 0) + 0.5) + 1.0)
                score += idf * ((tf * 2.5) / (tf + 1.5 * (0.25 + 0.75 * dLen / avgLen)))
            }
            if (unitPat != null && unitPat.containsMatchIn(d.content.take(500))) score += 12.0
            if (score > 0.0) SearchHit(d.bid, d.title, d.page, d.content, score) else null
        }.sortedByDescending { it.score }.take(limit)
    }
}
