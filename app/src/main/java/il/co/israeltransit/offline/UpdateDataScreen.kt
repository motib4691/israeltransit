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
    var statusMessage by mutableStateOf<String?>(null)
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
                appContext.getString(R.string.update_import_already_in_progress),
                Toast.LENGTH_LONG
            ).show()
            return
        }
        busy = true
        progressPercent = 0
        statusMessage = appContext.getString(
            R.string.update_checking_opened_file,
            displayName ?: appContext.getString(R.string.update_external_file)
        )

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
                        appContext.getString(
                            R.string.update_incompatible_file,
                            displayName ?: appContext.getString(R.string.update_unrecognized_file)
                        )
                    }
                }
            } catch (e: Exception) {
                appContext.getString(
                    R.string.update_import_failed,
                    e.message ?: appContext.getString(R.string.common_unknown_error)
                )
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
        statusMessage = appContext.getString(R.string.update_importing_transit_db)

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
        statusMessage = appContext.getString(R.string.update_extracting_validating_map)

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

    fun startCustomMapFileImport(appContext: Context, uri: Uri) {
        if (busy) return
        busy = true
        progressPercent = 0
        statusMessage = appContext.getString(R.string.map_custom_reading)

        val mapStorage = OfflineMapStorage(appContext)
        scope.launch {
            val result = mapStorage.importCustomMap(uri) { pct, msg -> postProgress(pct, msg) }
            withContext(Dispatchers.Main) {
                busy = false
                progressPercent = -1
                statusMessage = result.message
                refreshVersion++
            }
        }
    }

    fun removeCustomMap(appContext: Context) {
        if (busy) return
        val mapStorage = OfflineMapStorage(appContext)
        val removed = mapStorage.removeCustomMap()
        statusMessage = if (removed) {
            appContext.getString(R.string.update_custom_map_removed)
        } else {
            appContext.getString(R.string.update_custom_map_remove_failed)
        }
        refreshVersion++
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
            appContext.getString(R.string.update_starting_online_transit)
        } else {
            appContext.getString(R.string.update_starting_online_map)
        }

        val database = TransitDatabase(appContext)
        val mapStorage = OfflineMapStorage(appContext)

        scope.launch {
            val messages = mutableListOf<String>()
            if (doTransit) {
                postProgress(0, appContext.getString(R.string.update_starting_online_transit))
                val res = database.importDatabaseFromUrl(TRANSIT_DATA_URL) { pct, msg ->
                    postProgress(pct, msg)
                }
                messages.add(res.message)
                withContext(Dispatchers.Main) { refreshVersion++ }
            }

            if (doMap) {
                postProgress(0, appContext.getString(R.string.update_starting_online_map))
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
                appContext.getString(R.string.update_storage_location_set, locationLabel)
            } else {
                appContext.getString(R.string.update_cannot_set_storage_location)
            }
            refreshVersion++
            return
        }

        busy = true
        progressPercent = 0
        statusMessage = appContext.getString(R.string.update_starting_migration, locationLabel)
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
    val statusMessage = UpdateDataCoordinator.statusMessage ?: stringResource(R.string.update_status_default)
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
    val baseMapAvailable = remember(refreshVersion) { mapStorage.isBaseMapAvailable() }
    val customMapAvailable = remember(refreshVersion) { mapStorage.isCustomMapAvailable() }
    val customMapFile = remember(refreshVersion) { mapStorage.getCustomMapFile() }
    val customMapSizeBytes = remember(refreshVersion) { mapStorage.getCustomMapSizeBytes() }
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

    val customMapFilePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !busy) {
            UpdateDataCoordinator.startCustomMapFileImport(appContext, uri)
        }
    }

    fun launchFilePickerSafely(pickerLaunch: () -> Unit) {
        try {
            pickerLaunch()
        } catch (_: ActivityNotFoundException) {
            UpdateDataCoordinator.setStatusNotice(
                context.getString(R.string.update_file_picker_blocked)
            )
        } catch (e: Exception) {
            UpdateDataCoordinator.setStatusNotice(
                context.getString(
                    R.string.update_cannot_open_file_picker,
                    e.message ?: context.getString(R.string.common_unknown_error)
                )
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
                        text = stringResource(R.string.update_info_intro),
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
                                text = stringResource(R.string.update_info_open_with_hint),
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
                                    Toast.makeText(
                                        context,
                                        context.getString(R.string.update_transit_url_copied),
                                        Toast.LENGTH_SHORT
                                    ).show()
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
                                    Toast.makeText(
                                        context,
                                        context.getString(R.string.update_map_url_copied),
                                        Toast.LENGTH_SHORT
                                    ).show()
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
                            text = stringResource(R.string.update_info_offline_transfer_instructions),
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
                    text = stringResource(R.string.update_online_dialog_title),
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.update_online_dialog_desc),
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
                            Text(
                                stringResource(R.string.update_online_transit_title),
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.5.sp
                            )
                            Text(
                                stringResource(R.string.update_online_transit_subtitle),
                                fontSize = 11.5.sp,
                                color = MaterialTheme.colorScheme.outline
                            )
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
                            Text(
                                stringResource(R.string.update_online_map_title),
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.5.sp
                            )
                            Text(
                                stringResource(R.string.update_online_map_subtitle),
                                fontSize = 11.5.sp,
                                color = MaterialTheme.colorScheme.outline
                            )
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
                    Text(stringResource(R.string.update_start_import_btn))
                }
            },
            dismissButton = {
                TextButton(onClick = { showOnlineImportDialog = false }) {
                    Text(stringResource(R.string.ui_5fac05))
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
                text = stringResource(R.string.update_info_and_links_btn),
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
                                label = stringResource(R.string.update_stat_stops),
                                value = numberFormatter.format(stats.stopCount),
                                modifier = Modifier.weight(1f)
                            )
                            StatMiniTile(
                                label = stringResource(R.string.update_stat_routes),
                                value = numberFormatter.format(stats.routeCount),
                                modifier = Modifier.weight(1f)
                            )
                            StatMiniTile(
                                label = stringResource(R.string.update_stat_trips),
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

                if (baseMapAvailable) {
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

        // כרטיס מפה חיצונית עצמאית (MBTiles / PMTiles) — אינה פוגעת בכתובות או בניווט ההליכה
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)),
            elevation = CardDefaults.cardElevation(2.dp)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.update_custom_map_title), fontWeight = FontWeight.Bold)

                Text(
                    text = stringResource(R.string.update_custom_map_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (customMapAvailable) {
                    val formatLabel = if (customMapFile?.name?.endsWith(".mbtiles", ignoreCase = true) == true) {
                        "MBTiles"
                    } else {
                        "PMTiles"
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.update_custom_map_active_format, formatLabel),
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            modifier = Modifier.weight(1f)
                        )
                        if (customMapSizeBytes > 0L) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant
                            ) {
                                Text(
                                    text = formatDiskSize(customMapSizeBytes),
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

                    if (baseMapAvailable) {
                        Text(
                            text = stringResource(R.string.update_custom_map_base_preserved),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.outline
                        )
                    }
                }

                FilledTonalButton(
                    onClick = { launchFilePickerSafely { customMapFilePicker.launch(arrayOf("*/*")) } },
                    enabled = !busy,
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(R.string.update_custom_map_import_btn))
                }

                if (customMapAvailable) {
                    OutlinedButton(
                        onClick = { UpdateDataCoordinator.removeCustomMap(appContext) },
                        enabled = !busy,
                        shape = RoundedCornerShape(20.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.update_custom_map_remove_btn))
                    }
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
                text = stringResource(R.string.update_online_import_btn),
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
                                text = stringResource(
                                    R.string.update_available_space,
                                    formatDiskSize(loc.availableBytes)
                                ),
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
