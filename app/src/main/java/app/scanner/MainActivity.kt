package app.scanner

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.RESULT_FORMAT_JPEG
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.SCANNER_MODE_FULL
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

sealed interface Dlg {
    data class Rename(val doc: Doc) : Dlg
    data class Enhance(val doc: Doc) : Dlg
    data class Delete(val docs: List<Doc>) : Dlg
    data class Ocr(val text: String) : Dlg
}

private val Bg = Color(0xFF1C1C1E)
private val Sheet = Color(0xFF2B2B2E)
private val Field = Color(0xFF0F0F10)
private val Btn = Color(0xFF4A4A4D)
private val Teal = Color(0xFF1DBFA0)
private val Dim = Color(0xFF8E8E93)

class MainActivity : ComponentActivity() {
    private lateinit var store: Store
    private var docs by mutableStateOf(listOf<Doc>())
    private var rev by mutableStateOf(0) // bumps on every refresh so thumbnails reload after enhancing
    private var busy by mutableStateOf(false)
    private var dlg by mutableStateOf<Dlg?>(null)

    private var batch = false
    private var scanLimit = 100
    private var scanName: String? = null
    private val fmt = SimpleDateFormat("MM/dd/yyyy HH:mm", Locale.getDefault())

    // ---------- launchers ----------
    private val scanResult = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        val uris = if (r.resultCode == RESULT_OK)
            GmsDocumentScanningResult.fromActivityResultIntent(r.data)?.pages?.map { it.imageUri } else null
        if (uris.isNullOrEmpty()) { batch = false; return@registerForActivityResult }
        val name = scanName
        work({ store.add(uris, name) }) { if (batch) scan() } // batch: reopen scanner right away
    }
    private val pickImages = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { u ->
        if (u.isNotEmpty()) work({ store.add(u) })
    }
    private val pickPdf = registerForActivityResult(ActivityResultContracts.GetContent()) { u ->
        if (u != null) work({ store.addPdf(u) })
    }
    private val pickOcr = registerForActivityResult(ActivityResultContracts.GetContent()) { u ->
        if (u != null) work({ store.ocr(listOf(u)) }) { dlg = Dlg.Ocr(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        refresh()
        setContent { App() }
    }

    // ---------- helpers ----------
    private fun refresh() { docs = store.list(); rev++ }
    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_LONG).show()

    private fun <T> work(task: () -> T, done: (T) -> Unit = {}) {
        busy = true
        thread {
            val r = runCatching(task)
            runOnUiThread {
                busy = false
                refresh()
                r.onSuccess(done).onFailure { toast("Failed: ${it.message}") }
            }
        }
    }

    private fun startScan(limit: Int = 100, name: String? = null, batchMode: Boolean = false) {
        scanLimit = limit; scanName = name; batch = batchMode
        scan()
    }

    private fun scan() {
        val o = GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(true)
            .setPageLimit(scanLimit)
            .setResultFormats(RESULT_FORMAT_JPEG)
            .setScannerMode(SCANNER_MODE_FULL)
            .build()
        GmsDocumentScanning.getClient(o).getStartScanIntent(this)
            .addOnSuccessListener { scanResult.launch(IntentSenderRequest.Builder(it).build()) }
            .addOnFailureListener { batch = false; toast("Scanner failed: ${it.message}") }
    }

    private fun send(uri: Uri, view: Boolean) {
        val i = if (view) Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/pdf")
        else Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, uri)
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(if (view) i else Intent.createChooser(i, null))
        } catch (_: ActivityNotFoundException) { toast("No app can open this") }
    }

    // ---------- UI ----------
    @Composable
    private fun App() {
        var query by remember { mutableStateOf("") }
        var open by remember { mutableStateOf<String?>(null) }
        var checked by remember { mutableStateOf(setOf<String>()) }
        val shown = docs.filter { it.name.contains(query, ignoreCase = true) }
        val sel = docs.filter { it.id in checked }

        MaterialTheme(colorScheme = darkColorScheme(primary = Teal)) {
            Box(Modifier.fillMaxSize().background(Bg)) {
                Column(Modifier.fillMaxSize()) {
                    TextField(
                        query, { query = it },
                        Modifier.fillMaxWidth().padding(12.dp),
                        placeholder = { Text("Search") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = Field, unfocusedContainerColor = Field,
                            focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent),
                    )
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                        Tile("📷", "Smart Scan", Modifier.weight(1f)) { startScan() }
                        Tile("🗂", "Batch Scan", Modifier.weight(1f)) { startScan(batchMode = true) }
                        Tile("🖼", "Import Images", Modifier.weight(1f)) { pickImages.launch("image/*") }
                        Tile("📁", "Import Files", Modifier.weight(1f)) { pickPdf.launch("application/pdf") }
                    }
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                        Tile("🪪", "ID Cards", Modifier.weight(1f)) { startScan(limit = 2, name = "ID card") }
                        Tile("🔤", "Extract Text", Modifier.weight(1f)) { pickOcr.launch("image/*") }
                        Spacer(Modifier.weight(2f))
                    }
                    Spacer(Modifier.height(8.dp))
                    Surface(
                        Modifier.weight(1f).fillMaxWidth(),
                        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                        color = Sheet,
                    ) {
                        Column {
                            Text("Recents", Modifier.padding(16.dp), color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                            if (shown.isEmpty()) Text("No scans yet. Tap the camera.", Modifier.padding(16.dp), color = Dim)
                            LazyColumn(contentPadding = PaddingValues(bottom = 100.dp)) {
                                items(shown, key = { it.id }) { d ->
                                    val expanded = open == d.id
                                    Column(
                                        Modifier.fillMaxWidth()
                                            .clickable { open = if (expanded) null else d.id }
                                            .padding(horizontal = 16.dp, vertical = 10.dp)
                                    ) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Thumb(d.pages.first())
                                            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                                                Text(d.name, color = Color.White, fontSize = 17.sp, maxLines = 2)
                                                Text("${fmt.format(Date(d.created))}   📄 ${d.pages.size}", color = Dim, fontSize = 14.sp)
                                            }
                                            Checkbox(d.id in checked, { checked = if (it) checked + d.id else checked - d.id })
                                        }
                                        if (expanded) Actions(d)
                                    }
                                    HorizontalDivider(color = Color(0xFF3A3A3D))
                                }
                            }
                        }
                    }
                }

                if (sel.isEmpty()) {
                    Box(
                        Modifier.align(Alignment.BottomEnd).padding(20.dp).size(68.dp)
                            .background(Teal, CircleShape).clickable { startScan() },
                        contentAlignment = Alignment.Center,
                    ) { Text("📷", fontSize = 28.sp) }
                } else {
                    Row(
                        Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Btn).padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("${sel.size} selected", color = Color.White)
                        if (sel.size > 1) TextButton({ work({ store.merge(sel) }) { checked = emptySet() } }) { Text("Merge into one") }
                        TextButton({ dlg = Dlg.Delete(sel) }) { Text("Delete") }
                    }
                }
            }

            // ---------- dialogs ----------
            when (val d = dlg) {
                null -> {}
                is Dlg.Rename -> {
                    var t by remember { mutableStateOf(d.doc.name) }
                    AlertDialog(
                        onDismissRequest = { dlg = null },
                        title = { Text("Rename") },
                        text = { OutlinedTextField(t, { t = it }, singleLine = true) },
                        confirmButton = {
                            TextButton({
                                val n = t.trim(); dlg = null
                                if (n.isNotEmpty()) work({ store.rename(d.doc, n) })
                            }) { Text("Save") }
                        },
                        dismissButton = { TextButton({ dlg = null }) { Text("Cancel") } },
                    )
                }
                is Dlg.Enhance -> AlertDialog(
                    onDismissRequest = { dlg = null },
                    title = { Text("Enhance image") },
                    text = {
                        Column {
                            Look.values().forEach { look ->
                                TextButton({ dlg = null; work({ store.enhance(d.doc, look) }) { toast("Applied ${look.label}") } }) { Text(look.label) }
                            }
                        }
                    },
                    confirmButton = {},
                    dismissButton = { TextButton({ dlg = null }) { Text("Cancel") } },
                )
                is Dlg.Delete -> AlertDialog(
                    onDismissRequest = { dlg = null },
                    title = { Text("Delete ${d.docs.size} document(s)?") },
                    text = { Text("This cannot be undone.") },
                    confirmButton = {
                        TextButton({
                            dlg = null
                            work({ store.delete(d.docs) }) { checked = emptySet(); open = null }
                        }) { Text("Delete") }
                    },
                    dismissButton = { TextButton({ dlg = null }) { Text("Cancel") } },
                )
                is Dlg.Ocr -> AlertDialog(
                    onDismissRequest = { dlg = null },
                    title = { Text("Extracted text") },
                    text = {
                        Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                            Text(d.text.ifBlank { "No text found" })
                        }
                    },
                    confirmButton = {
                        TextButton({
                            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("text", d.text))
                            toast("Copied")
                        }) { Text("Copy") }
                    },
                    dismissButton = { TextButton({ dlg = null }) { Text("Close") } },
                )
            }
        }
    }

    @Composable
    private fun Tile(icon: String, label: String, mod: Modifier, onClick: () -> Unit) {
        Column(mod.clickable(onClick = onClick).padding(vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(58.dp).background(Sheet, CircleShape), contentAlignment = Alignment.Center) {
                Text(icon, fontSize = 24.sp)
            }
            Text(label, Modifier.padding(top = 6.dp), color = Color.White, fontSize = 13.sp, textAlign = TextAlign.Center)
        }
    }

    @Composable
    private fun Thumb(f: File) {
        val bmp by produceState<Bitmap?>(null, f.path, rev) { value = withContext(Dispatchers.IO) { store.thumb(f) } }
        Box(Modifier.size(64.dp, 80.dp).clip(RoundedCornerShape(6.dp)).background(Color.White)) {
            bmp?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        }
    }

    @Composable
    private fun Act(label: String, mod: Modifier, onClick: () -> Unit) {
        Button(
            onClick, mod.height(44.dp),
            shape = RoundedCornerShape(6.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Btn, contentColor = Color.White),
            contentPadding = PaddingValues(0.dp),
        ) { Text(label) }
    }

    @Composable
    private fun Actions(d: Doc) {
        var menu by remember { mutableStateOf(false) }
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Act("Share", Modifier.weight(1f)) { work({ store.pdfUri(d) }) { send(it, false) } }
            Act("Enhance", Modifier.weight(1f)) { dlg = Dlg.Enhance(d) }
            Act("View", Modifier.weight(1f)) { work({ store.pdfUri(d) }) { send(it, true) } }
            Box {
                Act("⋮", Modifier.width(48.dp)) { menu = true }
                DropdownMenu(menu, { menu = false }) {
                    listOf<Pair<String, () -> Unit>>(
                        "Rename" to { dlg = Dlg.Rename(d) },
                        "Download as PDF" to { work({ store.savePdf(d) }) { toast("Saved to Downloads/Scans") } },
                        "Download as images" to { work({ store.saveImages(d) }) { toast("Saved to Pictures/Scans") } },
                        "Extract text" to { work({ store.ocr(d.pages.map { Uri.fromFile(it) }) }) { dlg = Dlg.Ocr(it) } },
                        "Delete" to { dlg = Dlg.Delete(listOf(d)) },
                    ).forEach { (label, f) ->
                        DropdownMenuItem(text = { Text(label) }, onClick = { menu = false; f() })
                    }
                }
            }
        }
    }
}
