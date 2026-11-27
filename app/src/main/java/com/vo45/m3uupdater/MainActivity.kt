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
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class M3uEntry(
    val extinfLine: String,
    val extraLines: List<String>,
    val channelName: String,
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
    val unmatchedNames: List<String>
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

fun parseM3uContent(raw: String): ParsedM3u {
    val lines = raw.replace("\r\n", "\n").replace("\r", "\n").split("\n")
    val headerLines = mutableListOf<String>()
    val entries = mutableListOf<M3uEntry>()

    var currentExtinf: String? = null
    val extraProps = mutableListOf<String>()
    var seenFirstExtinf = false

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
                entries.add(
                    M3uEntry(
                        extinfLine = currentExtinf,
                        extraLines = extraProps.toList(),
                        channelName = chName,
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

/**
 * Kanal adlarındaki (720P), HD, FHD, 4K, [TR], 50 FPS vb. etiketleri temizleyip
 * iki liste arasında birebir eşleşme anahtarı üretir.
 */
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
        .replace(Regex("""\b(8K|4K|UHD|2K|FHD|HD|SD|1080P|720P|480P|360P|50\s*FPS|25\s*FPS|FEED|BACKUP|YEDEK|UYDU|KUTU|TR|TURKEY|TURKIYE|LIVE|DURING|EVENT)\b"""), " ")
        .replace(Regex("""[^A-Z0-9]"""), "")
        .trim()
}

/**
 * Çift kanallarda aynı streamUrl'nin tekrar atanmasını önlemek için
 * usedUrls kümesinde olmayan ilk uygun linki seçer; alternatif kalmadıysa ilk eşleşeni döner.
 */
fun findBestSourceUrl(
    targetName: String,
    sourceEntries: List<M3uEntry>,
    usedUrls: Set<String>
): String? {
    val normTarget = normalizeName(targetName)
    if (normTarget.isEmpty()) return null

    // 1. Kullanılmamış birebir aynı ham isim eşleşmesi
    sourceEntries.find {
        it.channelName.equals(targetName, ignoreCase = true) && it.streamUrl !in usedUrls
    }?.let { return it.streamUrl }

    // 2. Kullanılmamış temizlenmiş tam isim eşleşmesi (ör. BEINSPORTS1 == BEINSPORTS1)
    sourceEntries.find {
        normalizeName(it.channelName) == normTarget && it.streamUrl !in usedUrls
    }?.let { return it.streamUrl }

    // 3. Kullanılmamış kapsama eşleşmesi (en az 5 karakterlik isimlerde)
    if (normTarget.length >= 5) {
        sourceEntries.find {
            val cand = normalizeName(it.channelName)
            cand.isNotEmpty() &&
                (cand.contains(normTarget) || normTarget.contains(cand)) &&
                it.streamUrl !in usedUrls
        }?.let { return it.streamUrl }
    }

    // 4. Kaynakta başka alternatif kalmadıysa ilk eşleşen linki döndür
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
        val matchedUrl = findBestSourceUrl(entry.channelName, vavooParsed.entries, usedUrls)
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

    val timestamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.getDefault()).format(Date())
    val fileName = "guncel_liste_$timestamp.m3u"
    val contentBytes = outSb.toString().toByteArray(Charsets.UTF_8)

    val saveMessage = try {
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
                "Download/$fileName olarak kaydedildi"
            } else {
                "İndirilenler klasörüne yazılamadı!"
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!dir.exists()) dir.mkdirs()
            val outFile = File(dir, fileName)
            outFile.writeBytes(contentBytes)
            "Download/$fileName olarak kaydedildi"
        }
    } catch (e: Exception) {
        "Kaydetme hatası: ${e.localizedMessage ?: e.javaClass.simpleName}"
    }

    return UpdateReport(
        totalTargetCount = myParsed.entries.size,
        updatedCount = updatedCount,
        unchangedCount = unmatchedNames.size,
        savedPathMessage = saveMessage,
        updatedNames = updatedNames,
        unmatchedNames = unmatchedNames
    )
}

@Composable
fun M3uUpdaterScreen() {
    val context = LocalContext.current

    var myListName by remember { mutableStateOf<String?>(null) }
    var myListContent by remember { mutableStateOf<String?>(null) }
    var myListCount by remember { mutableIntStateOf(0) }

    var vavooListName by remember { mutableStateOf<String?>(null) }
    var vavooListContent by remember { mutableStateOf<String?>(null) }
    var vavooListCount by remember { mutableIntStateOf(0) }

    var report by remember { mutableStateOf<UpdateReport?>(null) }
    var showUnmatchedTab by remember { mutableStateOf(false) }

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
                    text = "M3U Link Güncelleyici",
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 18.sp
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = "Özel listendeki kanalların sırasını ve gruplarını bozmadan yalnızca yayın linklerini güncel Vavoo listesinden yeniler.",
                color = Color(0xFF94A3B8),
                fontSize = 12.sp
            )

            Spacer(Modifier.height(16.dp))

            // 1. Kart: Benim Listem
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

            // 2. Kart: Güncel Vavoo Listesi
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

            // Güncelle ve Download Klasörüne İndir Butonu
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

            // Sonuç Raporu
            report?.let { rep ->
                Spacer(Modifier.height(14.dp))
                Surface(
                    color = Color(0xFF14532D),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            text = rep.savedPathMessage,
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "Toplam: ${rep.totalTargetCount}  •  Güncellenen: ${rep.updatedCount}  •  Eşleşmeyen (Eski Link): ${rep.unchangedCount}",
                            color = Color(0xFFBBF7D0),
                            fontSize = 12.sp
                        )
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
        }
    }
}
