package com.vo45.m3uupdater

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import java.io.File
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class M3uEntry(
    val uid: Long,
    val extinfLine: String,
    val extraLines: List<String>,
    val channelName: String,
    val groupTitle: String,
    val streamUrl: String
)

data class ParsedM3u(
    val headerLines: List<String>,
    val entries: List<M3uEntry>
)

data class UpdateReport(
    val totalTargetCount: Int,
    val updatedCount: Int,
    val unchangedCount: Int,
    val savedPathMessage: String,
    val updatedNames: List<String>,
    val unmatchedNames: List<String>,
    val mergedRawContent: String
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            M3uUpdaterScreen()
        }
    }
}

fun getFileNameFromUri(context: Context, uri: Uri): String {
    var name: String? = null
    context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (idx >= 0 && cursor.moveToFirst()) {
            name = cursor.getString(idx)
        }
    }
    return name ?: uri.lastPathSegment ?: "dosya.m3u"
}

fun readTextFromUri(context: Context, uri: Uri): String {
    return context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use {
        it.readText()
    } ?: ""
}

fun extractGroupTitle(extinfLine: String): String {
    val regex = Regex("""group-title\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE)
    return regex.find(extinfLine)?.groupValues?.getOrNull(1)?.trim() ?: ""
}

fun buildUpdatedExtinfLine(oldExtinf: String, newName: String, newGroup: String): String {
    val commaIdx = oldExtinf.lastIndexOf(',')
    var prefix = if (commaIdx >= 0) oldExtinf.substring(0, commaIdx) else oldExtinf
    val groupRegex = Regex("""group-title\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE)

    prefix = if (groupRegex.containsMatchIn(prefix)) {
        if (newGroup.isNotBlank()) {
            groupRegex.replace(prefix) { """group-title="${newGroup.replace("\"", "")}"""" }
        } else {
            groupRegex.replace(prefix, "").replace(Regex("""\s+"""), " ").trim()
        }
    } else {
        if (newGroup.isNotBlank()) {
            """$prefix group-title="${newGroup.replace("\"", "")}""""
        } else {
            prefix
        }
    }

    val safeName = newName.replace(",", " ").trim().ifEmpty { "Bilinmeyen Kanal" }
    return "$prefix,$safeName"
}

fun parseM3uContent(raw: String): ParsedM3u {
    val lines = raw.replace("\r\n", "\n").replace("\r", "\n").split("\n")
    val headerLines = mutableListOf<String>()
    val entries = mutableListOf<M3uEntry>()

    var currentExtinf: String? = null
    val extraProps = mutableListOf<String>()
    var seenFirstExtinf = false
    var uidCounter = 1L

    for (rawLine in lines) {
        val line = rawLine.trim()
        if (line.isEmpty()) continue

        if (!seenFirstExtinf && !line.startsWith("#EXTINF:", ignoreCase = true)) {
            headerLines.add(line)
            continue
        }

        if (line.startsWith("#EXTINF:", ignoreCase = true)) {
            seenFirstExtinf = true
            currentExtinf = line
            extraProps.clear()
        } else if (line.startsWith("#")) {
            if (currentExtinf != null) {
                extraProps.add(line)
            }
        } else {
            if (currentExtinf != null) {
                val commaIdx = currentExtinf.lastIndexOf(',')
                val chName = if (commaIdx >= 0 && commaIdx < currentExtinf.length - 1) {
                    currentExtinf.substring(commaIdx + 1).trim()
                } else {
                    "Bilinmeyen Kanal"
                }
                val grp = extractGroupTitle(currentExtinf)
                entries.add(
                    M3uEntry(
                        uid = uidCounter++,
                        extinfLine = currentExtinf,
                        extraLines = extraProps.toList(),
                        channelName = chName,
                        groupTitle = grp,
                        streamUrl = line
                    )
                )
                currentExtinf = null
                extraProps.clear()
            }
        }
    }

    if (headerLines.none { it.startsWith("#EXTM3U", ignoreCase = true) }) {
        headerLines.add(0, "#EXTM3U")
    }

    return ParsedM3u(headerLines = headerLines, entries = entries)
}

fun serializeM3u(headerLines: List<String>, entries: List<M3uEntry>): String {
    val outSb = StringBuilder()
    val safeHeaders = if (headerLines.none { it.startsWith("#EXTM3U", ignoreCase = true) }) {
        listOf("#EXTM3U") + headerLines
    } else {
        headerLines
    }
    for (h in safeHeaders) {
        outSb.appendLine(h)
    }
    for (entry in entries) {
        val finalExtinf = buildUpdatedExtinfLine(entry.extinfLine, entry.channelName, entry.groupTitle)
        outSb.appendLine(finalExtinf)
        for (extra in entry.extraLines) {
            outSb.appendLine(extra)
        }
        outSb.appendLine(entry.streamUrl)
    }
    return outSb.toString()
}

fun writeM3uToDownloads(context: Context, fileName: String, content: String): Pair<Boolean, String> {
    val contentBytes = content.toByteArray(Charsets.UTF_8)
    return try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "audio/x-mpegurl")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                resolver.openOutputStream(uri)?.use { it.write(contentBytes) }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                Pair(true, "Download/$fileName olarak kaydedildi")
            } else {
                Pair(false, "İndirilenler klasörüne yazılamadı!")
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!dir.exists()) dir.mkdirs()
            val outFile = File(dir, fileName)
            outFile.writeBytes(contentBytes)
            Pair(true, "Download/$fileName olarak kaydedildi")
        }
    } catch (e: Exception) {
        Pair(false, "Kaydetme hatası: ${e.localizedMessage ?: e.javaClass.simpleName}")
    }
}

fun normalizeName(name: String): String {
    return name.uppercase(Locale("tr", "TR"))
        .replace("İ", "I")
        .replace("Ğ", "G")
        .replace("Ü", "U")
        .replace("Ş", "S")
        .replace("Ö", "O")
        .replace("Ç", "C")
        .replace("SPOTS", "SPORTS")
        .replace(Regex("""\([^)]*\)"""), " ")
        .replace(Regex("""\[[^]]*\]"""), " ")
        .replace(Regex("""(8K|4K|UHD|2K|FHD|HD|SD|1080P|720P|480P|360P|50\s*FPS|25\s*FPS|FEED|BACKUP|YEDEK|UYDU|KUTU|TR|TURKEY|TURKIYE|LIVE|DURING|EVENT)"""), " ")
        .replace(Regex("""[^A-Z0-9]"""), "")
        .trim()
}

/**
 * Yayın linkinin içindeki (Worker ?url=... parametresi dahil) gerçek Vavoo yolunu/kimliğini çıkarır.
 * Örn:
 *  - https://vavoo-resolver.../?url=https%3A%2F%2Fvavoo.to%2Fplay%2F123456%2Findex.m3u8 -> play/123456
 *  - https://vavoo.to/play/123456/index.m3u8 -> play/123456
 *  - https://.../BEIN_SPORTS_1.m3u8 -> beinsports1
 */
fun extractStreamIdentityKey(rawUrl: String): String {
    var url = rawUrl.trim()
    if (url.isEmpty()) return ""

    // Cloudflare Worker ?url= parametresi varsa çöz
    val urlParamMatch = Regex("""[?&]url=([^&]+)""", RegexOption.IGNORE_CASE).find(url)
    if (urlParamMatch != null) {
        url = try {
            URLDecoder.decode(urlParamMatch.groupValues[1], "UTF-8")
        } catch (_: Exception) {
            urlParamMatch.groupValues[1]
        }
    }

    val cleanNoQuery = url.substringBefore('?').substringBefore('#').trimEnd('/')

    // Vavoo /play/<id> veya /live2/play/<id> yapısını yakala
    val playMatch = Regex("""/play/([^/]+)""", RegexOption.IGNORE_CASE).find(cleanNoQuery)
    if (playMatch != null) {
        val playId = playMatch.groupValues[1].trim().lowercase(Locale.ROOT)
        if (playId.isNotEmpty() && playId != "index.m3u8") {
            return "play:$playId"
        }
    }

    // Genel dosya/son segment adını yakala (index.m3u8, playlist.m3u8 hariç)
    val lastSeg = cleanNoQuery.substringAfterLast('/')
        .replace(Regex("""\.(m3u8|ts|mp4)$""", RegexOption.IGNORE_CASE), "")
        .trim()
    if (lastSeg.isNotEmpty() &&
        !lastSeg.equals("index", ignoreCase = true) &&
        !lastSeg.equals("playlist", ignoreCase = true) &&
        !lastSeg.equals("manifest", ignoreCase = true)
    ) {
        val normSlug = normalizeName(lastSeg)
        if (normSlug.length >= 4) {
            return "slug:$normSlug"
        }
    }

    return ""
}

/**
 * Önce linkin içindeki kanal kimliğinden/adından eşleştirir (böylece M3U içindeki görünen kanal adı
 * tamamen değiştirilmiş olsa bile doğru kanalı bulur); linkten eşleşme yoksa isimden arar.
 */
fun findBestSourceUrl(
    targetEntry: M3uEntry,
    sourceEntries: List<M3uEntry>,
    usedUrls: Set<String>
): String? {
    // 1. ADIM: Link içindeki Vavoo play ID veya URL slug üzerinden eşleştirme
    val targetUrlKey = extractStreamIdentityKey(targetEntry.streamUrl)
    if (targetUrlKey.isNotEmpty()) {
        sourceEntries.find {
            extractStreamIdentityKey(it.streamUrl) == targetUrlKey && it.streamUrl !in usedUrls
        }?.let { return it.streamUrl }

        sourceEntries.find {
            extractStreamIdentityKey(it.streamUrl) == targetUrlKey
        }?.let { return it.streamUrl }
    }

    // 2. ADIM: Kanal isminden eşleştirme (yedek)
    val targetName = targetEntry.channelName
    val normTarget = normalizeName(targetName)
    if (normTarget.isEmpty()) return null

    sourceEntries.find {
        it.channelName.equals(targetName, ignoreCase = true) && it.streamUrl !in usedUrls
    }?.let { return it.streamUrl }

    sourceEntries.find {
        normalizeName(it.channelName) == normTarget && it.streamUrl !in usedUrls
    }?.let { return it.streamUrl }

    if (normTarget.length >= 5) {
        sourceEntries.find {
            val cand = normalizeName(it.channelName)
            cand.isNotEmpty() &&
                (cand.contains(normTarget) || normTarget.contains(cand)) &&
                it.streamUrl !in usedUrls
        }?.let { return it.streamUrl }
    }

    sourceEntries.find { it.channelName.equals(targetName, ignoreCase = true) }?.let {
        return it.streamUrl
    }

    sourceEntries.find { normalizeName(it.channelName) == normTarget }?.let {
        return it.streamUrl
    }

    if (normTarget.length >= 5) {
        sourceEntries.find {
            val cand = normalizeName(it.channelName)
            cand.isNotEmpty() && (cand.contains(normTarget) || normTarget.contains(cand))
        }?.let {
            return it.streamUrl
        }
    }

    return null
}

fun mergeAndSaveM3u(
    context: Context,
    myListRaw: String,
    vavooListRaw: String
): UpdateReport {
    val myParsed = parseM3uContent(myListRaw)
    val vavooParsed = parseM3uContent(vavooListRaw)

    val outSb = StringBuilder()
    for (h in myParsed.headerLines) {
        outSb.appendLine(h)
    }

    var updatedCount = 0
    val usedUrls = mutableSetOf<String>()
    val updatedNames = mutableListOf<String>()
    val unmatchedNames = mutableListOf<String>()

    for (entry in myParsed.entries) {
        val matchedUrl = findBestSourceUrl(entry, vavooParsed.entries, usedUrls)
        val finalUrl = if (!matchedUrl.isNullOrBlank()) {
            updatedCount++
            usedUrls.add(matchedUrl)
            updatedNames.add(entry.channelName)
            matchedUrl
        } else {
            unmatchedNames.add(entry.channelName)
            entry.streamUrl
        }

        outSb.appendLine(entry.extinfLine)
        for (extra in entry.extraLines) {
            outSb.appendLine(extra)
        }
        outSb.appendLine(finalUrl)
    }

    val mergedText = outSb.toString()
    val timestamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.getDefault()).format(Date())
    val fileName = "guncel_liste_$timestamp.m3u"
    val (_, saveMessage) = writeM3uToDownloads(context, fileName, mergedText)

    return UpdateReport(
        totalTargetCount = myParsed.entries.size,
        updatedCount = updatedCount,
        unchangedCount = unmatchedNames.size,
        savedPathMessage = saveMessage,
        updatedNames = updatedNames,
        unmatchedNames = unmatchedNames,
        mergedRawContent = mergedText
    )
}

@Composable
fun M3uUpdaterScreen() {
    val context = LocalContext.current

    // 0: Link Güncelle, 1: Liste Düzenle
    var mainTab by remember { mutableIntStateOf(0) }

    // --- Link Güncelleme State'leri ---
    var myListName by remember { mutableStateOf<String?>(null) }
    var myListContent by remember { mutableStateOf<String?>(null) }
    var myListCount by remember { mutableIntStateOf(0) }

    var vavooListName by remember { mutableStateOf<String?>(null) }
    var vavooListContent by remember { mutableStateOf<String?>(null) }
    var vavooListCount by remember { mutableIntStateOf(0) }

    var report by remember { mutableStateOf<UpdateReport?>(null) }
    var showUnmatchedTab by remember { mutableStateOf(false) }

    // --- Liste Düzenleyici State'leri ---
    var editorFileName by remember { mutableStateOf<String?>(null) }
    var editorHeaders by remember { mutableStateOf(listOf("#EXTM3U")) }
    var editorEntries by remember { mutableStateOf<List<M3uEntry>>(emptyList()) }
    var searchQuery by remember { mutableStateOf("") }
    var editorSaveBanner by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var editingIndex by remember { mutableStateOf<Int?>(null) }

    fun loadIntoEditor(fileName: String, rawText: String) {
        val parsed = parseM3uContent(rawText)
        editorFileName = fileName
        editorHeaders = parsed.headerLines
        editorEntries = parsed.entries
        searchQuery = ""
        editorSaveBanner = null
        editingIndex = null
    }

    val myListPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let {
            val text = readTextFromUri(context, it)
            val parsed = parseM3uContent(text)
            myListName = getFileNameFromUri(context, it)
            myListContent = text
            myListCount = parsed.entries.size
            report = null
        }
    }

    val vavooListPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let {
            val text = readTextFromUri(context, it)
            val parsed = parseM3uContent(text)
            vavooListName = getFileNameFromUri(context, it)
            vavooListContent = text
            vavooListCount = parsed.entries.size
            report = null
        }
    }

    val editorFilePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let {
            val text = readTextFromUri(context, it)
            val name = getFileNameFromUri(context, it)
            loadIntoEditor(name, text)
        }
    }

    val darkBg = Color(0xFF0B0E17)
    val cardBg = Color(0xFF141926)
    val accentRed = Color(0xFFE50914)
    val brandYellow = Color(0xFFFFD600)
    val accentBlue = Color(0xFF38BDF8)

    Surface(
        color = darkBg,
        modifier = Modifier.fillMaxSize()
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(16.dp)
        ) {
            // Başlık
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "VO45",
                    color = brandYellow,
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 20.sp
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "M3U Link Güncelleyici & Düzenleyici",
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 17.sp
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = if (mainTab == 0) {
                    "Özel listendeki kanalları önce link kimliğinden, bulamazsa kanal adından yakalayarak güncel Vavoo listesinden yeniler."
                } else {
                    "M3U listesi yükleyip kanal sıra numaralarını, isimlerini ve gruplarını düzenleyerek yeni M3U dosyası oluştur."
                },
                color = Color(0xFF94A3B8),
                fontSize = 12.sp
            )

            Spacer(Modifier.height(12.dp))

            // Üst Ana Sekmeler: Link Güncelle | Liste Düzenle
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Surface(
                    onClick = { mainTab = 0 },
                    color = if (mainTab == 0) accentRed else cardBg,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.12f)),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = "Link Güncelle",
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(vertical = 10.dp)
                    )
                }
                Surface(
                    onClick = { mainTab = 1 },
                    color = if (mainTab == 1) brandYellow else cardBg,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.12f)),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = if (editorEntries.isNotEmpty()) {
                            "Liste Düzenle (${editorEntries.size})"
                        } else {
                            "Liste Düzenle"
                        },
                        color = if (mainTab == 1) Color.Black else Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(vertical = 10.dp)
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            if (mainTab == 0) {
                // =============================================================
                // SEKME 1: LİNK GÜNCELLE
                // =============================================================
                Surface(
                    color = cardBg,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.12f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "1. Senin Özel Listen (Hedef)",
                                    color = brandYellow,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = if (myListName != null) {
                                        "$myListName ($myListCount kanal)"
                                    } else {
                                        "Henüz dosya seçilmedi (örn: benimlistem.m3u)"
                                    },
                                    color = if (myListName != null) Color.White else Color(0xFF64748B),
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Spacer(Modifier.width(10.dp))
                            Button(
                                onClick = { myListPicker.launch(arrayOf("*/*")) },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E293B)),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Text("Dosya Seç", color = Color.White, fontSize = 12.sp)
                            }
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))

                Surface(
                    color = cardBg,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.12f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "2. Güncel Vavoo Listesi (Kaynak)",
                                    color = accentBlue,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = if (vavooListName != null) {
                                        "$vavooListName ($vavooListCount kanal)"
                                    } else {
                                        "Henüz dosya seçilmedi (örn: vavoo_tr_....m3u)"
                                    },
                                    color = if (vavooListName != null) Color.White else Color(0xFF64748B),
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Spacer(Modifier.width(10.dp))
                            Button(
                                onClick = { vavooListPicker.launch(arrayOf("*/*")) },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E293B)),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Text("Dosya Seç", color = Color.White, fontSize = 12.sp)
                            }
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))

                val canRun = myListContent != null && vavooListContent != null
                Button(
                    onClick = {
                        val myRaw = myListContent ?: return@Button
                        val vavooRaw = vavooListContent ?: return@Button
                        report = mergeAndSaveM3u(context, myRaw, vavooRaw)
                        showUnmatchedTab = false
                    },
                    enabled = canRun,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = accentRed,
                        disabledContainerColor = Color(0xFF334155)
                    ),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                ) {
                    Text(
                        text = "Linkleri Güncelle ve M3U İndir",
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp
                    )
                }

                report?.let { rep ->
                    Spacer(Modifier.height(14.dp))
                    Surface(
                        color = Color(0xFF14532D),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = rep.savedPathMessage,
                                        color = Color.White,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 13.sp
                                    )
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        text = "Toplam: ${rep.totalTargetCount}  •  Güncellenen: ${rep.updatedCount}  •  Eşleşmeyen: ${rep.unchangedCount}",
                                        color = Color(0xFFBBF7D0),
                                        fontSize = 11.5.sp
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                Button(
                                    onClick = {
                                        loadIntoEditor(
                                            fileName = myListName ?: "guncel_liste.m3u",
                                            rawText = rep.mergedRawContent
                                        )
                                        mainTab = 1
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = brandYellow),
                                    shape = RoundedCornerShape(8.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                                ) {
                                    Text(
                                        text = "Düzenle",
                                        color = Color.Black,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 12.sp
                                    )
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Surface(
                            onClick = { showUnmatchedTab = false },
                            color = if (!showUnmatchedTab) accentBlue else cardBg,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                text = "Güncellenenler (${rep.updatedCount})",
                                color = if (!showUnmatchedTab) Color.Black else Color.White,
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(vertical = 8.dp, horizontal = 10.dp)
                            )
                        }
                        Surface(
                            onClick = { showUnmatchedTab = true },
                            color = if (showUnmatchedTab) brandYellow else cardBg,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                text = "Eşleşmeyenler (${rep.unchangedCount})",
                                color = if (showUnmatchedTab) Color.Black else Color.White,
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(vertical = 8.dp, horizontal = 10.dp)
                            )
                        }
                    }

                    Spacer(Modifier.height(8.dp))

                    val listToShow = if (showUnmatchedTab) rep.unmatchedNames else rep.updatedNames
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        items(listToShow) { chName ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(cardBg, RoundedCornerShape(8.dp))
                                    .padding(horizontal = 12.dp, vertical = 8.dp)
                            ) {
                                Text(
                                    text = if (showUnmatchedTab) "• $chName (Eski link korundu)" else "✓ $chName",
                                    color = if (showUnmatchedTab) Color(0xFFFCA5A5) else Color(0xFF86EFAC),
                                    fontSize = 12.sp
                                )
                            }
                        }
                    }
                }
            } else {
                // =============================================================
                // SEKME 2: LİSTE DÜZENLE (SIRA NO + İSİM + GRUP + OKLAR + M3U İNDİR)
                // =============================================================
                Surface(
                    color = cardBg,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.12f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Düzenlenecek M3U Dosyası",
                                color = brandYellow,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp
                            )
                            Spacer(Modifier.height(3.dp))
                            Text(
                                text = if (editorFileName != null) {
                                    "$editorFileName (${editorEntries.size} kanal)"
                                } else {
                                    "Henüz M3U dosyası seçilmedi"
                                },
                                color = if (editorFileName != null) Color.White else Color(0xFF64748B),
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Button(
                            onClick = { editorFilePicker.launch(arrayOf("*/*")) },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E293B)),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("Dosya Seç", color = Color.White, fontSize = 12.sp)
                        }
                    }
                }

                if (editorEntries.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))

                    // Arama Kutusu
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = {
                            Text("Kanal veya grup ara...", color = Color(0xFF64748B), fontSize = 13.sp)
                        },
                        leadingIcon = {
                            Icon(Icons.Default.Search, contentDescription = null, tint = Color(0xFF94A3B8))
                        },
                        trailingIcon = {
                            if (searchQuery.isNotEmpty()) {
                                IconButton(onClick = { searchQuery = "" }) {
                                    Icon(Icons.Default.Close, contentDescription = "Temizle", tint = Color(0xFF94A3B8))
                                }
                            }
                        },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            focusedContainerColor = cardBg,
                            unfocusedContainerColor = cardBg,
                            focusedBorderColor = accentBlue,
                            unfocusedBorderColor = Color.White.copy(alpha = 0.12f)
                        ),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    )

                    editorSaveBanner?.let { (ok, msg) ->
                        Spacer(Modifier.height(8.dp))
                        Surface(
                            color = if (ok) Color(0xFF14532D) else Color(0xFF7F1D1D),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = msg,
                                color = Color.White,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                            )
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    val filteredIndexed = remember(editorEntries, searchQuery) {
                        val q = searchQuery.trim().lowercase(Locale("tr", "TR"))
                        editorEntries.mapIndexedNotNull { idx, item ->
                            if (q.isEmpty() ||
                                item.channelName.lowercase(Locale("tr", "TR")).contains(q) ||
                                item.groupTitle.lowercase(Locale("tr", "TR")).contains(q)
                            ) {
                                Pair(idx, item)
                            } else {
                                null
                            }
                        }
                    }

                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(7.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        itemsIndexed(filteredIndexed, key = { _, pair -> pair.second.uid }) { _, pair ->
                            val (masterIdx, item) = pair
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(cardBg, RoundedCornerShape(12.dp))
                                    .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(12.dp))
                                    .padding(horizontal = 10.dp, vertical = 8.dp)
                            ) {
                                // Sıra Numarası Rozeti
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier
                                        .width(34.dp)
                                        .background(brandYellow.copy(alpha = 0.14f), RoundedCornerShape(6.dp))
                                        .padding(vertical = 4.dp)
                                ) {
                                    Text(
                                        text = String.format("%02d", masterIdx + 1),
                                        color = brandYellow,
                                        fontWeight = FontWeight.ExtraBold,
                                        fontSize = 12.sp
                                    )
                                }

                                Spacer(Modifier.width(10.dp))

                                // Kanal Adı ve Grup
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.channelName,
                                        color = Color.White,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 13.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (item.groupTitle.isNotBlank()) {
                                        Spacer(Modifier.height(2.dp))
                                        Text(
                                            text = item.groupTitle,
                                            color = accentBlue,
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }

                                // Yukarı Taşı Oku
                                IconButton(
                                    onClick = {
                                        if (masterIdx > 0) {
                                            val m = editorEntries.toMutableList()
                                            val tmp = m[masterIdx]
                                            m[masterIdx] = m[masterIdx - 1]
                                            m[masterIdx - 1] = tmp
                                            editorEntries = m
                                            editorSaveBanner = null
                                        }
                                    },
                                    enabled = masterIdx > 0,
                                    modifier = Modifier.size(30.dp)
                                ) {
                                    Icon(
                                        Icons.Default.KeyboardArrowUp,
                                        contentDescription = "Yukarı",
                                        tint = if (masterIdx > 0) Color.White else Color.DarkGray
                                    )
                                }

                                // Aşağı Taşı Oku
                                IconButton(
                                    onClick = {
                                        if (masterIdx < editorEntries.lastIndex) {
                                            val m = editorEntries.toMutableList()
                                            val tmp = m[masterIdx]
                                            m[masterIdx] = m[masterIdx + 1]
                                            m[masterIdx + 1] = tmp
                                            editorEntries = m
                                            editorSaveBanner = null
                                        }
                                    },
                                    enabled = masterIdx < editorEntries.lastIndex,
                                    modifier = Modifier.size(30.dp)
                                ) {
                                    Icon(
                                        Icons.Default.KeyboardArrowDown,
                                        contentDescription = "Aşağı",
                                        tint = if (masterIdx < editorEntries.lastIndex) Color.White else Color.DarkGray
                                    )
                                }

                                // Düzenle Butonu (Sıra No + İsim + Grup Penceresini Açar)
                                IconButton(
                                    onClick = { editingIndex = masterIdx },
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(
                                        Icons.Default.Edit,
                                        contentDescription = "Düzenle",
                                        tint = brandYellow,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }

                                // Sil Butonu
                                IconButton(
                                    onClick = {
                                        val m = editorEntries.toMutableList()
                                        m.removeAt(masterIdx)
                                        editorEntries = m
                                        editorSaveBanner = null
                                    },
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(
                                        Icons.Default.Delete,
                                        contentDescription = "Sil",
                                        tint = Color(0xFFF87171),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    // Düzenlenmiş M3U Dosyasını İndir Butonu
                    Button(
                        onClick = {
                            val outM3u = serializeM3u(editorHeaders, editorEntries)
                            val timestamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.getDefault()).format(Date())
                            val fileName = "duzenlenmis_liste_$timestamp.m3u"
                            editorSaveBanner = writeM3uToDownloads(context, fileName, outM3u)
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = accentRed),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                    ) {
                        Text(
                            text = "Düzenlenmiş M3U İndir (${editorEntries.size} Kanal)",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp
                        )
                    }
                } else {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    ) {
                        Text(
                            text = "Yukarıdan bir M3U dosyası seçin veya Link Güncelle sekmesinden güncellediğiniz listeyi buraya aktarın.",
                            color = Color(0xFF64748B),
                            fontSize = 13.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 24.dp)
                        )
                    }
                }
            }
        }

        // =====================================================================
        // DÜZENLEME PENCERESİ (SIRA NUMARASI + KANAL ADI + GRUP)
        // =====================================================================
        val targetEditIdx = editingIndex
        if (targetEditIdx != null && targetEditIdx in editorEntries.indices) {
            val targetEntry = editorEntries[targetEditIdx]
            var rankInput by remember(targetEditIdx) { mutableStateOf((targetEditIdx + 1).toString()) }
            var nameInput by remember(targetEditIdx) { mutableStateOf(targetEntry.channelName) }
            var groupInput by remember(targetEditIdx) { mutableStateOf(targetEntry.groupTitle) }

            Dialog(onDismissRequest = { editingIndex = null }) {
                Surface(
                    color = darkBg,
                    shape = RoundedCornerShape(18.dp),
                    border = BorderStroke(1.5.dp, Color.White.copy(alpha = 0.16f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(18.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Kanalı Düzenle",
                                color = brandYellow,
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 16.sp
                            )
                            IconButton(
                                onClick = { editingIndex = null },
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(Icons.Default.Close, contentDescription = "Kapat", tint = Color.LightGray)
                            }
                        }

                        Spacer(Modifier.height(12.dp))

                        // Sıra Numarası Kutusu
                        Text(
                            text = "Sıra Numarası (1 - ${editorEntries.size})",
                            color = Color(0xFF94A3B8),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(Modifier.height(4.dp))
                        OutlinedTextField(
                            value = rankInput,
                            onValueChange = { raw ->
                                rankInput = raw.filter { it.isDigit() }
                            },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedTextColor = brandYellow,
                                unfocusedTextColor = brandYellow,
                                focusedContainerColor = cardBg,
                                unfocusedContainerColor = cardBg,
                                focusedBorderColor = brandYellow,
                                unfocusedBorderColor = Color.White.copy(alpha = 0.15f)
                            ),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        )

                        Spacer(Modifier.height(12.dp))

                        // Kanal Adı Kutusu
                        Text(
                            text = "Kanal Adı",
                            color = Color(0xFF94A3B8),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(Modifier.height(4.dp))
                        OutlinedTextField(
                            value = nameInput,
                            onValueChange = { nameInput = it },
                            singleLine = true,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedTextColor = Color.White,
                                unfocusedTextColor = Color.White,
                                focusedContainerColor = cardBg,
                                unfocusedContainerColor = cardBg,
                                focusedBorderColor = accentBlue,
                                unfocusedBorderColor = Color.White.copy(alpha = 0.15f)
                            ),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        )

                        Spacer(Modifier.height(12.dp))

                        // Grup / Kategori Kutusu
                        Text(
                            text = "Grup / Kategori",
                            color = Color(0xFF94A3B8),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(Modifier.height(4.dp))
                        OutlinedTextField(
                            value = groupInput,
                            onValueChange = { groupInput = it },
                            singleLine = true,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedTextColor = Color.White,
                                unfocusedTextColor = Color.White,
                                focusedContainerColor = cardBg,
                                unfocusedContainerColor = cardBg,
                                focusedBorderColor = accentBlue,
                                unfocusedBorderColor = Color.White.copy(alpha = 0.15f)
                            ),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        )

                        Spacer(Modifier.height(18.dp))

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            OutlinedButton(
                                onClick = { editingIndex = null },
                                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.25f)),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("İptal", color = Color.LightGray, fontSize = 13.sp)
                            }
                            Button(
                                onClick = {
                                    val cleanName = nameInput.trim().ifEmpty { targetEntry.channelName }
                                    val cleanGroup = groupInput.trim()
                                    val desiredRank = rankInput.toIntOrNull() ?: (targetEditIdx + 1)
                                    val targetZeroIdx = (desiredRank - 1).coerceIn(0, editorEntries.lastIndex)

                                    val updatedEntry = targetEntry.copy(
                                        channelName = cleanName,
                                        groupTitle = cleanGroup
                                    )
                                    val mutable = editorEntries.toMutableList()
                                    mutable.removeAt(targetEditIdx)
                                    mutable.add(targetZeroIdx, updatedEntry)
                                    editorEntries = mutable
                                    editorSaveBanner = null
                                    editingIndex = null
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = accentRed),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Kaydet", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}
