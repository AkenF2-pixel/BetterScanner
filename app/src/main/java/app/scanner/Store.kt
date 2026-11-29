package app.scanner

import android.content.ContentValues
import android.content.Context
import android.graphics.*
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class Doc(val id: String, val name: String, val pages: List<File>) {
    val created: Long get() = id.toLong()
}

enum class Look(val label: String, val contrast: Float, val offset: Float, val gray: Boolean) {
    ORIGINAL("Original", 1f, 0f, false),
    MAGIC("Magic color", 1.35f, 20f, false),
    GRAY("Grayscale", 1.2f, 10f, true),
    BW("Black & white", 3f, 40f, true);

    fun filter(): ColorMatrixColorFilter {
        val t = 128f * (1 - contrast) + offset
        val m = ColorMatrix().apply { if (gray) setSaturation(0f) }
        m.postConcat(ColorMatrix(floatArrayOf(
            contrast, 0f, 0f, 0f, t,
            0f, contrast, 0f, 0f, t,
            0f, 0f, contrast, 0f, t,
            0f, 0f, 0f, 1f, 0f)))
        return ColorMatrixColorFilter(m)
    }
}

// Each document is a folder in filesDir/docs/<timestamp>/ holding page_000.jpg ... and name.txt.
class Store(private val ctx: Context) {
    private val root = File(ctx.filesDir, "docs").apply { mkdirs() }

    private fun stamp() = SimpleDateFormat("yyyy-MM-dd HH.mm", Locale.US).format(Date())
    private fun safe(s: String) = s.replace(Regex("[\\\\/:*?\"<>|]"), "_")
    private fun page(dir: File, i: Int) = File(dir, "page_%03d.jpg".format(i))

    private fun newDir(): File {
        var id = System.currentTimeMillis()
        while (File(root, "$id").exists()) id++
        return File(root, "$id").apply { mkdirs() }
    }

    private fun read(d: File): Doc? {
        val pages = d.listFiles { f -> f.name.endsWith(".jpg") }?.sortedBy { it.name }.orEmpty()
        if (pages.isEmpty()) return null
        val name = File(d, "name.txt").takeIf { it.exists() }?.readText()?.trim().orEmpty().ifEmpty { d.name }
        return Doc(d.name, name, pages)
    }

    fun list(): List<Doc> =
        root.listFiles().orEmpty().filter { it.isDirectory }.mapNotNull { read(it) }.sortedByDescending { it.created }

    fun thumb(f: File): Bitmap? =
        BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = 8 })

    // ---- create ----
    fun add(uris: List<Uri>, name: String? = null) {
        val dir = newDir()
        uris.forEachIndexed { i, u ->
            ctx.contentResolver.openInputStream(u)!!.use { inp -> page(dir, i).outputStream().use { inp.copyTo(it) } }
        }
        File(dir, "name.txt").writeText(name ?: "Scan ${stamp()}")
    }

    fun addPdf(uri: Uri) {
        val dir = newDir()
        ctx.contentResolver.openFileDescriptor(uri, "r")!!.use { fd ->
            PdfRenderer(fd).use { r ->
                for (i in 0 until r.pageCount) r.openPage(i).use { p ->
                    val w = 1600
                    val b = Bitmap.createBitmap(w, w * p.height / p.width, Bitmap.Config.ARGB_8888)
                    b.eraseColor(Color.WHITE)
                    p.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    page(dir, i).outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 90, it) }
                    b.recycle()
                }
            }
        }
        File(dir, "name.txt").writeText("Imported ${stamp()}")
    }

    fun merge(docs: List<Doc>) {
        val dir = newDir()
        docs.sortedBy { it.created }.flatMap { it.pages }.forEachIndexed { i, p -> p.copyTo(page(dir, i)) }
        File(dir, "name.txt").writeText("Merged ${stamp()}")
    }

    fun rename(doc: Doc, name: String) = File(root, "${doc.id}/name.txt").writeText(name)

    fun delete(docs: List<Doc>) = docs.forEach { File(root, it.id).deleteRecursively() }

    // ---- enhance (keeps an .orig copy so "Original" can always restore) ----
    fun enhance(doc: Doc, look: Look) = doc.pages.forEach { p ->
        val orig = File(p.path + ".orig")
        if (!orig.exists()) p.copyTo(orig)
        if (look == Look.ORIGINAL) {
            orig.copyTo(p, overwrite = true)
        } else {
            val src = BitmapFactory.decodeFile(orig.path)
            val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
            Canvas(out).drawBitmap(src, 0f, 0f, Paint().apply { colorFilter = look.filter() })
            p.outputStream().use { out.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            src.recycle(); out.recycle()
        }
    }

    // ---- export ----
    private fun pdf(doc: Doc, out: OutputStream) {
        val pdf = PdfDocument()
        doc.pages.forEachIndexed { i, p ->
            val b = BitmapFactory.decodeFile(p.path)
            val w = 595
            val h = (w.toFloat() * b.height / b.width).toInt()
            val pg = pdf.startPage(PdfDocument.PageInfo.Builder(w, h, i + 1).create())
            pg.canvas.drawBitmap(b, null, Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
            pdf.finishPage(pg)
            b.recycle()
        }
        pdf.writeTo(out)
        pdf.close()
    }

    fun pdfUri(doc: Doc): Uri {
        val f = File(File(ctx.cacheDir, "pdf").apply { mkdirs() }, "${safe(doc.name)}.pdf")
        f.outputStream().use { pdf(doc, it) }
        return FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
    }

    fun savePdf(doc: Doc) {
        val v = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, "${safe(doc.name)}.pdf")
            put(MediaStore.Downloads.MIME_TYPE, "application/pdf")
            put(MediaStore.Downloads.RELATIVE_PATH, "Download/Scans")
        }
        val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)!!
        ctx.contentResolver.openOutputStream(uri)!!.use { pdf(doc, it) }
    }

    fun saveImages(doc: Doc) = doc.pages.forEachIndexed { i, p ->
        val v = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "${safe(doc.name)}_${i + 1}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Scans")
        }
        val uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v)!!
        ctx.contentResolver.openOutputStream(uri)!!.use { o -> p.inputStream().use { it.copyTo(o) } }
    }

    // ---- OCR (on-device, Latin script) ----
    fun ocr(uris: List<Uri>): String {
        val rec = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        return uris.joinToString("\n\n") { Tasks.await(rec.process(InputImage.fromFilePath(ctx, it))).text }
    }
}
