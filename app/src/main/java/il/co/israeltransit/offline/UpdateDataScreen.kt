package il.co.israeltransit.offline

import android.content.ActivityNotFoundException
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import il.co.israeltransit.offline.database.TransitDatabase
import il.co.israeltransit.offline.database.TransitStorage
import il.co.israeltransit.offline.database.TransitStorageMigration
import il.co.israeltransit.offline.maps.OfflineMapStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val TRANSIT_DATA_URL =
    "https://github.com/motib4691/israel-offline-transit/releases/download/transit-data/israel-transit.sqlite.gz"

private const val OFFLINE_MAP_URL =
    "https://github.com/motib4691/israel-offline-transit/releases/download/offline-map/israel-map-pack.zip"

private fun formatDiskSize(bytes: Long): String {
    if (bytes <= 0L) return "0 MB"
    val gb = bytes / (1024.0 * 1024.0 * 1024.0)
    return if (gb >= 1.0) {
        String.format(Locale.getDefault(), "%.2f GB", gb)
    } else {
        val mb = bytes / (1024.0 * 1024.0)
        String.format(Locale.getDefault(), "%.1f MB", mb)
    }
}

@Composable
private fun StatMiniTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.08f)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = value,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                softWrap = false
            )
            Text(
                text = label,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1
            )
        }
    }
}

@Composable
fun UpdateDataScreen(
    onBack: () -> Unit,
    incomingImportUri: Uri? = null,
    incomingImportName: String? = null,
    onClearIncomingImport: () -> Unit = {}
) {
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current
    val database = remember(context) { TransitDatabase(context) }
    val mapStorage = remember(context) { OfflineMapStorage(context) }
    val storage = remember(context) { TransitStorage(context) }
    val migration = remember(context) { TransitStorageMigration(context) }
    val scope = rememberCoroutineScope()
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    var busy by remember { mutableStateOf(false) }
    var progressPercent by remember { mutableIntStateOf(-1) }
    var statusMessage by remember { mutableStateOf("בחר פעולה לייבוא או עדכון הנתונים.") }
    var refreshVersion by remember { mutableIntStateOf(0) }

    var showInfoDialog by remember { mutableStateOf(false) }
    var showOnlineImportDialog by remember { mutableStateOf(false) }
    var onlineSelectTransit by remember { mutableStateOf(true) }
    var onlineSelectMap by remember { mutableStateOf(false) }

    val locations = remember(refreshVersion) { storage.availableLocations() }
    val selectedLocationId = remember(refreshVersion) {
        storage.getConfiguredLocationId() ?: storage.availableLocations().firstOrNull { !it.removable }?.id
    }
    val databaseAvailable = remember(refreshVersion) { database.isDatabaseAvailable() }
    val mapAvailable = remember(refreshVersion) { mapStorage.isMapAvailable() }
    val addressesAvailable = remember(refreshVersion) { mapStorage.isAddressesAvailable() }
    val walkingGraphAvailable = remember(refreshVersion) { mapStorage.isWalkingGraphAvailable() }
    val lastUpdate = remember(refreshVersion) { database.getLastUpdateDate() }
    val dateFormatter = remember { SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault()) }
    val numberFormatter = remember { NumberFormat.getIntegerInstance(Locale.getDefault()) }

    var dbStats by remember { mutableStateOf<TransitDatabase.DatabaseStats?>(null) }
    var mapPackSizeBytes by remember { mutableLongStateOf(0L) }

    LaunchedEffect(refreshVersion) {
        val (loadedStats, loadedMapBytes) = withContext(Dispatchers.IO) {
            database.getDatabaseStats() to mapStorage.getInstalledPackSizeBytes()
        }
        dbStats = loadedStats
        mapPackSizeBytes = loadedMapBytes
    }

    fun postProgress(pct: Int, msg: String) {
        mainHandler.post {
            progressPercent = pct
            statusMessage = msg
        }
    }

    // טיפול אוטומטי בקובץ שנפתח מהסייר החיצוני ("פתח באמצעות")
    LaunchedEffect(incomingImportUri) {
        val uri = incomingImportUri ?: return@LaunchedEffect
        val displayName = incomingImportName
        onClearIncomingImport()
        if (busy) return@LaunchedEffect

        busy = true
        progressPercent = 0
        statusMessage = "בודק את הקובץ שנפתח (${displayName ?: "קובץ חיצוני"})..."

        val resultMsg = withContext(Dispatchers.IO) {
            when {
                database.isCompatibleTransitUri(uri, displayName) -> {
                    database.importDatabase(uri) { pct, msg -> postProgress(pct, msg) }.message
                }
                mapStorage.isCompatibleMapUri(uri, displayName) -> {
                    mapStorage.importArchive(uri) { pct, msg -> postProgress(pct, msg) }.message
                }
                else -> {
                    "הקובץ שנבחר (${displayName ?: "לא מזוהה"}) אינו תואם למאגר התחבורה או לחבילת המפה של האפליקציה."
                }
            }
        }

        busy = false
        progressPercent = -1
        statusMessage = resultMsg
        refreshVersion++
    }

    val transitFilePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !busy) {
            scope.launch {
                busy = true
                progressPercent = 0
                statusMessage = "מתבצע ייבוא של מאגר התחבורה..."
                val result = withContext(Dispatchers.IO) {
                    database.importDatabase(uri) { pct, msg -> postProgress(pct, msg) }
                }
                busy = false
                progressPercent = -1
                statusMessage = result.message
                refreshVersion++
            }
        }
    }

    val mapFilePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !busy) {
            scope.launch {
                busy = true
                progressPercent = 0
                statusMessage = "מתבצעים פריסה ואימות של חבילת המפה הלא-מקוונת..."
                val result = withContext(Dispatchers.IO) {
                    mapStorage.importArchive(uri) { pct, msg -> postProgress(pct, msg) }
                }
                busy = false
                progressPercent = -1
                statusMessage = result.message
                refreshVersion++
            }
        }
    }

    fun launchFilePickerSafely(pickerLaunch: () -> Unit) {
        try {
            pickerLaunch()
        } catch (_: ActivityNotFoundException) {
            statusMessage = "במכשיר זה חסום סייר הקבצים המובנה של אנדרואיד. ניתן לפתוח את קובץ הנתונים דרך סייר הקבצים הרגיל באמצעות האפשרות 'פתח באמצעות' ולבחור באפליקציה זו, או להשתמש בייבוא המקוון."
        } catch (e: Exception) {
            statusMessage = "לא ניתן לפתוח את בורר הקבצים: ${e.message ?: "שגיאה לא ידועה"}"
        }
    }

    // דיאלוג הסברים וקישורים להורדה ידנית (הועבר ממסך ההגדרות)
    if (showInfoDialog) {
        AlertDialog(
            onDismissRequest = { showInfoDialog = false },
            title = {
                Text(
                    text = stringResource(R.string.ui_8f6762),
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
            },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 430.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "האפליקציה פועלת במצב אופליין מלא על סמך קבצי נתונים המותקנים במכשיר. ניתן לעדכן ישירות מהכפתור המקוון במסך זה או להוריד ולהתקין ידנית:",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Text(
                        text = stringResource(R.string.ui_893caa),
                        fontWeight = FontWeight.Medium,
                        fontSize = 13.sp
                    )

                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.08f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.ui_dd18d3),
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                text = stringResource(R.string.ui_5b9ba8),
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                text = "במכשירים ללא סייר מסמכים מובנה, ניתן ללחוץ על הקובץ בסייר קבצים רגיל ולבחור 'פתח באמצעות' ← IsraelOfflineTransit.",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }

                    Text(
                        text = stringResource(R.string.ui_429116),
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp
                    )

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.ui_ce9d3b),
                                fontWeight = FontWeight.Bold,
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                text = TRANSIT_DATA_URL,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.outline
                            )
                            FilledTonalButton(
                                onClick = {
                                    clipboardManager.setText(AnnotatedString(TRANSIT_DATA_URL))
                                    Toast.makeText(context, "קישור נתוני התחבורה הועתק ללוח", Toast.LENGTH_SHORT).show()
                                },
                                shape = RoundedCornerShape(20.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(stringResource(R.string.ui_ec3aca), fontSize = 12.sp)
                            }
                        }
                    }

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.ui_4a3cf2),
                                fontWeight = FontWeight.Bold,
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                text = OFFLINE_MAP_URL,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.outline
                            )
                            FilledTonalButton(
                                onClick = {
                                    clipboardManager.setText(AnnotatedString(OFFLINE_MAP_URL))
                                    Toast.makeText(context, "קישור חבילת המפה הועתק ללוח", Toast.LENGTH_SHORT).show()
                                },
                                shape = RoundedCornerShape(20.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(stringResource(R.string.ui_ec3aca), fontSize = 12.sp)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showInfoDialog = false }) {
                    Text(stringResource(R.string.ui_39d88b))
                }
            }
        )
    }

    // דיאלוג ייבוא חד פעמי במצב מקוון ישירות מגיטהאב
    if (showOnlineImportDialog) {
        AlertDialog(
            onDismissRequest = { showOnlineImportDialog = false },
            title = {
                Text(
                    text = "ייבוא נתונים חד פעמי במצב מקוון",
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "בחר אילו קבצים לייבא כעת ישירות מ־GitHub. הפריסה וההתקנה מתבצעות ישירות מבלי לשמור קבצי התקנה במכשיר:",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = onlineSelectTransit,
                            onCheckedChange = { onlineSelectTransit = it }
                        )
                        Column {
                            Text("מאגר תחבורה ולוחות זמנים", fontWeight = FontWeight.Bold, fontSize = 13.5.sp)
                            Text("לוחות זמנים, קווים ותחנות (israel-transit)", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.outline)
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = onlineSelectMap,
                            onCheckedChange = { onlineSelectMap = it }
                        )
                        Column {
                            Text("חבילת מפה, כתובות והליכה", fontWeight = FontWeight.Bold, fontSize = 13.5.sp)
                            Text("קובץ גדול — מומלץ בחיבור Wi-Fi", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.outline)
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = (onlineSelectTransit || onlineSelectMap) && !busy,
                    shape = RoundedCornerShape(20.dp),
                    onClick = {
                        val doTransit = onlineSelectTransit
                        val doMap = onlineSelectMap
                        showOnlineImportDialog = false
                        scope.launch {
                            busy = true
                            progressPercent = 0
                            val messages = mutableListOf<String>()

                            if (doTransit) {
                                statusMessage = "מתחיל ייבוא מקוון של מאגר התחבורה..."
                                val res = withContext(Dispatchers.IO) {
                                    database.importDatabaseFromUrl(TRANSIT_DATA_URL) { pct, msg ->
                                        postProgress(pct, msg)
                                    }
                                }
                                messages.add(res.message)
                                refreshVersion++
                            }

                            if (doMap) {
                                progressPercent = 0
                                statusMessage = "מתחיל ייבוא מקוון של חבילת המפה..."
                                val res = withContext(Dispatchers.IO) {
                                    mapStorage.importArchiveFromUrl(OFFLINE_MAP_URL) { pct, msg ->
                                        postProgress(pct, msg)
                                    }
                                }
                                messages.add(res.message)
                                refreshVersion++
                            }

                            busy = false
                            progressPercent = -1
                            statusMessage = messages.joinToString("\n")
                        }
                    }
                ) {
                    Text("התחל ייבוא")
                }
            },
            dismissButton = {
                TextButton(onClick = { showOnlineImportDialog = false }) {
                    Text("ביטול")
                }
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.ui_78ffc2),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )
            OutlinedButton(
                onClick = onBack,
                shape = RoundedCornerShape(20.dp)
            ) {
                Text(stringResource(R.string.ui_55a91f))
            }
        }

        // שורת כפתורים מהירה: ייבוא מקוון מגיטהאב + מידע והוראות
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = { showOnlineImportDialog = true },
                enabled = !busy,
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.weight(1.35f),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)
            ) {
                Text(
                    text = "🌐 ייבוא חד פעמי במצב מקוון",
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            OutlinedButton(
                onClick = { showInfoDialog = true },
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.weight(0.75f),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp)
            ) {
                Text(
                    text = "ℹ️ מידע וקישורים",
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        // כרטיס מאגר תחבורה GTFS + סטטיסטיקות קומפקטיות + משקל
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)),
            elevation = CardDefaults.cardElevation(2.dp)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(stringResource(R.string.ui_5d9aa0), fontWeight = FontWeight.Bold)
                    if (databaseAvailable && dbStats != null) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant
                        ) {
                            Text(
                                text = formatDiskSize(dbStats!!.sizeBytes),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                            )
                        }
                    }
                }

                if (databaseAvailable) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(stringResource(R.string.ui_f2a626), color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        Text(stringResource(R.string.ui_a36186, dateFormatter.format(Date(lastUpdate))), style = MaterialTheme.typography.bodySmall)
                    }

                    dbStats?.let { stats ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            StatMiniTile(
                                label = "תחנות",
                                value = numberFormatter.format(stats.stopCount),
                                modifier = Modifier.weight(1f)
                            )
                            StatMiniTile(
                                label = "קווים",
                                value = numberFormatter.format(stats.routeCount),
                                modifier = Modifier.weight(1f)
                            )
                            StatMiniTile(
                                label = "נסיעות",
                                value = numberFormatter.format(stats.tripCount),
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                } else {
                    Text(stringResource(R.string.ui_a22858), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }

                FilledTonalButton(
                    onClick = { launchFilePickerSafely { transitFilePicker.launch(arrayOf("*/*")) } },
                    enabled = !busy,
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(R.string.ui_ef9a63))
                }
            }
        }

        // כרטיס חבילת מפה וניווט (PMTiles + רחובות + הליכה) + משקל בדיסק
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)),
            elevation = CardDefaults.cardElevation(2.dp)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(stringResource(R.string.ui_25d00a), fontWeight = FontWeight.Bold)
                    if (mapPackSizeBytes > 0L) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant
                        ) {
                            Text(
                                text = formatDiskSize(mapPackSizeBytes),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                            )
                        }
                    }
                }

                if (mapAvailable) {
                    Text(stringResource(R.string.ui_581f3d), color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    if (addressesAvailable && walkingGraphAvailable) {
                        Text(
                            text = stringResource(R.string.ui_ee2191),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        Text(
                            text = stringResource(R.string.ui_7fa78f),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.outline
                        )
                    }
                } else {
                    Text(stringResource(R.string.ui_e91a4e), style = MaterialTheme.typography.bodySmall)
                }

                FilledTonalButton(
                    onClick = { launchFilePickerSafely { mapFilePicker.launch(arrayOf("*/*")) } },
                    enabled = !busy,
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(R.string.ui_a8b1b4))
                }
            }
        }

        // כרטיס בחירת אחסון
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)),
            elevation = CardDefaults.cardElevation(2.dp)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.ui_7b8b71), fontWeight = FontWeight.Bold)
                locations.forEach { loc ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = selectedLocationId == loc.id,
                            onClick = {
                                if (!busy && selectedLocationId != loc.id) {
                                    scope.launch {
                                        busy = true
                                        progressPercent = 0
                                        if (databaseAvailable || mapAvailable || addressesAvailable || walkingGraphAvailable) {
                                            val result = withContext(Dispatchers.IO) {
                                                migration.moveTo(loc.id) { pct, msg -> postProgress(pct, msg) }
                                            }
                                            statusMessage = result.message
                                        } else {
                                            val success = storage.selectLocation(loc.id)
                                            statusMessage = if (success) {
                                                "מיקום האחסון הוגדר ל: ${loc.label}. הקבצים שייובאו יישמרו כאן."
                                            } else {
                                                "לא ניתן היה להגדיר את מיקום האחסון שנבחר."
                                            }
                                        }
                                        busy = false
                                        progressPercent = -1
                                        refreshVersion++
                                    }
                                }
                            }
                        )
                        Column(modifier = Modifier.padding(start = 6.dp)) {
                            Text(loc.label, fontSize = 14.sp)
                            Text(
                                text = "מקום פנוי: ${formatDiskSize(loc.availableBytes)}",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.outline
                            )
                        }
                    }
                }
            }
        }

        // צג התקדמות ייבוא, העברה ועדכון עם אחוזים בזמן אמת
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(
                containerColor = if (busy) MaterialTheme.colorScheme.primary.copy(alpha = 0.08f)
                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
            ),
            border = BorderStroke(
                1.dp,
                if (busy) MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
                else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
            )
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (busy) stringResource(R.string.ui_3b48c7) else stringResource(R.string.ui_1976b5),
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                        color = if (busy) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                    )
                    if (busy) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (progressPercent in 0..100) {
                                Text(
                                    text = "$progressPercent%",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp
                            )
                        }
                    }
                }

                if (busy) {
                    if (progressPercent in 0..100) {
                        LinearProgressIndicator(
                            progress = { progressPercent / 100f },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(7.dp),
                            color = MaterialTheme.colorScheme.primary,
                            trackColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.2f)
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(7.dp),
                            color = MaterialTheme.colorScheme.primary,
                            trackColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.2f)
                        )
                    }
                }

                Text(
                    text = statusMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
