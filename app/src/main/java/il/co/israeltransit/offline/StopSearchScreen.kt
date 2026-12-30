package il.co.israeltransit.offline

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import il.co.israeltransit.offline.database.TransitDatabase
import il.co.israeltransit.offline.database.TransitRepository
import il.co.israeltransit.offline.maps.OfflineMapStorage
import il.co.israeltransit.offline.maps.OfflineMapView
import il.co.israeltransit.offline.schedule.TransitScheduleRepository
import il.co.israeltransit.offline.ui.OperatorTheme
import il.co.israeltransit.offline.ui.RouteFromButton
import il.co.israeltransit.offline.ui.RouteToButton
import il.co.israeltransit.offline.ui.TransitLineBadge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.Point
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import kotlin.math.roundToInt

private enum class StopFilterMode {
    NOW,
    CUSTOM
}

private fun buildStopNameWithCity(
    name: String,
    city: String,
    cityColor: Color
): AnnotatedString {
    return buildAnnotatedString {
        append(name)
        if (city.isNotBlank()) {
            append(" ")
            withStyle(
                SpanStyle(
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Normal,
                    color = cityColor
                )
            ) {
                append("($city)")
            }
        }
    }
}

@Composable
private fun StopKindChip(kind: TransitRepository.StopTransportKind) {
    val labelRes = when (kind) {
        TransitRepository.StopTransportKind.RAIL -> R.string.planner_filter_rail
        TransitRepository.StopTransportKind.LIGHT_RAIL -> R.string.planner_filter_light_rail
        TransitRepository.StopTransportKind.BUS -> return
    }
    val tint = if (kind == TransitRepository.StopTransportKind.RAIL) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.secondary
    }
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = tint.copy(alpha = 0.12f)
    ) {
        Text(
            text = stringResource(labelRes),
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Bold,
            color = tint,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

private fun loadStopCoordinatesById(database: TransitDatabase, stopId: String): Pair<Double, Double>? {
    val db = database.openReadOnly() ?: return null
    return try {
        db.rawQuery(
            "SELECT stop_lat, stop_lon FROM stops WHERE stop_id = ? LIMIT 1",
            arrayOf(stopId)
        ).use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0) && !cursor.isNull(1)) {
                cursor.getDouble(0) to cursor.getDouble(1)
            } else null
        }
    } finally {
        db.close()
    }
}

private fun loadSearchSavedRefs(context: Context): List<TransitRepository.SavedStopRef> {
    return try {
        val json = context.getSharedPreferences("saved_transit_stops", Context.MODE_PRIVATE)
            .getString("stops", "[]") ?: "[]"
        val array = JSONArray(json)
        buildList {
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                val sId = item.optString("stopId")
                val sCode = item.optString("stopCode").ifBlank { sId }
                add(TransitRepository.SavedStopRef(sId, item.optString("customName"), sCode))
            }
        }
    } catch (_: Exception) {
        emptyList()
    }
}

@Composable
private fun UpcomingDepartureRow(
    dep: TransitScheduleRepository.Departure,
    diffMinutes: Long?,
    onClick: () -> Unit
) {
    val timeText = dep.departureAt.format(timeFormatter)
    val diffText = if (diffMinutes != null) stringResource(R.string.ui_ee6287, diffMinutes) else ""
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp)
    ) {
        val lineNumWidthPx = textMeasurer.measure(
            text = dep.lineNumber,
            style = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Bold)
        ).size.width
        val headsignWidthPx = textMeasurer.measure(
            text = dep.headsign,
            style = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium)
        ).size.width
        val timeWidthPx = textMeasurer.measure(
            text = timeText,
            style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Bold)
        ).size.width
        val diffWidthPx = if (diffText.isNotEmpty()) {
            textMeasurer.measure(
                text = diffText,
                style = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Bold)
            ).size.width
        } else {
            0
        }

        val badgeWidthPx = lineNumWidthPx + with(density) { 46.dp.toPx() }
        val spacingPx = with(density) { (if (diffText.isNotEmpty()) 28.dp else 22.dp).toPx() }
        val maxWidthPx = with(density) { maxWidth.toPx() }

        val fitsSingleLine = (badgeWidthPx + headsignWidthPx + timeWidthPx + diffWidthPx + spacingPx) <= maxWidthPx

        if (fitsSingleLine) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    TransitLineBadge(lineNumber = dep.lineNumber, agencyName = dep.agencyName)
                    Text(
                        text = dep.headsign,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(timeText, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    if (diffText.isNotEmpty()) {
                        Text(
                            text = diffText,
                            color = Color(0xFF2E7D32),
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    TransitLineBadge(lineNumber = dep.lineNumber, agencyName = dep.agencyName)
                    Text(dep.headsign, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(timeText, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    if (diffText.isNotEmpty()) {
                        Text(
                            text = diffText,
                            color = Color(0xFF2E7D32),
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
fun StopSearchScreen(
    initialStop: TransitRepository.TransitStop? = null,
    onBack: () -> Unit,
    onNavigateToLine: (routeId: String, lineNumber: String) -> Unit,
    onPlanRouteFrom: ((TransitRepository.TransitStop) -> Unit)? = null,
    onPlanRouteTo: ((TransitRepository.TransitStop) -> Unit)? = null
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val dirArrow = if (isRtl) "←" else "→"
    fun bidi(text: String): String = if (isRtl || text.isBlank()) text else "\u2068$text\u2069"

    val database = remember(context) { TransitDatabase(context) }
    val repository = remember(database) { TransitRepository(database) }
    val scheduleRepo = remember(database) { TransitScheduleRepository(database) }
    val mapStorage = remember(context) { OfflineMapStorage(context) }
    var settingsVersion by remember { mutableIntStateOf(0) }
    val settings = remember(context, settingsVersion) { TransitSettings(context) }
    val savedRefs = remember(context, settingsVersion) { loadSearchSavedRefs(context) }

    var currentNow by remember { mutableStateOf(TransitScheduleRepository.nowIsrael()) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var lastLoadedMinute by remember { mutableStateOf<LocalDateTime?>(null) }
    var lastLinesStopId by remember { mutableStateOf<String?>(null) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                settingsVersion++
                currentNow = TransitScheduleRepository.nowIsrael()
                refreshTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val isCompact = settings.densityMode == AppDensityMode.COMPACT
    val highContrast = settings.highContrastMode
    val cardPad = if (isCompact) 10.dp else 14.dp
    val cardVerticalPad = if (isCompact) 2.dp else 4.dp
    val sectionSpacing = if (isCompact) 10.dp else 14.dp
    val cardBorder = BorderStroke(
        width = if (highContrast) 1.5.dp else 1.dp,
        color = MaterialTheme.colorScheme.primary.copy(alpha = if (highContrast) 0.40f else 0.12f)
    )
    val resultCardBorder = BorderStroke(
        width = if (highContrast) 2.2.dp else 1.8.dp,
        color = MaterialTheme.colorScheme.primary.copy(alpha = if (highContrast) 0.55f else 0.35f)
    )

    var query by rememberSaveable { mutableStateOf("") }
    var groupedResults by remember { mutableStateOf(emptyList<TransitRepository.DualStopGroup>()) }
    var savedSelectedStopId by rememberSaveable(initialStop?.stopId) { mutableStateOf(initialStop?.stopId) }
    var selectedStop by remember { mutableStateOf(initialStop) }
    var oppositeStop by remember { mutableStateOf<TransitRepository.TransitStop?>(null) }

    var platforms by remember { mutableStateOf(emptyList<TransitRepository.StopPlatform>()) }
    var selectedPlatformId by rememberSaveable(selectedStop?.stopId) { mutableStateOf<String?>(null) }
    var showPlatformPickerDialog by remember { mutableStateOf(false) }

    var stopCity by remember { mutableStateOf("") }
    var departures by remember { mutableStateOf(emptyList<TransitScheduleRepository.Departure>()) }
    var groupedLines by remember { mutableStateOf(emptyList<TransitRepository.StopTransitLineGroup>()) }
    var lineStatuses by remember { mutableStateOf<Map<String, TransitScheduleRepository.LineStopStatus>>(emptyMap()) }
    var departuresLimit by remember { mutableIntStateOf(10) }

    var filterMode by remember { mutableStateOf(StopFilterMode.NOW) }
    var selectedDate by remember { mutableStateOf(TransitScheduleRepository.nowIsrael().toLocalDate()) }
    var selectedTime by remember { mutableStateOf(TransitScheduleRepository.nowIsrael().toLocalTime()) }

    var isStopSaved by remember(selectedStop?.stopId, settingsVersion) {
        mutableStateOf(
            selectedStop?.stopId?.let { sId ->
                savedRefs.any { it.stopId == sId }
            } ?: false
        )
    }

    var isMapFullScreen by remember { mutableStateOf(false) }

    var searchHistory by remember { mutableStateOf(SearchHistoryHelper.getHistory(context, "stop_history")) }
    var historyItemToDelete by remember { mutableStateOf<String?>(null) }

    val focusRequester = remember { FocusRequester() }
    val scrollState = rememberScrollState()
    var searchFieldTopY by remember { mutableIntStateOf(0) }
    val imeBottomPx = WindowInsets.ime.getBottom(LocalDensity.current)

    LaunchedEffect(Unit) {
        if (selectedStop == null && savedSelectedStopId == null) {
            delay(250)
            focusRequester.requestFocus()
        }
    }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            repository.warmUpStopIndex()
        }
    }

    LaunchedEffect(initialStop) {
        if (initialStop != null) {
            selectedStop = initialStop
            savedSelectedStopId = initialStop.stopId
        }
    }

    LaunchedEffect(savedSelectedStopId) {
        val stopId = savedSelectedStopId
        if (stopId != null && selectedStop?.stopId != stopId) {
            withContext(Dispatchers.IO) {
                repository.getStopById(stopId, savedRefs)
            }?.let { restored ->
                selectedStop = restored
            }
        }
    }

    BackHandler(enabled = isMapFullScreen || (selectedStop != null && initialStop == null)) {
        if (isMapFullScreen) {
            isMapFullScreen = false
        } else {
            selectedStop = null
            savedSelectedStopId = null
        }
    }

    LaunchedEffect(query, settings.homeCity) {
        val q = query.trim()
        if (q.isEmpty()) {
            groupedResults = emptyList()
        } else {
            delay(80)
            groupedResults = withContext(Dispatchers.IO) {
                repository.searchGroupedStops(q, 40, savedRefs, settings.homeCity)
            }
        }
    }

    LaunchedEffect(selectedStop == null, query.isNotBlank(), groupedResults.size, imeBottomPx, searchFieldTopY) {
        if (selectedStop == null && query.isNotBlank() && searchFieldTopY > 0) {
            delay(80)
            scrollState.animateScrollTo(searchFieldTopY)
        }
    }

    LaunchedEffect(selectedStop?.stopId) {
        val stop = selectedStop
        if (stop != null) {
            scrollState.scrollTo(0)
            val resolvedFromDb = withContext(Dispatchers.IO) {
                repository.getStopById(stop.stopId, savedRefs)
            }
            val coords = if (stop.latitude == null || stop.longitude == null) {
                resolvedFromDb?.let {
                    if (it.latitude != null && it.longitude != null) it.latitude to it.longitude else null
                } ?: withContext(Dispatchers.IO) {
                    loadStopCoordinatesById(database, stop.stopId)
                }
            } else null
            val resolvedCity = stop.city.ifBlank { resolvedFromDb?.city.orEmpty() }
            val resolvedKind = resolvedFromDb?.transportKind ?: stop.transportKind
            val updatedStop = if (coords != null || resolvedKind != stop.transportKind || resolvedCity != stop.city) {
                stop.copy(
                    latitude = stop.latitude ?: coords?.first,
                    longitude = stop.longitude ?: coords?.second,
                    transportKind = resolvedKind,
                    city = resolvedCity
                ).also {
                    if (selectedStop?.stopId == stop.stopId) {
                        selectedStop = it
                    }
                }
            } else {
                stop
            }
            oppositeStop = withContext(Dispatchers.IO) { repository.findOppositeStop(updatedStop) }
            stopCity = withContext(Dispatchers.IO) { repository.getStopCity(stop.stopId) }
            platforms = withContext(Dispatchers.IO) { repository.getPlatformsForStop(stop.stopId) }
        } else {
            platforms = emptyList()
        }
    }

    LaunchedEffect(selectedStop?.stopId, selectedPlatformId, departuresLimit, selectedDate, selectedTime, filterMode, refreshTick) {
        val stop = selectedStop
        if (stop != null) {
            val effectiveStopId = selectedPlatformId ?: stop.stopId
            val nowTime = TransitScheduleRepository.nowIsrael()
            currentNow = nowTime
            val queryTime = if (filterMode == StopFilterMode.NOW) nowTime else LocalDateTime.of(selectedDate, selectedTime)
            departures = withContext(Dispatchers.IO) {
                scheduleRepo.upcomingDepartures(effectiveStopId, now = queryTime, limit = departuresLimit)
            }
            if (lastLinesStopId != effectiveStopId || groupedLines.isEmpty()) {
                groupedLines = withContext(Dispatchers.IO) {
                    repository.getGroupedLinesForStop(effectiveStopId, 100)
                }
                lastLinesStopId = effectiveStopId
            }
            lineStatuses = withContext(Dispatchers.IO) {
                scheduleRepo.getLineStatusesForStop(effectiveStopId, now = nowTime)
            }
            lastLoadedMinute = nowTime.withSecond(0).withNano(0)
        }
    }

    LaunchedEffect(selectedStop?.stopId, isMapFullScreen, filterMode) {
        if (selectedStop == null || isMapFullScreen) return@LaunchedEffect
        while (isActive) {
            delay(15_000L)
            val now = TransitScheduleRepository.nowIsrael()
            currentNow = now
            val nowMinute = now.withSecond(0).withNano(0)
            val anyExpired = filterMode == StopFilterMode.NOW &&
                departures.any { it.departureAt.isBefore(now) }
            val minuteChanged = lastLoadedMinute == null || lastLoadedMinute != nowMinute
            if (anyExpired || minuteChanged) {
                refreshTick++
            }
        }
    }

    fun renderStopMarkerOnMap(map: MapLibreMap, lat: Double, lon: Double) {
        map.getStyle { style ->
            if (!style.isFullyLoaded) return@getStyle
            val sourceId = "single-stop-pin-source"
            val layerId = "single-stop-pin-layer"
            val collection = FeatureCollection.fromFeatures(
                arrayOf(Feature.fromGeometry(Point.fromLngLat(lon, lat)))
            )
            val existing = style.getSource(sourceId) as? GeoJsonSource
            if (existing != null) {
                existing.setGeoJson(collection)
            } else {
                style.addSource(GeoJsonSource(sourceId, collection))
            }
            if (style.getLayer(layerId) == null) {
                style.addLayer(
                    CircleLayer(layerId, sourceId).withProperties(
                        circleColor("#1769AA"),
                        circleRadius(9f),
                        circleStrokeColor("#FFFFFF"),
                        circleStrokeWidth(3f)
                    )
                )
            }
            map.easeCamera(CameraUpdateFactory.newLatLngZoom(LatLng(lat, lon), 16.0), 600)
        }
    }

    if (showPlatformPickerDialog && platforms.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { showPlatformPickerDialog = false },
            title = {
                Text(stringResource(R.string.ui_199501), fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
            },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val allSelected = selectedPlatformId == null
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (allSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f) else Color.Transparent,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                selectedPlatformId = null
                                showPlatformPickerDialog = false
                            }
                    ) {
                        Text(
                            text = stringResource(R.string.ui_d4a991),
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            fontWeight = if (allSelected) FontWeight.Bold else FontWeight.Medium,
                            color = if (allSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                        )
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

                    platforms.forEach { platform ->
                        val isSelected = selectedPlatformId == platform.stopId
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f) else Color.Transparent,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    selectedPlatformId = platform.stopId
                                    showPlatformPickerDialog = false
                                }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = platform.displayLabel,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                    color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = stringResource(R.string.ui_ce47de, platform.stopCode),
                                    fontSize = 11.5.sp,
                                    color = MaterialTheme.colorScheme.outline
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showPlatformPickerDialog = false }) { Text(stringResource(R.string.ui_39d88b)) }
            }
        )
    }

    historyItemToDelete?.let { item ->
        AlertDialog(
            onDismissRequest = { historyItemToDelete = null },
            title = { Text(stringResource(R.string.ui_4df88a)) },
            text = { Text(stringResource(R.string.ui_269baf, item)) },
            confirmButton = {
                TextButton(onClick = {
                    SearchHistoryHelper.removeHistory(context, "stop_history", item)
                    searchHistory = SearchHistoryHelper.getHistory(context, "stop_history")
                    historyItemToDelete = null
                }) { Text(stringResource(R.string.ui_07aecd)) }
            },
            dismissButton = {
                TextButton(onClick = { historyItemToDelete = null }) { Text(stringResource(R.string.ui_5fac05)) }
            }
        )
    }

    if (isMapFullScreen && selectedStop != null && mapStorage.isMapAvailable()) {
        val stop = selectedStop!!
        val lat = stop.latitude
        val lon = stop.longitude
        Box(modifier = Modifier.fillMaxSize()) {
            OfflineMapView(
                pmtilesFile = mapStorage.getMapFile(),
                modifier = Modifier.fillMaxSize(),
                initialLatitude = lat ?: 31.7683,
                initialLongitude = lon ?: 35.2137,
                initialZoom = 16.0,
                onMapReady = { map ->
                    if (lat != null && lon != null) {
                        renderStopMarkerOnMap(map, lat, lon)
                    }
                }
            )
            FilledTonalButton(
                onClick = { isMapFullScreen = false },
                modifier = Modifier.align(Alignment.TopEnd).padding(16.dp),
                shape = RoundedCornerShape(20.dp)
            ) {
                Text(stringResource(R.string.ui_28ae89))
            }
        }
        return
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
    ) {
        val viewportHeight = maxHeight

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(sectionSpacing)
        ) {
            SearchScreenTopHeader(
                title = if (selectedStop == null) stringResource(R.string.ui_07ae91) else stringResource(R.string.ui_286744),
                onBack = onBack
            )

            if (selectedStop == null) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester)
                        .onGloballyPositioned { coords ->
                            searchFieldTopY = coords.positionInParent().y.roundToInt()
                        },
                    label = { Text(stringResource(R.string.ui_0b08a0)) },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { query = "" }) { Text("✕") }
                        }
                    }
                )

                if (query.isBlank() && searchHistory.isNotEmpty()) {
                    Text(stringResource(R.string.ui_4ef76b), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        searchHistory.forEach { item ->
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                                modifier = Modifier
                                    .combinedClickable(
                                        onClick = { query = item },
                                        onLongClick = { historyItemToDelete = item }
                                    )
                                    .padding(2.dp)
                            ) {
                                Text(item, modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp), fontSize = 12.sp)
                            }
                        }
                    }
                }

                val subtleCityColor = MaterialTheme.colorScheme.onSurfaceVariant

                groupedResults.forEach { group ->
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = cardVerticalPad),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = resultCardBorder,
                        elevation = CardDefaults.cardElevation(defaultElevation = 3.dp)
                    ) {
                        Column {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        SearchHistoryHelper.addHistory(context, "stop_history", group.stop1.name)
                                        savedSelectedStopId = group.stop1.stopId
                                        selectedStop = group.stop1
                                    }
                                    .padding(cardPad),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    if (group.customName != null) {
                                        Text("⭐ ${group.customName}", fontWeight = FontWeight.Bold, fontSize = 14.sp, color = MaterialTheme.colorScheme.primary)
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalArrangement = Arrangement.spacedBy(2.dp),
                                            itemVerticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = buildStopNameWithCity(group.baseName, group.stop1.city, subtleCityColor),
                                                fontSize = 12.sp
                                            )
                                            StopKindChip(group.stop1.transportKind)
                                        }
                                    } else {
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalArrangement = Arrangement.spacedBy(2.dp),
                                            itemVerticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = buildStopNameWithCity(group.baseName, group.stop1.city, subtleCityColor),
                                                fontWeight = FontWeight.Bold,
                                                fontSize = 14.sp
                                            )
                                            StopKindChip(group.stop1.transportKind)
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(stringResource(R.string.ui_5d32ff, group.stop1.stopCode), color = MaterialTheme.colorScheme.primary, fontSize = 12.sp)
                                }
                                Text(dirArrow, fontSize = 16.sp, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                            }

                            if (group.stop2 != null) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            SearchHistoryHelper.addHistory(context, "stop_history", group.stop2.name)
                                            savedSelectedStopId = group.stop2.stopId
                                            selectedStop = group.stop2
                                        }
                                        .padding(cardPad),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalArrangement = Arrangement.spacedBy(2.dp),
                                            itemVerticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = buildStopNameWithCity(group.stop2.name, group.stop2.city, subtleCityColor),
                                                fontWeight = FontWeight.Bold,
                                                fontSize = 14.sp
                                            )
                                            StopKindChip(group.stop2.transportKind)
                                        }
                                        Spacer(modifier = Modifier.height(2.dp))
                                        Text(stringResource(R.string.ui_5d32ff, group.stop2.stopCode), color = MaterialTheme.colorScheme.secondary, fontSize = 12.sp)
                                    }
                                    Text(dirArrow, fontSize = 16.sp, color = MaterialTheme.colorScheme.secondary, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }

                if (query.isNotBlank()) {
                    Spacer(modifier = Modifier.height(viewportHeight))
                }
            } else {
                val stop = selectedStop!!
                val activePlatform = platforms.firstOrNull { it.stopId == selectedPlatformId }
                val stopKindLabel = when (stop.transportKind) {
                    TransitRepository.StopTransportKind.RAIL -> stringResource(R.string.stop_kind_rail_label)
                    TransitRepository.StopTransportKind.LIGHT_RAIL -> stringResource(R.string.stop_kind_light_rail_label)
                    TransitRepository.StopTransportKind.BUS -> ""
                }
                val displayCity = stopCity.ifBlank { stop.city }
                val subtleTitleMetaColor = MaterialTheme.colorScheme.onSurfaceVariant

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(
                        width = if (highContrast) 1.5.dp else 1.dp,
                        color = MaterialTheme.colorScheme.primary.copy(alpha = if (highContrast) 0.40f else 0.15f)
                    ),
                    elevation = CardDefaults.cardElevation(2.dp)
                ) {
                    Column(modifier = Modifier.padding(cardPad), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = buildAnnotatedString {
                                append(stop.name)
                                if (stopKindLabel.isNotBlank()) {
                                    append(" ")
                                    withStyle(
                                        SpanStyle(
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Normal,
                                            color = subtleTitleMetaColor
                                        )
                                    ) {
                                        append("($stopKindLabel)")
                                    }
                                }
                                if (displayCity.isNotBlank()) {
                                    append(" ")
                                    withStyle(
                                        SpanStyle(
                                            fontSize = 13.5.sp,
                                            fontWeight = FontWeight.Normal,
                                            color = subtleTitleMetaColor
                                        )
                                    ) {
                                        append("($displayCity)")
                                    }
                                }
                            },
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = if (activePlatform != null) {
                                stringResource(R.string.ui_53b5a3, stop.stopCode, activePlatform.displayLabel, activePlatform.stopCode)
                            } else {
                                stringResource(R.string.ui_5d32ff, stop.stopCode)
                            },
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp
                        )

                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            onPlanRouteFrom?.let {
                                RouteFromButton(onClick = { it(stop) }, modifier = Modifier.weight(1f))
                            }
                            onPlanRouteTo?.let {
                                RouteToButton(onClick = { it(stop) }, modifier = Modifier.weight(1f))
                            }
                        }

                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val toggleSavedStop: () -> Unit = {
                                val prefs = context.getSharedPreferences("saved_transit_stops", Context.MODE_PRIVATE)
                                val array = try { JSONArray(prefs.getString("stops", "[]")) } catch (_: Exception) { JSONArray() }
                                val newArray = JSONArray()
                                var removed = false
                                for (i in 0 until array.length()) {
                                    val item = array.optJSONObject(i) ?: continue
                                    if (item.optString("stopId") == stop.stopId) {
                                        removed = true
                                    } else {
                                        newArray.put(item)
                                    }
                                }
                                if (!removed) {
                                    val obj = org.json.JSONObject().apply {
                                        put("stopId", stop.stopId)
                                        put("stopName", stop.name)
                                        put("customName", stop.name)
                                        put("stopCode", stop.stopCode)
                                    }
                                    newArray.put(obj)
                                    prefs.edit().putString("stops", newArray.toString()).apply()
                                    isStopSaved = true
                                    android.widget.Toast.makeText(
                                        context,
                                        context.getString(R.string.stop_added_to_my_stops),
                                        android.widget.Toast.LENGTH_SHORT
                                    ).show()
                                } else {
                                    prefs.edit().putString("stops", newArray.toString()).apply()
                                    isStopSaved = false
                                }
                            }

                            if (isStopSaved) {
                                FilledTonalButton(
                                    onClick = toggleSavedStop,
                                    shape = RoundedCornerShape(20.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("✓ ${stringResource(R.string.ui_95c036)}", fontSize = 12.sp)
                                }
                            } else {
                                OutlinedButton(
                                    onClick = toggleSavedStop,
                                    shape = RoundedCornerShape(20.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(stringResource(R.string.ui_96bfed), fontSize = 12.sp)
                                }
                            }

                            if (oppositeStop != null) {
                                OutlinedButton(
                                    onClick = {
                                        selectedPlatformId = null
                                        savedSelectedStopId = oppositeStop!!.stopId
                                        selectedStop = oppositeStop
                                    },
                                    shape = RoundedCornerShape(20.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(stringResource(R.string.ui_450f79), fontSize = 12.sp)
                                }
                            }
                        }

                        if (platforms.isNotEmpty()) {
                            FilledTonalButton(
                                onClick = { showPlatformPickerDialog = true },
                                shape = RoundedCornerShape(20.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = if (activePlatform != null) {
                                        stringResource(R.string.ui_f5cbac, activePlatform.displayLabel)
                                    } else {
                                        stringResource(R.string.ui_0ba747, platforms.size)
                                    },
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = cardBorder,
                    elevation = CardDefaults.cardElevation(2.dp)
                ) {
                    Column(modifier = Modifier.padding(cardPad), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.ui_c20379), fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)

                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilterChip(
                                selected = filterMode == StopFilterMode.NOW,
                                onClick = { filterMode = StopFilterMode.NOW },
                                label = { Text(stringResource(R.string.ui_62c60a)) },
                                shape = RoundedCornerShape(20.dp)
                            )
                            FilterChip(
                                selected = filterMode == StopFilterMode.CUSTOM,
                                onClick = {
                                    DatePickerDialog(context, { _, y, m, d ->
                                        selectedDate = LocalDate.of(y, m + 1, d)
                                        filterMode = StopFilterMode.CUSTOM
                                    }, selectedDate.year, selectedDate.monthValue - 1, selectedDate.dayOfMonth).show()
                                },
                                label = {
                                    Text(
                                        if (filterMode == StopFilterMode.CUSTOM) {
                                            "${selectedDate.dayOfMonth}/${selectedDate.monthValue}"
                                        } else {
                                            stringResource(R.string.ui_a92e9d)
                                        }
                                    )
                                },
                                shape = RoundedCornerShape(20.dp)
                            )
                            FilterChip(
                                selected = filterMode == StopFilterMode.CUSTOM,
                                onClick = {
                                    TimePickerDialog(context, { _, h, min ->
                                        selectedTime = LocalTime.of(h, min)
                                        filterMode = StopFilterMode.CUSTOM
                                    }, selectedTime.hour, selectedTime.minute, true).show()
                                },
                                label = { Text("${selectedTime.format(timeFormatter)} ▾") },
                                shape = RoundedCornerShape(20.dp)
                            )
                        }

                        val visibleDepartures = if (filterMode == StopFilterMode.NOW) {
                            departures.filter { !it.departureAt.isBefore(currentNow) }
                        } else {
                            departures
                        }

                        if (visibleDepartures.isEmpty()) {
                            Text(stringResource(R.string.ui_83e943), style = MaterialTheme.typography.bodySmall)
                        } else {
                            visibleDepartures.forEach { dep ->
                                val diff = if (filterMode == StopFilterMode.NOW) {
                                    Duration.between(currentNow, dep.departureAt).toMinutes().coerceAtLeast(0)
                                } else {
                                    null
                                }
                                UpcomingDepartureRow(
                                    dep = dep,
                                    diffMinutes = diff,
                                    onClick = { onNavigateToLine(dep.routeId, dep.lineNumber) }
                                )
                            }

                            FilledTonalButton(
                                onClick = {
                                    departuresLimit = if (departuresLimit == 10) 30 else 10
                                },
                                shape = RoundedCornerShape(20.dp),
                                modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                            ) {
                                Text(if (departuresLimit == 10) stringResource(R.string.ui_5652c1) else stringResource(R.string.ui_51efc4))
                            }
                        }
                    }
                }

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = cardBorder,
                    elevation = CardDefaults.cardElevation(2.dp)
                ) {
                    Column(modifier = Modifier.padding(cardPad), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.ui_9a66c2), fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)

                        if (groupedLines.isEmpty()) {
                            Text(stringResource(R.string.ui_5be669), style = MaterialTheme.typography.bodySmall)
                        } else {
                            val normStopCity = OperatorTheme.normalizeHebrew(stopCity)
                            val cityHighlightColor = MaterialTheme.colorScheme.primary

                            groupedLines.forEach { lineGroup ->
                                val line = lineGroup.primaryLine
                                val normOrigCity = OperatorTheme.normalizeHebrew(line.originCity)
                                val normDestCity = OperatorTheme.normalizeHebrew(line.destinationCity)
                                val isUrbanLine = (line.originCity.isBlank() && line.destinationCity.isBlank()) ||
                                    (normOrigCity.isNotBlank() && normDestCity.isNotBlank() &&
                                        (normOrigCity == normDestCity || normOrigCity.contains(normDestCity) || normDestCity.contains(normOrigCity)))

                                val showOrigCity = !isUrbanLine && line.originCity.isNotBlank() &&
                                    (normStopCity.isBlank() || (!normOrigCity.contains(normStopCity) && !normStopCity.contains(normOrigCity)))
                                val showDestCity = !isUrbanLine && line.destinationCity.isNotBlank() &&
                                    (normStopCity.isBlank() || (!normDestCity.contains(normStopCity) && !normStopCity.contains(normDestCity)))

                                val matchingStatuses = lineGroup.routeIds.mapNotNull { lineStatuses[it] }
                                val status = if (matchingStatuses.isEmpty()) {
                                    null
                                } else {
                                    TransitScheduleRepository.LineStopStatus(
                                        isActiveToday = matchingStatuses.any { it.isActiveToday },
                                        upcomingMinutes = matchingStatuses
                                            .flatMap { it.upcomingMinutes }
                                            .distinct()
                                            .sorted()
                                            .take(3),
                                        isDropOffOnlyAtStop = matchingStatuses.all { it.isDropOffOnlyAtStop }
                                    )
                                }

                                Card(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onNavigateToLine(line.routeId, line.lineNumber) }
                                        .padding(vertical = 3.dp),
                                    shape = RoundedCornerShape(10.dp),
                                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                                ) {
                                    Row(
                                        modifier = Modifier.padding(10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Column(
                                            modifier = Modifier.width(84.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally
                                        ) {
                                            TransitLineBadge(lineNumber = line.lineNumber, agencyName = line.agencyName)
                                            Spacer(modifier = Modifier.height(2.dp))
                                            Text(
                                                text = line.agencyName,
                                                fontSize = 10.sp,
                                                lineHeight = 12.sp,
                                                textAlign = TextAlign.Center,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }

                                        Column(modifier = Modifier.weight(1f)) {
                                            val originPrefixText = stringResource(
                                                R.string.stop_line_origin,
                                                bidi(line.originName.ifBlank { line.name })
                                            )
                                            val originAnnotated = buildAnnotatedString {
                                                append(originPrefixText)
                                                if (showOrigCity) {
                                                    append(" ")
                                                    withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = cityHighlightColor)) {
                                                        append("(${bidi(line.originCity)})")
                                                    }
                                                }
                                            }
                                            Text(
                                                text = originAnnotated,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.Normal,
                                                color = MaterialTheme.colorScheme.onSurface
                                            )

                                            if (line.destinationName.isNotBlank()) {
                                                val destPrefixText = stringResource(
                                                    R.string.stop_line_dest,
                                                    bidi(line.destinationName)
                                                )
                                                val destAnnotated = buildAnnotatedString {
                                                    append(destPrefixText)
                                                    if (showDestCity) {
                                                        append(" ")
                                                        withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = cityHighlightColor)) {
                                                            append("(${bidi(line.destinationCity)})")
                                                        }
                                                    }
                                                }
                                                Text(
                                                    text = destAnnotated,
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = MaterialTheme.colorScheme.onSurface
                                                )
                                            }

                                            Spacer(modifier = Modifier.height(4.dp))

                                            when {
                                                status == null || !status.isActiveToday -> {
                                                    Text(
                                                        text = stringResource(R.string.ui_214acd),
                                                        color = MaterialTheme.colorScheme.error,
                                                        fontSize = 11.sp,
                                                        fontWeight = FontWeight.Medium
                                                    )
                                                }
                                                status.isDropOffOnlyAtStop -> {
                                                    Text(
                                                        text = stringResource(R.string.line_drop_off_only),
                                                        color = Color(0xFFC62828),
                                                        fontSize = 11.5.sp,
                                                        fontWeight = FontWeight.Bold
                                                    )
                                                }
                                                status.upcomingMinutes.isEmpty() -> {
                                                    Text(
                                                        text = stringResource(R.string.ui_9ac0f8),
                                                        color = MaterialTheme.colorScheme.outline,
                                                        fontSize = 11.sp
                                                    )
                                                }
                                                else -> {
                                                    Text(
                                                        text = stringResource(
                                                            R.string.stop_line_in_minutes,
                                                            status.upcomingMinutes.joinToString(" • ")
                                                        ),
                                                        color = Color(0xFF2E7D32),
                                                        fontSize = 11.5.sp,
                                                        fontWeight = FontWeight.Bold
                                                    )
                                                }
                                            }
                                        }

                                        Text(dirArrow, fontSize = 14.sp, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        }
                    }
                }

                if (mapStorage.isMapAvailable()) {
                    val lat = stop.latitude
                    val lon = stop.longitude
                    var stopMapInstance by remember { mutableStateOf<MapLibreMap?>(null) }

                    LaunchedEffect(stopMapInstance, lat, lon) {
                        if (stopMapInstance != null && lat != null && lon != null) {
                            renderStopMarkerOnMap(stopMapInstance!!, lat, lon)
                        }
                    }

                    Card(
                        modifier = Modifier.fillMaxWidth().height(220.dp),
                        shape = RoundedCornerShape(14.dp),
                        border = cardBorder
                    ) {
                        Box(modifier = Modifier.fillMaxSize()) {
                            OfflineMapView(
                                pmtilesFile = mapStorage.getMapFile(),
                                modifier = Modifier.fillMaxSize(),
                                initialLatitude = lat ?: 31.7683,
                                initialLongitude = lon ?: 35.2137,
                                initialZoom = 16.0,
                                onMapReady = { map ->
                                    stopMapInstance = map
                                    if (lat != null && lon != null) {
                                        renderStopMarkerOnMap(map, lat, lon)
                                    }
                                }
                            )
                            FilledTonalButton(
                                onClick = { isMapFullScreen = true },
                                modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
                                shape = RoundedCornerShape(16.dp)
                            ) {
                                Text(stringResource(R.string.ui_401142), fontSize = 11.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}
