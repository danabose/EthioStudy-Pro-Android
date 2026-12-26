package et.tanahike.ethiostudy.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL

class PdfIndexer(private val context: Context, private val db: StudyDatabase) {
    @Volatile private var ready = false
    private fun ensurePdfBox() { if (!ready) { PDFBoxResourceLoader.init(context.applicationContext); ready = true } }

    fun getDisplayName(uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) return c.getString(0) ?: "document.pdf"
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "document.pdf"
    }

    private fun indexBytes(name: String, bytes: ByteArray): Pair<Long, Int> {
        val lower = name.lowercase()
        val pages = mutableListOf<Pair<Int, String>>()
        if (lower.endsWith(".pdf")) {
            ensurePdfBox()
            PDDocument.load(ByteArrayInputStream(bytes)).use { doc ->
                val stripper = PDFTextStripper()
                for (p in 1..doc.numberOfPages) {
                    stripper.startPage = p; stripper.endPage = p
                    val txt = stripper.getText(doc).replace(Regex("\\s+"), " ").trim()
                    if (txt.isNotEmpty()) pages.add(p to txt.take(4500))
                }
            }
            if (pages.isEmpty()) pages.add(1 to "No selectable text found in $name.")
            return db.addBookWithPages(name, "PDF", pages) to pages.size
        } else {
            val clean = String(bytes, Charsets.UTF_8).replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()
            var i = 0; var p = 1
            while (i < clean.length) {
                val end = (i + 1800).coerceAtMost(clean.length)
                pages.add(p to clean.substring(i, end))
                i = end; p++
            }
            if (pages.isEmpty()) pages.add(1 to "(Empty document)")
            return db.addBookWithPages(name, lower.substringAfterLast('.', "TXT").uppercase(), pages) to pages.size
        }
    }

    fun indexUri(uri: Uri): Pair<Long, Int> {
        val name = getDisplayName(uri)
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IllegalStateException("Cannot read selected file.")
        return indexBytes(name, bytes)
    }

    fun indexUrl(rawUrl: String): Pair<Long, Int> {
        val conn = (URL(rawUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000; readTimeout = 30_000; setRequestProperty("User-Agent", "EthioStudyPro/1.6")
        }
        val bytes = conn.inputStream.use { it.readBytes() }
        val ctype = conn.contentType ?: ""
        conn.disconnect()
        var name = rawUrl.substringAfterLast('/').substringBefore('?').ifBlank { "Web_Source" }
        if ("pdf" in ctype.lowercase() && !name.lowercase().endsWith(".pdf")) name += ".pdf"
        return indexBytes(name, bytes)
    }
}
