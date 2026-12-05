package il.co.israeltransit.offline

import android.content.ActivityNotFoundException
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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

private object UpdateDataCoordinator {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    var busy by mutableStateOf(false)
        private set
    var progressPercent by mutableIntStateOf(-1)
        private set
    var statusMessage by mutableStateOf("בחר פעולה לייבוא או עדכון הנתונים.")
        private set
    var refreshVersion by mutableIntStateOf(0)
        private set

    private fun postProgress(pct: Int, msg: String) {
        mainHandler.post {
            progressPercent = pct
            statusMessage = msg
        }
    }

    fun startIncomingImport(
        appContext: Context,
        uri: Uri,
        displayName: String?
    ) {
        if (busy) {
            Toast.makeText(
                appContext,
                "כבר מתבצע ייבוא נתונים ברקע. יש להמתין לסיומו.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        busy = true
        progressPercent = 0
        statusMessage = "בודק את הקובץ שנפתח (${displayName ?: "קובץ חיצוני"})..."

        val database = TransitDatabase(appContext)
        val mapStorage = OfflineMapStorage(appContext)

        scope.launch {
            val resultMsg = try {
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
            } catch (e: Exception) {
                "הייבוא נכשל: ${e.message ?: "שגיאה לא ידועה"}"
            }

            withContext(Dispatchers.Main) {
                busy = false
                progressPercent = -1
                statusMessage = resultMsg
                refreshVersion++
            }
        }
    }

    fun startTransitFileImport(appContext: Context, uri: Uri) {
        if (busy) return
        busy = true
        progressPercent = 0
        statusMessage = "מתבצע ייבוא של מאגר התחבורה..."

        val database = TransitDatabase(appContext)
        scope.launch {
            val result = database.importDatabase(uri) { pct, msg -> postProgress(pct, msg) }
            withContext(Dispatchers.Main) {
                busy = false
                progressPercent = -1
                statusMessage = result.message
                refreshVersion++
            }
        }
    }

    fun startMapFileImport(appContext: Context, uri: Uri) {
        if (busy) return
        busy = true
        progressPercent = 0
        statusMessage = "מתבצעים פריסה ואימות של חבילת המפה הלא-מקוונת..."

        val mapStorage = OfflineMapStorage(appContext)
        scope.launch {
            val result = mapStorage.importArchive(uri) { pct, msg -> postProgress(pct, msg) }
            withContext(Dispatchers.Main) {
                busy = false
                progressPercent = -1
                statusMessage = result.message
                refreshVersion++
            }
        }
    }

    fun startOnlineImport(
        appContext: Context,
        doTransit: Boolean,
        doMap: Boolean
    ) {
        if (busy || (!doTransit && !doMap)) return
        busy = true
        progressPercent = 0
        statusMessage = if (doTransit) {
            "מתחיל ייבוא מקוון של מאגר התחבורה..."
        } else {
            "מתחיל ייבוא מקוון של חבילת המפה..."
        }

        val database = TransitDatabase(appContext)
        val mapStorage = OfflineMapStorage(appContext)

        scope.launch {
            val messages = mutableListOf<String>()
            if (doTransit) {
                postProgress(0, "מתחיל ייבוא מקוון של מאגר התחבורה...")
                val res = database.importDatabaseFromUrl(TRANSIT_DATA_URL) { pct, msg ->
                    postProgress(pct, msg)
                }
                messages.add(res.message)
                withContext(Dispatchers.Main) { refreshVersion++ }
            }

            if (doMap) {
                postProgress(0, "מתחיל ייבוא מקוון של חבילת המפה...")
                val res = mapStorage.importArchiveFromUrl(OFFLINE_MAP_URL) { pct, msg ->
                    postProgress(pct, msg)
                }
                messages.add(res.message)
                withContext(Dispatchers.Main) { refreshVersion++ }
            }

            withContext(Dispatchers.Main) {
                busy = false
                progressPercent = -1
                statusMessage = messages.joinToString("\n")
            }
        }
    }

    fun startStorageSelectionOrMigration(
        appContext: Context,
        locationId: String,
        locationLabel: String,
        needsMigration: Boolean
    ) {
        if (busy) return
        val storage = TransitStorage(appContext)
        if (!needsMigration) {
            val success = storage.selectLocation(locationId)
            statusMessage = if (success) {
                "מיקום האחסון הוגדר ל: $locationLabel. הקבצים שייובאו יישמרו כאן."
            } else {
                "לא ניתן היה להגדיר את מיקום האחסון שנבחר."
            }
            refreshVersion++
            return
        }

        busy = true
        progressPercent = 0
        statusMessage = "מתחיל העברת קבצים אל $locationLabel..."
        val migration = TransitStorageMigration(appContext)

        scope.launch {
            val result = migration.moveTo(locationId) { pct, msg -> postProgress(pct, msg) }
            withContext(Dispatchers.Main) {
                busy = false
                progressPercent = -1
                statusMessage = result.message
                refreshVersion++
            }
        }
    }

    fun setStatusNotice(message: String) {
        if (!busy) {
            statusMessage = message
        }
    }
}

@Composable
private fun HomeIconGraphic(
    tint: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(20.dp)) {
        val w = size.width
        val h = size.height
        val strokeWidth = (w * 0.10f).coerceAtLeast(2f)

        val roofPath = Path().apply {
            moveTo(w * 0.12f, h * 0.48f)
            lineTo(w * 0.50f, h * 0.14f)
            lineTo(w * 0.88f, h * 0.48f)
        }
        drawPath(
            path = roofPath,
            color = tint,
            style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )

        val bodyPath = Path().apply {
            moveTo(w * 0.24f, h * 0.44f)
            lineTo(w * 0.24f, h * 0.86f)
            lineTo(w * 0.43f, h * 0.86f)
            lineTo(w * 0.43f, h * 0.60f)
            lineTo(w * 0.57f, h * 0.60f)
            lineTo(w * 0.57f, h * 0.86f)
            lineTo(w * 0.76f, h * 0.86f)
            lineTo(w * 0.76f, h * 0.44f)
        }
        drawPath(
            path = bodyPath,
            color = tint,
            style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }
}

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
    val appContext = context.applicationContext
    val clipboardManager = LocalClipboardManager.current
    val database = remember(appContext) { TransitDatabase(appContext) }
    val mapStorage = remember(appContext) { OfflineMapStorage(appContext) }
    val storage = remember(appContext) { TransitStorage(appContext) }

    val busy = UpdateDataCoordinator.busy
    val progressPercent = UpdateDataCoordinator.progressPercent
    val statusMessage = UpdateDataCoordinator.statusMessage
    val refreshVersion = UpdateDataCoordinator.refreshVersion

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

    // טיפול בטוח בקובץ שנפתח מהסייר החיצוני ("פתח באמצעות")
    LaunchedEffect(incomingImportUri) {
        val uri = incomingImportUri ?: return@LaunchedEffect
        val displayName = incomingImportName
        onClearIncomingImport()
        UpdateDataCoordinator.startIncomingImport(appContext, uri, displayName)
    }

    val transitFilePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !busy) {
            UpdateDataCoordinator.startTransitFileImport(appContext, uri)
        }
    }

    val mapFilePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !busy) {
            UpdateDataCoordinator.startMapFileImport(appContext, uri)
        }
    }

    fun launchFilePickerSafely(pickerLaunch: () -> Unit) {
        try {
            pickerLaunch()
        } catch (_: ActivityNotFoundException) {
            UpdateDataCoordinator.setStatusNotice(
                "במכשיר זה חסום סייר הקבצים המובנה של אנדרואיד. ניתן לפתוח את קובץ הנתונים דרך סייר הקבצים הרגיל באמצעות האפשרות 'פתח באמצעות' ולבחור באפליקציה זו, או להשתמש בייבוא המקוון."
            )
        } catch (e: Exception) {
            UpdateDataCoordinator.setStatusNotice(
                "לא ניתן לפתוח את בורר הקבצים: ${e.message ?: "שגיאה לא ידועה"}"
            )
        }
    }

    // דיאלוג הסברים וקישורים להורדה ידנית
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

                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.08f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "הוראות למכשירים ללא חיבור אינטרנט: העתיקו את הקישורים מכאן והדביקו בדפדפן במחשב המחובר לאינטרנט. לאחר ההורדה, העבירו את הקבצים למכשיר ויבאו אותם לתוך האפליקציה. בסיום הייבוא ניתן למחוק את הקבצים שהורדתם כדי לפנות מקום בזיכרון. הקישורים מורידים תמיד את קבצי הנתונים המעודכנים ביותר.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(10.dp)
                        )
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
                        UpdateDataCoordinator.startOnlineImport(appContext, doTransit, doMap)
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
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f)
            )
            OutlinedIconButton(
                onClick = onBack,
                modifier = Modifier.size(42.dp),
                shape = CircleShape,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                HomeIconGraphic(tint = MaterialTheme.colorScheme.primary)
            }
        }

        // כפתור מידע וקישורים ברוחב מלא למעלה
        OutlinedButton(
            onClick = { showInfoDialog = true },
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
        ) {
            Text(
                text = "ℹ️ מידע וקישורים",
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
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
                Text(stringResource(R.string.ui_5d9aa0), fontWeight = FontWeight.Bold)

                if (databaseAvailable) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.ui_f2a626),
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp
                        )
                        if (dbStats != null) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant
                            ) {
                                Text(
                                    text = formatDiskSize(dbStats!!.sizeBytes),
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                        }
                    }

                    Text(
                        text = stringResource(R.string.ui_a36186, dateFormatter.format(Date(lastUpdate))),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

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
                Text(stringResource(R.string.ui_25d00a), fontWeight = FontWeight.Bold)

                if (mapAvailable) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.ui_581f3d),
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            modifier = Modifier.weight(1f)
                        )
                        if (mapPackSizeBytes > 0L) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant
                            ) {
                                Text(
                                    text = formatDiskSize(mapPackSizeBytes),
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                        }
                    }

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

        // כפתור ייבוא חד פעמי במצב מקוון מתחת לשתי החלונות הראשונים
        Button(
            onClick = { showOnlineImportDialog = true },
            enabled = !busy,
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp)
        ) {
            Text(
                text = "🌐 ייבוא חד פעמי במצב מקוון",
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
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
                                    val needsMigration = databaseAvailable || mapAvailable || addressesAvailable || walkingGraphAvailable
                                    UpdateDataCoordinator.startStorageSelectionOrMigration(
                                        appContext = appContext,
                                        locationId = loc.id,
                                        locationLabel = loc.label,
                                        needsMigration = needsMigration
                                    )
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
        var diagRunning by remember { mutableStateOf(false) }
        var diagReport by remember { mutableStateOf<String?>(null) }
        val diagScope = rememberCoroutineScope()

        OutlinedButton(
            onClick = {
                if (diagRunning) return@OutlinedButton
                diagRunning = true
                diagScope.launch(Dispatchers.IO) {
                    val sb = StringBuilder()
                    try {
                        sb.appendLine("=== DEVICE & MEMORY ===")
                        sb.appendLine("Model: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, SDK: ${android.os.Build.VERSION.SDK_INT}")
                        sb.appendLine("MaxHeapMB: ${Runtime.getRuntime().maxMemory() / (1024 * 1024)}")
                        val storageDir = il.co.israeltransit.offline.database.TransitStorage(appContext).getSelectedDirectory()
                        sb.appendLine("StorageDir: ${storageDir.absolutePath}")
                        sb.appendLine("isWalkingGraphAvailable: ${mapStorage.isWalkingGraphAvailable()}")

                        val ghRoot = mapStorage.getGraphHopperDirectory()
                        sb.appendLine("GH Root: ${ghRoot.absolutePath} (exists=${ghRoot.exists()}, isDir=${ghRoot.isDirectory}, canRead=${ghRoot.canRead()})")

                        fun dumpDir(dir: java.io.File, indent: String) {
                            val children = dir.listFiles()?.sortedBy { it.name }.orEmpty()
                            if (children.isEmpty()) {
                                sb.appendLine("${indent}(empty)")
                            } else {
                                children.forEach { f ->
                                    if (f.isDirectory) {
                                        sb.appendLine("${indent}[DIR] ${f.name}")
                                        dumpDir(f, "$indent  ")
                                    } else {
                                        sb.appendLine("${indent}${f.name} (${f.length()} bytes)")
                                    }
                                }
                            }
                        }
                        if (ghRoot.exists()) {
                            sb.appendLine("=== GH FILES ===")
                            dumpDir(ghRoot, "  ")
                        }

                        val resolvedDir = if (java.io.File(ghRoot, "properties").isFile || java.io.File(ghRoot, "nodes").isFile) {
                            ghRoot
                        } else {
                            ghRoot.listFiles()?.firstOrNull {
                                it.isDirectory && (java.io.File(it, "properties").isFile || java.io.File(it, "nodes").isFile)
                            } ?: ghRoot
                        }
                        sb.appendLine("ResolvedDir: ${resolvedDir.absolutePath}")

                        val propsFile = java.io.File(resolvedDir, "properties")
                        if (propsFile.isFile) {
                            sb.appendLine("=== PROPERTIES (READABLE) ===")
                            val rawText = propsFile.readBytes()
                                .map { b ->
                                    val c = b.toInt() and 0xFF
                                    if (c == 10 || c == 13 || (c in 32..126)) c.toChar() else ' '
                                }
                                .joinToString("")
                            rawText.lines()
                                .map { it.trim() }
                                .filter { it.contains('=') }
                                .forEach { line ->
                                    val clean = if (line.contains("datareader.")) {
                                        line.substring(line.indexOf("datareader."))
                                    } else line
                                    sb.appendLine(clean.take(300))
                                }
                        }

                        sb.appendLine("=== APP ROUTER TEST ===")
                        val router = il.co.israeltransit.offline.routing.GraphHopperWalkingRouter(appContext)
                        sb.appendLine("router.isAvailable: ${router.isAvailable()}")
                        router.warmUp()
                        sb.appendLine("after warmUp lastLoadError: ${router.getLastLoadError()}")

                        val tests = listOf(
                            "JLM" to doubleArrayOf(31.7890, 35.2030, 31.7850, 35.2080),
                            "TLV" to doubleArrayOf(32.0741, 34.7922, 32.0705, 34.7875)
                        )
                        for ((label, c) in tests) {
                            val res = router.findRoute(c[0], c[1], c[2], c[3])
                            val resDesc = when (res) {
                                is il.co.israeltransit.offline.routing.WalkingRouteResult.Success ->
                                    "Success(dist=${res.route.distanceMeters}, sec=${res.route.estimatedSeconds}, pts=${res.route.points.size}, inst=${res.route.instructions.size})"
                                is il.co.israeltransit.offline.routing.WalkingRouteResult.NoRoute -> "NoRoute"
                                is il.co.israeltransit.offline.routing.WalkingRouteResult.InvalidInput -> "InvalidInput(${res.reason})"
                            }
                            sb.appendLine("findRoute($label): $resDesc | lastLoadError=${router.getLastLoadError()}")
                        }

                        sb.appendLine("=== DIRECT GRAPHHOPPER PROBE ===")
                        for ((wName, useCm) in listOf("fastest" to false, "custom" to true)) {
                            var gh: com.graphhopper.GraphHopper? = null
                            try {
                                gh = com.graphhopper.GraphHopper()
                                val prof = com.graphhopper.config.Profile("foot").apply {
                                    setVehicle("foot")
                                    setWeighting(wName)
                                    setTurnCosts(false)
                                    if (useCm) setCustomModel(com.graphhopper.util.CustomModel())
                                }
                                gh.setGraphHopperLocation(resolvedDir.absolutePath)
                                gh.setAllowWrites(false)
                                gh.setProfiles(prof)
                                val loaded = gh.load()
                                sb.appendLine("Direct($wName) load()=$loaded")
                                if (loaded) {
                                    val req = com.graphhopper.GHRequest(31.7890, 35.2030, 31.7850, 35.2080)
                                        .setProfile("foot")
                                        .setLocale(java.util.Locale.forLanguageTag("he"))
                                    val resp = gh.route(req)
                                    if (resp.hasErrors()) {
                                        sb.appendLine("Direct($wName) route errors:")
                                        resp.errors.forEach { err ->
                                            sb.appendLine(err.stackTraceToString().take(1500))
                                        }
                                    } else {
                                        val best = resp.best
                                        sb.appendLine("Direct($wName) route OK: dist=${best.distance}, timeMs=${best.time}, pts=${best.points.size()}")
                                    }
                                }
                            } catch (t: Throwable) {
                                sb.appendLine("Direct($wName) EXCEPTION:")
                                sb.appendLine(t.stackTraceToString().take(2000))
                            } finally {
                                try {
                                    gh?.close()
                                } catch (_: Throwable) {
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        sb.appendLine("DIAG OUTER EXCEPTION:")
                        sb.appendLine(t.stackTraceToString().take(2000))
                    }

                    withContext(Dispatchers.Main) {
                        diagReport = sb.toString()
                        diagRunning = false
                    }
                }
            },
            enabled = !busy && !diagRunning,
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            if (diagRunning) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(modifier = Modifier.width(8.dp))
                Text("בודק מנוע הליכה...")
            } else {
                Text("🔧 בדיקת אבחון למנוע הליכה (זמני)")
            }
        }

        diagReport?.let { report ->
            AlertDialog(
                onDismissRequest = { diagReport = null },
                title = {
                    Text(
                        text = "דוח אבחון מנוע הליכה",
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                },
                text = {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 400.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        Text(
                            text = report,
                            fontSize = 11.sp,
                            lineHeight = 14.sp
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            clipboardManager.setText(AnnotatedString(report))
                            Toast.makeText(context, "הדוח הועתק ללוח!", Toast.LENGTH_SHORT).show()
                        },
                        shape = RoundedCornerShape(20.dp)
                    ) {
                        Text("העתק דוח")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { diagReport = null }) {
                        Text("סגירה")
                    }
                }
            )
        }
    }
}
