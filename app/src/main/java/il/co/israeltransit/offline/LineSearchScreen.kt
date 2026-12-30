
package il.co.israeltransit.offline

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import il.co.israeltransit.offline.database.TransitDatabase
import il.co.israeltransit.offline.database.TransitRepository
import il.co.israeltransit.offline.database.TransitV6Codec
import il.co.israeltransit.offline.maps.OfflineMapStorage
import il.co.israeltransit.offline.maps.OfflineMapView
import il.co.israeltransit.offline.schedule.TransitScheduleRepository
import il.co.israeltransit.offline.ui.OperatorTheme
import il.co.israeltransit.offline.ui.RouteFromButton
import il.co.israeltransit.offline.ui.RouteToButton
import il.co.israeltransit.offline.ui.TransitLineBadge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalDateTime
import java.util.Locale

private val WEEK_DAYS_HEBREW = listOf(
    DayOfWeek.SUNDAY,
    DayOfWeek.MONDAY,
    DayOfWeek.TUESDAY,
    DayOfWeek.WEDNESDAY,
    DayOfWeek.THURSDAY,
    DayOfWeek.FRIDAY,
    DayOfWeek.SATURDAY
)

private fun dayOfWeekDisplayName(context: Context, dayOfWeek: DayOfWeek): String {
    val resId = when (dayOfWeek) {
        DayOfWeek.SUNDAY -> R.string.day_sunday
        DayOfWeek.MONDAY -> R.string.day_monday
        DayOfWeek.TUESDAY -> R.string.day_tuesday
        DayOfWeek.WEDNESDAY -> R.string.day_wednesday
        DayOfWeek.THURSDAY -> R.string.day_thursday
        DayOfWeek.FRIDAY -> R.string.day_friday
        DayOfWeek.SATURDAY -> R.string.day_saturday
    }
    return context.getString(resId)
}

private fun formatWaitDuration(context: Context, minutes: Long): String {
    if (minutes <= 0L) return context.getString(R.string.ui_62c60a)
    if (minutes < 60L) {
        return context.resources.getQuantityString(
            R.plurals.wait_in_minutes,
            minutes.toInt(),
            minutes.toInt()
        )
    }

    val hours = minutes / 60L
    val remMinutes = minutes % 60L

    if (remMinutes == 0L) {
        return when (hours) {
            1L -> context.getString(R.string.wait_in_one_hour)
            2L -> context.getString(R.string.wait_in_two_hours)
            else -> context.getString(R.string.wait_in_hours, hours)
        }
    }

    val remMinsText = context.resources.getQuantityString(
        R.plurals.common_minutes_count,
        remMinutes.toInt(),
        remMinutes.toInt()
    )

    return when (hours) {
        1L -> context.getString(R.string.wait_in_one_hour_and, remMinsText)
        2L -> context.getString(R.string.wait_in_two_hours_and, remMinsText)
        else -> context.getString(R.string.wait_in_hours_and, hours, remMinsText)
    }
}

private fun parseServiceTimeSeconds(hhmm: String): Int? {
    val parts = hhmm.split(":")
    if (parts.size != 2) return null
    val h = parts[0].toIntOrNull() ?: return null
    val m = parts[1].toIntOrNull() ?: return null
    val raw = h * 3600 + m * 60
    return if (h < 4) raw + 86400 else raw
}

private data class RouteVariant(
    val patternId: Int,
    val directionId: String,
    val headsign: String,
    val stops: List<TransitRepository.RouteStop>
)

private class RouteVariantRepository(
    private val database: TransitDatabase
) {
    fun getVariants(routeId: String): List<RouteVariant> {
        val db = database.openReadOnly() ?: return emptyList()
        val variants = linkedMapOf<Int, RouteVariant>()

        try {
            var hasFlags = false
            try {
                db.rawQuery("PRAGMA table_info(route_pattern_stops)", null).use { c ->
                    val nameCol = c.getColumnIndex("name")
                    if (nameCol >= 0) {
                        while (c.moveToNext()) {
                            if (c.getString(nameCol) == "flags") {
                                hasFlags = true
                                break
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }

            val flagsSql = if (hasFlags) "COALESCE(rps.flags, 3)" else "3"

            db.rawQuery(
                """
                SELECT
                    rp.pattern_id,
                    COALESCE(rp.direction_id, ''),
                    COALESCE(h.text, ''),
                    s.stop_id,
                    COALESCE(s.stop_name, ''),
                    rps.stop_sequence,
                    COALESCE(NULLIF(s.stop_code, ''), s.stop_id) AS real_stop_code,
                    $flagsSql
                FROM routes r
                JOIN route_patterns rp ON rp.route_idx = r.route_idx
                LEFT JOIN headsigns h ON h.headsign_idx = rp.headsign_idx
                JOIN route_pattern_stops rps ON rps.pattern_id = rp.pattern_id
                JOIN stops s ON s.stop_idx = rps.stop_idx
                WHERE r.route_id = ?
                ORDER BY rp.stop_count DESC, rp.pattern_id, rps.stop_sequence
                """.trimIndent(),
                arrayOf(routeId)
            ).use { cursor ->
                var currentPatternId = -1
                var directionId = ""
                var headsign = ""
                val stops = mutableListOf<TransitRepository.RouteStop>()

                fun savePattern() {
                    if (currentPatternId < 0 || stops.isEmpty()) return
                    if (!variants.containsKey(currentPatternId)) {
                        variants[currentPatternId] = RouteVariant(
                            patternId = currentPatternId,
                            directionId = directionId,
                            headsign = headsign,
                            stops = stops.toList()
                        )
                    }
                }

                while (cursor.moveToNext()) {
                    val patternId = cursor.getInt(0)
                    if (patternId != currentPatternId) {
                        savePattern()
                        stops.clear()
                        currentPatternId = patternId
                        directionId = cursor.getString(1) ?: ""
                        headsign = cursor.getString(2) ?: ""
                    }

                    val flags = if (cursor.isNull(7)) 3 else cursor.getInt(7)

                    stops.add(
                        TransitRepository.RouteStop(
                            stopId = cursor.getString(3) ?: "",
                            name = cursor.getString(4) ?: "",
                            sequence = cursor.getInt(5),
                            arrivalTime = null,
                            departureTime = null,
                            stopCode = cursor.getString(6) ?: "",
                            pickupAllowed = (flags and 1) != 0,
                            dropOffAllowed = (flags and 2) != 0
                        )
                    )
                }

                savePattern()
            }
        } finally {
            db.close()
        }

        return variants.values.toList()
    }
}

private fun getTripStopTimes(database: TransitDatabase, tripId: String): Map<Int, String> {
    val parts = tripId.split(":")
    if (parts.size != 2) return emptyMap()
    val patternId = parts[0].toIntOrNull() ?: return emptyMap()
    val tripIndex = parts[1].toIntOrNull() ?: return emptyMap()
    if (tripIndex < 0) return emptyMap()

    val db = database.openReadOnly() ?: return emptyMap()
    val result = mutableMapOf<Int, String>()
    try {
        var tripCount = 0
        var tripsBlob: ByteArray? = null
        db.rawQuery(
            "SELECT trip_count, trips_blob FROM pattern_schedules WHERE pattern_id = ? LIMIT 1",
            arrayOf(patternId.toString())
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                tripCount = cursor.getInt(0)
                tripsBlob = cursor.getBlob(1)
            }
        }

        val blob = tripsBlob ?: return emptyMap()
        if (tripIndex >= tripCount) return emptyMap()

        val schedule = TransitV6Codec.decodeSchedule(tripCount, blob)
        val startSec = schedule.startSecs[tripIndex]
        val profileId = schedule.profileIds[tripIndex]

        var stopCount = 0
        var profBlob: ByteArray? = null
        db.rawQuery(
            "SELECT stop_count, data FROM timing_profiles WHERE profile_id = ? LIMIT 1",
            arrayOf(profileId.toString())
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                stopCount = cursor.getInt(0)
                profBlob = cursor.getBlob(1)
            }
        }

        val pBlob = profBlob ?: return emptyMap()
        val profile = TransitV6Codec.decodeProfile(stopCount, pBlob)

        val stopIds = ArrayList<String>(stopCount)
        db.rawQuery(
            """
            SELECT s.stop_id
            FROM route_pattern_stops rps
            JOIN stops s ON s.stop_idx = rps.stop_idx
            WHERE rps.pattern_id = ?
            ORDER BY rps.stop_sequence
            """.trimIndent(),
            arrayOf(patternId.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                stopIds.add(cursor.getString(0) ?: "")
            }
        }

        val count = minOf(stopIds.size, profile.depOffsets.size)
        for (i in 0 until count) {
            val sId = stopIds[i]
            if (sId.isEmpty()) continue
            val sec = startSec + profile.depOffsets[i]
            val h = (sec / 3600) % 24
            val m = (sec % 3600) / 60
            result[i] = String.format(Locale.US, "%02d:%02d", h, m)
        }
    } finally {
        db.close()
    }
    return result
}

private fun formatAlternativeChipLabel(alt: TransitRepository.LineAlternativeOption): String {
    val descriptor = alt.shortDescriptor.trim()
    val window = alt.activeWindow.trim()
    return when {
        descriptor.isNotBlank() && window.isNotBlank() && descriptor != window ->
            "$descriptor ($window)"
        descriptor.isNotBlank() -> descriptor
        window.isNotBlank() -> "${alt.label} ($window)"
        else -> alt.label
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
fun LineSearchScreen(
    initialLine: String? = null,
    initialRouteId: String? = null,
    onBack: () -> Unit,
    onNavigateToStop: (TransitRepository.TransitStop) -> Unit,
    onPlanRouteFrom: ((TransitRepository.TransitStop) -> Unit)? = null,
    onPlanRouteTo: ((TransitRepository.TransitStop) -> Unit)? = null
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val dirArrow = if (isRtl) "←" else "→"
    fun bidi(text: String): String = if (isRtl || text.isBlank()) text else "\u2068$text\u2069"

    val database = remember(context) { TransitDatabase(context) }
    val repository = remember(database) { TransitRepository(database) }
    val variantRepository = remember(database) { RouteVariantRepository(database) }
    val scheduleRepo = remember(database) { TransitScheduleRepository(database) }
    val mapStorage = remember(context) { OfflineMapStorage(context) }
    var settingsVersion by remember { mutableIntStateOf(0) }
    val settings = remember(context, settingsVersion) { TransitSettings(context) }
    val scope = rememberCoroutineScope()

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                settingsVersion++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val isCompact = settings.densityMode == AppDensityMode.COMPACT
    val highContrast = settings.highContrastMode
    val cardPad = if (isCompact) 10.dp else 14.dp
    val directionRowPad = if (isCompact) 10.dp else 12.dp
    val headerPadV = if (isCompact) 6.dp else 8.dp
    val cardVerticalPad = if (isCompact) 2.dp else 4.dp
    val sectionSpacing = if (isCompact) 10.dp else 14.dp

    var query by remember { mutableStateOf(initialLine ?: "") }
    var cityFilter by remember { mutableStateOf("") }
    var agencyFilter by remember { mutableStateOf("") }
    var showAgencyDropdown by remember { mutableStateOf(false) }

    var groupedLines by remember { mutableStateOf(emptyList<TransitRepository.GroupedTransitLine>()) }

    var selectedRouteId by rememberSaveable(initialRouteId) { mutableStateOf(initialRouteId) }
    var selectedLine by remember { mutableStateOf<TransitRepository.TransitLine?>(null) }
    var detailsContext by remember { mutableStateOf<TransitRepository.LineDetailsContext?>(null) }

    // ברירת מחדל: "לפי שעה (הכל)" — מציג תמיד את האוטובוס הבא שיוצא בפועל בכל החלופות
    var isAllAlternativesMode by remember { mutableStateOf(true) }
    var showMinorAlternatives by remember { mutableStateOf(false) }
    var manualSubVariantId by remember { mutableStateOf<String?>(null) }
    var tripSelectionVersion by remember { mutableIntStateOf(0) }
    var showDifferencesDialog by remember { mutableStateOf(false) }

    var selectedStopSequenceIndex by rememberSaveable { mutableIntStateOf(0) }
    var selectedStopId by rememberSaveable { mutableStateOf<String?>(null) }
    var userPickedStopInList by remember { mutableStateOf(false) }
    var pendingSelectNextTripForStop by remember { mutableStateOf(false) }
    var mapRenderJob by remember { mutableStateOf<Job?>(null) }

    var variants by remember { mutableStateOf(emptyList<RouteVariant>()) }
    var dailyDepartures by remember { mutableStateOf(emptyList<TransitScheduleRepository.Departure>()) }

    var isTodayMode by remember(selectedRouteId, isAllAlternativesMode) { mutableStateOf(true) }
    var selectedDayOfWeek by remember(selectedRouteId, isAllAlternativesMode) {
        mutableStateOf(scheduleRepo.currentServiceDate().dayOfWeek)
    }
    var showDayPickerDialog by remember { mutableStateOf(false) }
    var autoCheckedEndOfDay by remember(selectedRouteId, isAllAlternativesMode) { mutableStateOf(false) }

    var nextDepartureInfo by remember { mutableStateOf<TransitScheduleRepository.LineNextDepartureInfo?>(null) }
    var selectedTripIdForTimeline by remember { mutableStateOf<String?>(null) }
    var selectedTripRouteId by remember { mutableStateOf<String?>(null) }
    var tripStopTimesMap by remember { mutableStateOf<Map<Int, String>>(emptyMap()) }
    var displayedLineForCard by remember { mutableStateOf<TransitRepository.TransitLine?>(null) }

    var isMapFullScreen by remember { mutableStateOf(false) }
    var clickedStopForAction by remember { mutableStateOf<TransitRepository.RouteStop?>(null) }

    var searchHistory by remember { mutableStateOf(SearchHistoryHelper.getHistory(context, "line_history")) }
    var historyItemToDelete by remember { mutableStateOf<String?>(null) }

    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        if (initialLine.isNullOrBlank() && initialRouteId.isNullOrBlank() && selectedRouteId == null) {
            delay(250)
            focusRequester.requestFocus()
        }
    }

    LaunchedEffect(initialRouteId) {
        if (!initialRouteId.isNullOrBlank()) {
            selectedRouteId = initialRouteId
        }
    }

    LaunchedEffect(selectedRouteId) {
        val rId = selectedRouteId
        if (rId != null) {
            if (selectedLine?.routeId != rId) {
                withContext(Dispatchers.IO) {
                    repository.getLine(rId)
                }?.let { loadedLine ->
                    selectedLine = loadedLine
                }
            }
            detailsContext = withContext(Dispatchers.IO) {
                repository.getLineDetailsContext(rId)
            }
        } else {
            selectedLine = null
            detailsContext = null
        }
    }

    BackHandler(enabled = isMapFullScreen || (selectedLine != null && initialRouteId == null)) {
        if (isMapFullScreen) {
            isMapFullScreen = false
        } else {
            selectedLine = null
            selectedRouteId = null
            isAllAlternativesMode = true
            showMinorAlternatives = false
            manualSubVariantId = null
            selectedStopId = null
            userPickedStopInList = false
            pendingSelectNextTripForStop = false
        }
    }

    LaunchedEffect(query, cityFilter, agencyFilter, settings.homeCity) {
        val q = query.trim()
        val c = cityFilter.trim()
        val a = agencyFilter.trim()

        if (q.isEmpty() && c.isEmpty() && a.isEmpty()) {
            groupedLines = emptyList()
        } else {
            delay(200)
            val homeCity = settings.homeCity
            groupedLines = withContext(Dispatchers.IO) {
                repository.searchGroupedLines(
                    query = q,
                    cityFilter = c,
                    agencyFilter = a,
                    limit = 50,
                    preferredCity = homeCity
                )
            }
        }
    }

    val activeQueryRouteIds = remember(selectedLine, detailsContext, isAllAlternativesMode, manualSubVariantId) {
        val baseId = selectedLine?.routeId ?: return@remember emptyList()
        if (manualSubVariantId != null) {
            listOf(manualSubVariantId!!)
        } else {
            val ctx = detailsContext
            when {
                ctx == null -> listOf(baseId)
                isAllAlternativesMode && ctx.alternatives.size > 1 ->
                    ctx.alternatives.flatMap { it.routeIds }.distinct().ifEmpty { listOf(baseId) }
                else ->
                    ctx.alternatives.getOrNull(ctx.activeAlternativeIndex)?.routeIds?.ifEmpty { listOf(baseId) }
                        ?: listOf(baseId)
            }
        }
    }

    val displayedStopsRouteId = remember(selectedLine, manualSubVariantId, selectedTripRouteId, nextDepartureInfo) {
        manualSubVariantId
            ?: selectedTripRouteId
            ?: nextDepartureInfo?.nextRouteId
            ?: selectedLine?.routeId
    }

    LaunchedEffect(displayedStopsRouteId) {
        val rId = displayedStopsRouteId
        if (rId != null) {
            variants = withContext(Dispatchers.IO) { variantRepository.getVariants(rId) }
            displayedLineForCard = if (selectedLine?.routeId == rId) {
                selectedLine
            } else {
                withContext(Dispatchers.IO) { repository.getLine(rId) }
            }
        }
    }

    val selectedTripPatternId = remember(selectedTripIdForTimeline) {
        selectedTripIdForTimeline?.substringBefore(":")?.toIntOrNull()
    }
    val activeVariant = remember(variants, selectedTripPatternId, nextDepartureInfo?.nextPatternId) {
        variants.firstOrNull { it.patternId == selectedTripPatternId }
            ?: variants.firstOrNull { it.patternId == nextDepartureInfo?.nextPatternId }
            ?: variants.firstOrNull()
    }
    val currentStops = activeVariant?.stops ?: emptyList()
    val refStop = remember(currentStops, selectedStopId, selectedStopSequenceIndex, userPickedStopInList) {
        if (userPickedStopInList && selectedStopId != null) {
            currentStops.firstOrNull { it.stopId == selectedStopId }
        } else {
            currentStops.getOrNull(selectedStopSequenceIndex)
        }
    }

    LaunchedEffect(activeQueryRouteIds) {
        if (activeQueryRouteIds.isNotEmpty() && !autoCheckedEndOfDay) {
            val now = TransitScheduleRepository.nowIsrael()
            val serviceToday = scheduleRepo.currentServiceDate(now)
            val todayDeps = withContext(Dispatchers.IO) {
                scheduleRepo.getDeparturesForDayOfWeek(activeQueryRouteIds, serviceToday.dayOfWeek, now = now)
            }
            if (todayDeps.isNotEmpty() && todayDeps.none { !it.departureAt.isBefore(now) }) {
                isTodayMode = false
                selectedDayOfWeek = serviceToday.plusDays(1).dayOfWeek
            }
            autoCheckedEndOfDay = true
        }
    }

    LaunchedEffect(activeQueryRouteIds, refStop?.stopId, userPickedStopInList, tripSelectionVersion) {
        if (activeQueryRouteIds.isNotEmpty()) {
            val stopIdForQuery = if (userPickedStopInList || activeQueryRouteIds.size == 1) refStop?.stopId else null
            val info = withContext(Dispatchers.IO) {
                scheduleRepo.getNextDepartureForLineAtStop(activeQueryRouteIds, stopIdForQuery)
            }
            nextDepartureInfo = info
            if (info.nextTripId != null && (selectedTripIdForTimeline == null || pendingSelectNextTripForStop)) {
                selectedTripIdForTimeline = info.nextTripId
                selectedTripRouteId = info.nextRouteId
            }
            pendingSelectNextTripForStop = false
        }
    }

    LaunchedEffect(activeQueryRouteIds, isTodayMode, selectedDayOfWeek, tripSelectionVersion) {
        if (activeQueryRouteIds.isNotEmpty()) {
            val now = TransitScheduleRepository.nowIsrael()
            val targetDay = if (isTodayMode) scheduleRepo.currentServiceDate(now).dayOfWeek else selectedDayOfWeek
            val deps = withContext(Dispatchers.IO) {
                scheduleRepo.getDeparturesForDayOfWeek(activeQueryRouteIds, targetDay, now = now)
            }
            dailyDepartures = deps

            if (selectedTripIdForTimeline == null || deps.none { it.tripId == selectedTripIdForTimeline }) {
                val nowServiceSec = if (now.hour < 4) now.toLocalTime().toSecondOfDay() + 86400 else now.toLocalTime().toSecondOfDay()
                val isTargetToday = targetDay == scheduleRepo.currentServiceDate(now).dayOfWeek
                val nextDep = if (isTargetToday) {
                    deps.firstOrNull { it.departureSeconds >= nowServiceSec } ?: deps.firstOrNull()
                } else {
                    deps.firstOrNull()
                }
                if (nextDep != null) {
                    selectedTripIdForTimeline = nextDep.tripId
                    selectedTripRouteId = nextDep.routeId
                }
            }
        }
    }

    LaunchedEffect(selectedTripIdForTimeline) {
        val tId = selectedTripIdForTimeline
        if (tId != null) {
            tripStopTimesMap = withContext(Dispatchers.IO) {
                getTripStopTimes(database, tId)
            }
        }
    }

    if (showDifferencesDialog && detailsContext != null) {
        val ctx = detailsContext!!
        AlertDialog(
            onDismissRequest = { showDifferencesDialog = false },
            title = {
                Text(stringResource(R.string.ui_7d8b87), fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
            },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (ctx.alternatives.size > 1) {
                        Text(stringResource(R.string.ui_fafbb6), fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        ctx.alternatives.forEach { alt ->
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                val altTitle = formatAlternativeChipLabel(alt)
                                Text(altTitle, fontWeight = FontWeight.Bold, fontSize = 13.sp, color = MaterialTheme.colorScheme.secondary)
                                Text(alt.differenceSummary, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    if (!isAllAlternativesMode && ctx.subVariants.size > 1) {
                        if (ctx.alternatives.size > 1) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                        }
                        Text(stringResource(R.string.ui_68de62), fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        ctx.subVariants.forEach { sub ->
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(sub.label, fontWeight = FontWeight.Bold, fontSize = 13.sp, color = MaterialTheme.colorScheme.primary)
                                Text(sub.differenceSummary, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showDifferencesDialog = false }) { Text(stringResource(R.string.ui_39d88b)) }
            }
        )
    }

    if (showDayPickerDialog) {
        AlertDialog(
            onDismissRequest = { showDayPickerDialog = false },
            title = {
                Text(stringResource(R.string.ui_18ed27), fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    WEEK_DAYS_HEBREW.forEach { day ->
                        val isChosen = !isTodayMode && selectedDayOfWeek == day
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (isChosen) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f) else Color.Transparent,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    selectedDayOfWeek = day
                                    isTodayMode = false
                                    showDayPickerDialog = false
                                }
                        ) {
                            Text(
                                text = dayOfWeekDisplayName(context, day),
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                fontWeight = if (isChosen) FontWeight.Bold else FontWeight.Medium,
                                color = if (isChosen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showDayPickerDialog = false }) { Text(stringResource(R.string.ui_5fac05)) }
            }
        )
    }

    historyItemToDelete?.let { item ->
        AlertDialog(
            onDismissRequest = { historyItemToDelete = null },
            title = { Text(stringResource(R.string.ui_4df88a)) },
            text = { Text(stringResource(R.string.ui_7b8f20, item)) },
            confirmButton = {
                TextButton(onClick = {
                    SearchHistoryHelper.removeHistory(context, "line_history", item)
                    searchHistory = SearchHistoryHelper.getHistory(context, "line_history")
                    historyItemToDelete = null
                }) { Text(stringResource(R.string.ui_07aecd)) }
            },
            dismissButton = {
                TextButton(onClick = { historyItemToDelete = null }) { Text(stringResource(R.string.ui_5fac05)) }
            }
        )
    }

    clickedStopForAction?.let { stop ->
        val transitStop = TransitRepository.TransitStop(stop.stopId, stop.name, null, null, stop.stopCode)
        AlertDialog(
            onDismissRequest = { clickedStopForAction = null },
            title = {
                Text(stop.name, fontWeight = FontWeight.Bold, fontSize = 17.sp, color = MaterialTheme.colorScheme.primary)
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.ui_5d32ff, stop.stopCode), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(stringResource(R.string.ui_078639), fontWeight = FontWeight.Bold, fontSize = 13.sp)

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        onPlanRouteFrom?.let {
                            RouteFromButton(onClick = { clickedStopForAction = null; it(transitStop) }, modifier = Modifier.weight(1f))
                        }
                        onPlanRouteTo?.let {
                            RouteToButton(onClick = { clickedStopForAction = null; it(transitStop) }, modifier = Modifier.weight(1f))
                        }
                    }

                    Button(
                        onClick = {
                            clickedStopForAction = null
                            onNavigateToStop(transitStop)
                        },
                        shape = RoundedCornerShape(20.dp),
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                    ) {
                        Text(stringResource(R.string.ui_b2d2ea), fontSize = 13.sp)
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { clickedStopForAction = null }) { Text(stringResource(R.string.ui_39d88b)) }
            }
        )
    }

    val renderLineOnMap: (MapLibreMap) -> Unit = { map ->
        val stopsSnapshot = currentStops
        val patternIdSnapshot = activeVariant?.patternId ?: 0

        mapRenderJob?.cancel()
        map.getStyle { style ->
            if (!style.isFullyLoaded) return@getStyle
            mapRenderJob = scope.launch {
                val (shapeCoordinates, stopCoordinates) = withContext(Dispatchers.IO) {
                    if (!isActive) return@withContext emptyList<LatLng>() to emptyList<LatLng>()

                    val shapePts = if (patternIdSnapshot > 0) {
                        repository.getShapeCoordinatesForPattern(patternIdSnapshot)
                            .map { (lat, lon) -> LatLng(lat, lon) }
                    } else {
                        emptyList()
                    }

                    val coordsById = HashMap<String, LatLng>(stopsSnapshot.size * 2)
                    val uniqueIds = stopsSnapshot.map { it.stopId }.filter { it.isNotBlank() }.distinct()
                    if (uniqueIds.isNotEmpty() && isActive) {
                        val db = database.openReadOnly()
                        if (db != null) {
                            try {
                                for (start in uniqueIds.indices step 500) {
                                    if (!isActive) break
                                    val chunk = uniqueIds.subList(start, minOf(start + 500, uniqueIds.size))
                                    val placeholders = chunk.joinToString(",") { "?" }
                                    db.rawQuery(
                                        "SELECT stop_id, stop_lat, stop_lon FROM stops WHERE stop_id IN ($placeholders)",
                                        chunk.toTypedArray()
                                    ).use { c ->
                                        while (c.moveToNext()) {
                                            val sId = c.getString(0) ?: continue
                                            if (!c.isNull(1) && !c.isNull(2)) {
                                                coordsById[sId] = LatLng(c.getDouble(1), c.getDouble(2))
                                            }
                                        }
                                    }
                                }
                            } finally {
                                db.close()
                            }
                        }
                    }

                    val coords = stopsSnapshot.mapNotNull { coordsById[it.stopId] }
                    shapePts to coords
                }

                if (!isActive || !style.isFullyLoaded) return@launch

                val lineCoords = if (shapeCoordinates.size >= 2) shapeCoordinates else stopCoordinates
                val boundsPoints = if (stopCoordinates.size >= 2) stopCoordinates else lineCoords

                if (lineCoords.size >= 2) {
                    val boundsBuilder = LatLngBounds.Builder()
                    boundsPoints.forEach { boundsBuilder.include(it) }
                    if (shapeCoordinates.size >= 2) {
                        shapeCoordinates.forEach { boundsBuilder.include(it) }
                    }
                    try {
                        map.easeCamera(CameraUpdateFactory.newLatLngBounds(boundsBuilder.build(), 70), 800)
                    } catch (_: Exception) {
                        map.easeCamera(CameraUpdateFactory.newLatLngZoom(lineCoords.first(), 13.0))
                    }

                    val points = lineCoords.map { Point.fromLngLat(it.longitude, it.latitude) }
                    val lineString = LineString.fromLngLats(points)
                    val lineSourceId = "line-path-source"
                    val lineLayerId = "line-path-layer"

                    if (style.getLayer(lineLayerId) != null) style.removeLayer(lineLayerId)
                    if (style.getSource(lineSourceId) != null) style.removeSource(lineSourceId)

                    style.addSource(GeoJsonSource(lineSourceId, Feature.fromGeometry(lineString)))
                    style.addLayer(
                        LineLayer(lineLayerId, lineSourceId).withProperties(
                            lineColor("#1769AA"),
                            lineWidth(4.5f),
                            lineCap("round"),
                            lineJoin("round")
                        )
                    )

                    if (stopCoordinates.isNotEmpty()) {
                        val stopFeatures = stopCoordinates.mapIndexed { idx, coord ->
                            val color = when (idx) {
                                0 -> "#2E7D32"
                                stopCoordinates.lastIndex -> "#C62828"
                                else -> "#1976D2"
                            }
                            val radius = if (idx == 0 || idx == stopCoordinates.lastIndex) 7.0f else 4.5f
                            Feature.fromGeometry(Point.fromLngLat(coord.longitude, coord.latitude)).apply {
                                addStringProperty("stop_color", color)
                                addNumberProperty("stop_radius", radius)
                            }
                        }

                        val stopsSourceId = "line-stops-source"
                        val stopsLayerId = "line-stops-layer"
                        if (style.getLayer(stopsLayerId) != null) style.removeLayer(stopsLayerId)
                        if (style.getSource(stopsSourceId) != null) style.removeSource(stopsSourceId)

                        style.addSource(GeoJsonSource(stopsSourceId, FeatureCollection.fromFeatures(stopFeatures)))
                        style.addLayer(
                            CircleLayer(stopsLayerId, stopsSourceId).withProperties(
                                circleColor(Expression.get("stop_color")),
                                circleRadius(Expression.get("stop_radius")),
                                circleStrokeColor("#FFFFFF"),
                                circleStrokeWidth(1.5f)
                            )
                        )
                    }
                }
            }
        }
    }

    if (isMapFullScreen && selectedLine != null && mapStorage.isMapAvailable()) {
        Box(modifier = Modifier.fillMaxSize()) {
            OfflineMapView(
                pmtilesFile = mapStorage.getMapFile(),
                modifier = Modifier.fillMaxSize(),
                onMapReady = renderLineOnMap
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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(sectionSpacing)
    ) {
        SearchScreenTopHeader(
            title = if (selectedLine == null) {
                stringResource(R.string.ui_44a8a7)
            } else {
                stringResource(R.string.ui_e041ba, selectedLine!!.lineNumber)
            },
            onBack = onBack
        )

        if (selectedLine == null) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
                label = { Text(stringResource(R.string.ui_6bba92)) },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) { Text("✕") }
                    }
                }
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = cityFilter,
                    onValueChange = { cityFilter = it },
                    modifier = Modifier.weight(1f).height(56.dp),
                    placeholder = { Text(stringResource(R.string.ui_42aa26), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    trailingIcon = {
                        if (cityFilter.isNotEmpty()) {
                            IconButton(onClick = { cityFilter = "" }, modifier = Modifier.size(24.dp)) {
                                Text("✕", fontSize = 11.sp)
                            }
                        }
                    }
                )

                val selectedOperatorLabel = OperatorTheme.ALL_OPERATORS
                    .firstOrNull { it.dbFilter == agencyFilter }
                    ?.let { stringResource(it.labelRes) }
                    ?: agencyFilter.ifBlank { stringResource(R.string.line_operator_dropdown_hint) }

                Box(modifier = Modifier.weight(1f).height(56.dp)) {
                    OutlinedButton(
                        onClick = { showAgencyDropdown = true },
                        modifier = Modifier.fillMaxSize(),
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = selectedOperatorLabel,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            if (agencyFilter.isNotBlank()) {
                                Text("✕", fontSize = 12.sp, modifier = Modifier.clickable { agencyFilter = "" })
                            }
                        }
                    }

                    DropdownMenu(
                        expanded = showAgencyDropdown,
                        onDismissRequest = { showAgencyDropdown = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.ui_f7a127), fontWeight = FontWeight.Bold) },
                            onClick = {
                                agencyFilter = ""
                                showAgencyDropdown = false
                            }
                        )
                        OperatorTheme.ALL_OPERATORS.forEach { op ->
                            DropdownMenuItem(
                                text = { Text(stringResource(op.labelRes), fontSize = 13.sp) },
                                onClick = {
                                    agencyFilter = op.dbFilter
                                    showAgencyDropdown = false
                                }
                            )
                        }
                    }
                }
            }

            if (query.isBlank() && searchHistory.isNotEmpty()) {
                Text(stringResource(R.string.ui_d7aedf), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    searchHistory.forEach { item ->
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                            modifier = Modifier
                                .combinedClickable(
                                    onClick = {
                                        query = item
                                        keyboardController?.hide()
                                    },
                                    onLongClick = { historyItemToDelete = item }
                                )
                                .padding(2.dp)
                        ) {
                            Text(stringResource(R.string.ui_e041ba, item), modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp), fontSize = 12.sp)
                        }
                    }
                }
            }

            fun formatDirectionText(line: TransitRepository.TransitLine, isUrban: Boolean): String {
                val orig = if (isUrban || line.originCity.isBlank() || line.originName.contains(line.originCity)) {
                    line.originName.ifBlank { line.name }
                } else {
                    "${line.originName} - ${line.originCity}"
                }

                val dest = if (isUrban || line.destinationCity.isBlank() || line.destinationName.contains(line.destinationCity)) {
                    line.destinationName
                } else {
                    "${line.destinationName} - ${line.destinationCity}"
                }

                return if (dest.isNotBlank()) {
                    context.getString(R.string.line_from_to_format, bidi(orig), bidi(dest))
                } else {
                    orig
                }
            }

            groupedLines.forEach { group ->
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = cardVerticalPad),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(
                        width = if (highContrast) 2.2.dp else 1.8.dp,
                        color = MaterialTheme.colorScheme.primary.copy(alpha = if (highContrast) 0.55f else 0.35f)
                    ),
                    elevation = CardDefaults.cardElevation(defaultElevation = 3.dp)
                ) {
                    Column {
                        FlowRow(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.08f))
                                .padding(horizontal = 12.dp, vertical = headerPadV),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            itemVerticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                TransitLineBadge(lineNumber = group.lineNumber, agencyName = group.agencyName)
                                Text(
                                    text = group.agencyName,
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            if (group.alternativeLabel.isNotBlank() || group.cityHeader.isNotBlank()) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                    itemVerticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (group.alternativeLabel.isNotBlank()) {
                                        Surface(
                                            shape = RoundedCornerShape(10.dp),
                                            color = MaterialTheme.colorScheme.secondary.copy(alpha = 0.16f)
                                        ) {
                                            Text(
                                                text = group.alternativeLabel,
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = MaterialTheme.colorScheme.secondary,
                                                maxLines = 1,
                                                softWrap = false,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                    if (group.cityHeader.isNotBlank()) {
                                        Text(
                                            text = group.cityHeader,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 13.sp,
                                            color = MaterialTheme.colorScheme.primary,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    SearchHistoryHelper.addHistory(context, "line_history", group.lineNumber)
                                    isAllAlternativesMode = true
                                    showMinorAlternatives = false
                                    manualSubVariantId = null
                                    userPickedStopInList = false
                                    selectedStopSequenceIndex = 0
                                    selectedStopId = null
                                    pendingSelectNextTripForStop = false
                                    selectedTripIdForTimeline = null
                                    selectedTripRouteId = null
                                    tripSelectionVersion++
                                    selectedRouteId = group.forwardLine.routeId
                                    selectedLine = group.forwardLine
                                }
                                .padding(directionRowPad),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 6.dp)) {
                                Text(
                                    text = OperatorTheme.buildFromToAnnotatedText(
                                        formatDirectionText(group.forwardLine, group.isUrban)
                                    ),
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.5.sp
                                )
                            }
                            Text(dirArrow, fontSize = 16.sp, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                        }

                        if (group.backwardLine != null) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        SearchHistoryHelper.addHistory(context, "line_history", group.lineNumber)
                                        isAllAlternativesMode = true
                                        showMinorAlternatives = false
                                        manualSubVariantId = null
                                        userPickedStopInList = false
                                        selectedStopSequenceIndex = 0
                                        selectedStopId = null
                                        pendingSelectNextTripForStop = false
                                        selectedTripIdForTimeline = null
                                        selectedTripRouteId = null
                                        tripSelectionVersion++
                                        selectedRouteId = group.backwardLine.routeId
                                        selectedLine = group.backwardLine
                                    }
                                    .padding(directionRowPad),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 6.dp)) {
                                    Text(
                                        text = OperatorTheme.buildFromToAnnotatedText(
                                            formatDirectionText(group.backwardLine, group.isUrban)
                                        ),
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 13.5.sp
                                    )
                                }
                                Text(dirArrow, fontSize = 16.sp, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
        } else {
            val baseLine = selectedLine!!
            val cardLine = displayedLineForCard ?: baseLine
            val ctx = detailsContext
            val oppRouteId = if (isAllAlternativesMode && ctx != null) {
                ctx.alternatives.getOrNull(ctx.activeAlternativeIndex)?.oppositeRouteIds?.firstOrNull()
                    ?: ctx.alternatives.firstNotNullOfOrNull { it.oppositeRouteIds.firstOrNull() }
            } else {
                ctx?.oppositeRouteIds?.firstOrNull()
            }

            val normOrigCity = OperatorTheme.normalizeHebrew(cardLine.originCity)
            val normDestCity = OperatorTheme.normalizeHebrew(cardLine.destinationCity)
            val isUrbanLine = cardLine.originCity.isNotBlank() && cardLine.destinationCity.isNotBlank() &&
                (normOrigCity == normDestCity || normOrigCity.contains(normDestCity) || normDestCity.contains(normOrigCity))

            val detailsCardBorder = BorderStroke(
                width = if (highContrast) 1.5.dp else 1.dp,
                color = MaterialTheme.colorScheme.primary.copy(alpha = if (highContrast) 0.40f else 0.15f)
            )

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = detailsCardBorder,
                elevation = CardDefaults.cardElevation(2.dp)
            ) {
                Column(modifier = Modifier.padding(cardPad), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        itemVerticalAlignment = Alignment.CenterVertically
                    ) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            itemVerticalAlignment = Alignment.CenterVertically
                        ) {
                            TransitLineBadge(lineNumber = cardLine.lineNumber, agencyName = cardLine.agencyName)
                            Text(
                                text = cardLine.agencyName,
                                fontWeight = FontWeight.Medium,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )

                            val topCityLabel = if (isUrbanLine || cardLine.destinationCity.isBlank()) {
                                cardLine.originCity.ifBlank { cardLine.destinationCity }
                            } else {
                                stringResource(
                                    R.string.line_from_to_format,
                                    bidi(cardLine.originCity),
                                    bidi(cardLine.destinationCity)
                                )
                            }

                            if (topCityLabel.isNotBlank()) {
                                Text(
                                    text = OperatorTheme.buildFromToAnnotatedText("• $topCityLabel"),
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            val isCircularDisplayed = ctx?.isCircular ?: repository.isCircularLine(cardLine)
                            if (isCircularDisplayed) {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.secondary.copy(alpha = 0.15f)
                                ) {
                                    Text(
                                        text = stringResource(R.string.line_circular),
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.secondary,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                    )
                                }
                            }
                        }

                        if (oppRouteId != null) {
                            FilledTonalButton(
                                onClick = {
                                    isAllAlternativesMode = true
                                    showMinorAlternatives = false
                                    manualSubVariantId = null
                                    userPickedStopInList = false
                                    selectedStopSequenceIndex = 0
                                    selectedStopId = null
                                    pendingSelectNextTripForStop = false
                                    selectedTripIdForTimeline = null
                                    selectedTripRouteId = null
                                    tripSelectionVersion++
                                    selectedRouteId = oppRouteId
                                },
                                shape = RoundedCornerShape(20.dp),
                                modifier = Modifier
                                    .height(34.dp)
                                    .defaultMinSize(minWidth = 108.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.ui_97a025),
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }

                    val originFull = if (!isUrbanLine && cardLine.originCity.isNotBlank() && !cardLine.originName.contains(cardLine.originCity)) {
                        "${cardLine.originName} - ${cardLine.originCity}"
                    } else {
                        cardLine.originName
                    }

                    val destFull = if (!isUrbanLine && cardLine.destinationCity.isNotBlank() && !cardLine.destinationName.contains(cardLine.destinationCity)) {
                        "${cardLine.destinationName} - ${cardLine.destinationCity}"
                    } else {
                        cardLine.destinationName
                    }

                    val mainHeading = if (destFull.isNotBlank()) {
                        stringResource(R.string.line_from_to_format, bidi(originFull), bidi(destFull))
                    } else {
                        originFull
                    }

                    Text(
                        text = OperatorTheme.buildFromToAnnotatedText(mainHeading),
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.5.sp
                    )
                    Text(stringResource(R.string.ui_e0e1dc, currentStops.size), fontSize = 12.sp, color = MaterialTheme.colorScheme.outline)

                    // בורר מאוחד יחיד לחלופות ולוריאציות זמנים (ברירת מחדל: לפי שעה - הכל)
                    if (ctx != null && (ctx.alternatives.size > 1 || ctx.subVariants.size > 1)) {
                        val mainAlternatives = ctx.alternatives.filter { !it.isMinor }
                            .ifEmpty { ctx.alternatives }
                        val minorAlternatives = if (ctx.alternatives.any { !it.isMinor }) {
                            ctx.alternatives.filter { it.isMinor }
                        } else {
                            emptyList()
                        }
                        val activeAltIsMinor = !isAllAlternativesMode &&
                            ctx.alternatives.getOrNull(ctx.activeAlternativeIndex)?.isMinor == true
                        val expandMinorChips = showMinorAlternatives || activeAltIsMinor

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            itemVerticalAlignment = Alignment.CenterVertically
                        ) {
                            FilterChip(
                                selected = isAllAlternativesMode && manualSubVariantId == null,
                                onClick = {
                                    isAllAlternativesMode = true
                                    manualSubVariantId = null
                                    userPickedStopInList = false
                                    selectedStopSequenceIndex = 0
                                    selectedStopId = null
                                    pendingSelectNextTripForStop = false
                                    selectedTripIdForTimeline = null
                                    selectedTripRouteId = null
                                    tripSelectionVersion++
                                },
                                label = {
                                    Text(
                                        text = stringResource(R.string.line_all_auto_by_time),
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                },
                                shape = RoundedCornerShape(16.dp),
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.20f),
                                    selectedLabelColor = MaterialTheme.colorScheme.primary
                                )
                            )

                            if (ctx.alternatives.size > 1) {
                                mainAlternatives.forEach { alt ->
                                    val altIdx = ctx.alternatives.indexOf(alt)
                                    val selected = !isAllAlternativesMode && ctx.activeAlternativeIndex == altIdx && manualSubVariantId == null
                                    val altChipText = formatAlternativeChipLabel(alt)
                                    FilterChip(
                                        selected = selected,
                                        onClick = {
                                            isAllAlternativesMode = false
                                            manualSubVariantId = null
                                            userPickedStopInList = false
                                            selectedStopSequenceIndex = 0
                                            selectedStopId = null
                                            pendingSelectNextTripForStop = false
                                            selectedTripIdForTimeline = null
                                            selectedTripRouteId = null
                                            tripSelectionVersion++
                                            selectedRouteId = alt.primaryLine.routeId
                                            selectedLine = alt.primaryLine
                                        },
                                        label = {
                                            Text(
                                                text = altChipText,
                                                fontSize = 11.5.sp,
                                                fontWeight = FontWeight.Bold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        },
                                        shape = RoundedCornerShape(16.dp),
                                        colors = FilterChipDefaults.filterChipColors(
                                            selectedContainerColor = MaterialTheme.colorScheme.secondary.copy(alpha = 0.22f),
                                            selectedLabelColor = MaterialTheme.colorScheme.secondary
                                        )
                                    )
                                }

                                if (expandMinorChips) {
                                    minorAlternatives.forEach { alt ->
                                        val altIdx = ctx.alternatives.indexOf(alt)
                                        val selected = !isAllAlternativesMode && ctx.activeAlternativeIndex == altIdx && manualSubVariantId == null
                                        val altChipText = formatAlternativeChipLabel(alt)
                                        FilterChip(
                                            selected = selected,
                                            onClick = {
                                                isAllAlternativesMode = false
                                                manualSubVariantId = null
                                                userPickedStopInList = false
                                                selectedStopSequenceIndex = 0
                                                selectedStopId = null
                                                pendingSelectNextTripForStop = false
                                                selectedTripIdForTimeline = null
                                                selectedTripRouteId = null
                                                tripSelectionVersion++
                                                selectedRouteId = alt.primaryLine.routeId
                                                selectedLine = alt.primaryLine
                                            },
                                            label = {
                                                Text(
                                                    text = altChipText,
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            },
                                            shape = RoundedCornerShape(16.dp),
                                            colors = FilterChipDefaults.filterChipColors(
                                                selectedContainerColor = MaterialTheme.colorScheme.secondary.copy(alpha = 0.22f),
                                                selectedLabelColor = MaterialTheme.colorScheme.secondary
                                            )
                                        )
                                    }
                                }

                                if (minorAlternatives.isNotEmpty()) {
                                    OutlinedButton(
                                        onClick = { showMinorAlternatives = !showMinorAlternatives },
                                        shape = RoundedCornerShape(16.dp),
                                        modifier = Modifier.height(32.dp),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                                    ) {
                                        Text(
                                            text = if (expandMinorChips && !activeAltIsMinor) {
                                                stringResource(R.string.line_hide_more_alternatives)
                                            } else {
                                                stringResource(R.string.line_more_alternatives, minorAlternatives.size)
                                            },
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                }
                            }

                            if (!isAllAlternativesMode && ctx.subVariants.size > 1) {
                                ctx.subVariants.forEach { sub ->
                                    FilterChip(
                                        selected = manualSubVariantId == sub.routeId,
                                        onClick = {
                                            manualSubVariantId = sub.routeId
                                            selectedStopSequenceIndex = 0
                                            selectedStopId = null
                                            pendingSelectNextTripForStop = false
                                            userPickedStopInList = false
                                            selectedTripIdForTimeline = null
                                            selectedTripRouteId = sub.routeId
                                            tripSelectionVersion++
                                        },
                                        label = { Text(sub.label, fontSize = 11.sp, maxLines = 1, softWrap = false) },
                                        shape = RoundedCornerShape(14.dp)
                                    )
                                }
                            }

                            OutlinedButton(
                                onClick = { showDifferencesDialog = true },
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.height(32.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                            ) {
                                Text(stringResource(R.string.ui_e0fd56), fontSize = 11.sp, maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = detailsCardBorder,
                elevation = CardDefaults.cardElevation(2.dp)
            ) {
                Column(modifier = Modifier.padding(cardPad), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.ui_35311b), fontWeight = FontWeight.Bold, fontSize = 15.sp, color = MaterialTheme.colorScheme.primary)

                    val info = nextDepartureInfo
                    if (info != null) {
                        val nowLocal = TransitScheduleRepository.nowIsrael()
                        when {
                            !info.activeToday -> {
                                Text(
                                    text = stringResource(R.string.ui_c5b4fc),
                                    color = MaterialTheme.colorScheme.error,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp
                                )
                                if (info.nextDepartureAt != null && info.nextDayOfWeek != null) {
                                    Text(
                                        text = stringResource(
                                            R.string.ui_502837,
                                            dayOfWeekDisplayName(context, info.nextDayOfWeek),
                                            info.nextDepartureAt.format(timeFormatter)
                                        ),
                                        color = Color(0xFF2E7D32),
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 12.5.sp
                                    )
                                }
                            }
                            info.todayServiceEnded -> {
                                Text(
                                    text = stringResource(R.string.ui_cd332d),
                                    color = MaterialTheme.colorScheme.error,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp
                                )
                                if (info.nextDepartureAt != null) {
                                    val whenText = if (info.isTomorrow) {
                                        stringResource(R.string.common_tomorrow)
                                    } else {
                                        info.nextDayOfWeek?.let { dayOfWeekDisplayName(context, it) }
                                            ?: stringResource(R.string.common_tomorrow)
                                    }
                                    Text(
                                        text = stringResource(R.string.ui_4eb8de, whenText, info.nextDepartureAt.format(timeFormatter)),
                                        color = Color(0xFF2E7D32),
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 12.5.sp
                                    )
                                }
                            }
                            info.nextDepartureAt != null -> {
                                val diffMin = Duration.between(nowLocal, info.nextDepartureAt).toMinutes().coerceAtLeast(0)
                                Text(
                                    text = stringResource(
                                        R.string.ui_a977f3,
                                        info.nextDepartureAt.format(timeFormatter),
                                        formatWaitDuration(context, diffMin)
                                    ),
                                    color = Color(0xFF2E7D32),
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 12.5.sp
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(4.dp))

                    val boardingBorderColor = Color(0xFF2E7D32)
                    val dropOffBorderColor = Color(0xFFC62828)

                    val nowLocalForStops = TransitScheduleRepository.nowIsrael()
                    val nowServiceDateForStops = scheduleRepo.currentServiceDate(nowLocalForStops)
                    val nowServiceSecondsForStops = if (nowLocalForStops.hour < 4) {
                        nowLocalForStops.toLocalTime().toSecondOfDay() + 86400
                    } else {
                        nowLocalForStops.toLocalTime().toSecondOfDay()
                    }
                    val isViewingTodayForStops = isTodayMode || selectedDayOfWeek == nowServiceDateForStops.dayOfWeek
                    val selectedTripDep = dailyDepartures.firstOrNull { it.tripId == selectedTripIdForTimeline }
                    val selectedTripHasStarted = isViewingTodayForStops &&
                        selectedTripDep != null &&
                        selectedTripDep.departureSeconds < nowServiceSecondsForStops

                    val finalDropOffGroupStart = remember(currentStops) {
                        currentStops.indexOfLast { it.pickupAllowed } + 1
                    }

                    currentStops.forEachIndexed { idx, st ->
                        val isSelected = if (userPickedStopInList && selectedStopId != null) {
                            st.stopId == selectedStopId
                        } else {
                            selectedStopSequenceIndex == idx
                        }
                        val stopTime = tripStopTimesMap[idx] ?: ""
                        val stopTimeServiceSec = parseServiceTimeSeconds(stopTime)
                        val isStopPassed = selectedTripHasStarted &&
                            stopTimeServiceSec != null &&
                            stopTimeServiceSec < nowServiceSecondsForStops

                        val showDropOffDivider = idx == finalDropOffGroupStart &&
                            idx < currentStops.lastIndex &&
                            !st.pickupAllowed

                        if (showDropOffDivider) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                HorizontalDivider(
                                    modifier = Modifier.weight(1f),
                                    color = dropOffBorderColor.copy(alpha = 0.35f)
                                )
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = dropOffBorderColor.copy(alpha = 0.10f),
                                    border = BorderStroke(1.dp, dropOffBorderColor.copy(alpha = 0.35f))
                                ) {
                                    Text(
                                        text = stringResource(R.string.line_drop_off_only),
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = dropOffBorderColor,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                    )
                                }
                                HorizontalDivider(
                                    modifier = Modifier.weight(1f),
                                    color = dropOffBorderColor.copy(alpha = 0.35f)
                                )
                            }
                        }

                        val isFirstStop = idx == 0
                        val isLastStop = idx == currentStops.lastIndex
                        val circleBorderColor = when {
                            isFirstStop -> boardingBorderColor
                            isLastStop -> dropOffBorderColor
                            !st.pickupAllowed && st.dropOffAllowed -> dropOffBorderColor
                            st.pickupAllowed && !st.dropOffAllowed -> boardingBorderColor
                            else -> null
                        }

                        val circleModifier = Modifier
                            .size(26.dp)
                            .background(
                                when {
                                    isSelected -> MaterialTheme.colorScheme.primary
                                    isStopPassed -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                                    else -> MaterialTheme.colorScheme.surfaceVariant
                                },
                                CircleShape
                            )
                            .let { base ->
                                if (circleBorderColor != null) {
                                    base.border(
                                        2.dp,
                                        if (isStopPassed && !isSelected) circleBorderColor.copy(alpha = 0.45f) else circleBorderColor,
                                        CircleShape
                                    )
                                } else {
                                    base
                                }
                            }
                            .clickable {
                                selectedStopSequenceIndex = idx
                                selectedStopId = st.stopId
                                userPickedStopInList = true
                                pendingSelectNextTripForStop = true
                            }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Box(
                                modifier = circleModifier,
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    if (isStopPassed && !isSelected) "✓" else "${idx + 1}",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    softWrap = false,
                                    color = when {
                                        isSelected -> Color.White
                                        isStopPassed -> MaterialTheme.colorScheme.outline
                                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                )
                            }
                            Text(
                                text = st.name,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                fontSize = 13.sp,
                                color = if (isStopPassed && !isSelected) MaterialTheme.colorScheme.outline else Color.Unspecified,
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable { clickedStopForAction = st }
                            )
                            if (stopTime.isNotBlank()) {
                                Text(
                                    text = stopTime,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    softWrap = false,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                    color = when {
                                        isSelected -> MaterialTheme.colorScheme.primary
                                        isStopPassed -> MaterialTheme.colorScheme.outline.copy(alpha = 0.75f)
                                        else -> MaterialTheme.colorScheme.outline
                                    }
                                )
                            }
                        }
                    }
                }
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = detailsCardBorder,
                elevation = CardDefaults.cardElevation(2.dp)
            ) {
                Column(modifier = Modifier.padding(cardPad), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.ui_5de725), fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        FilterChip(
                            selected = isTodayMode,
                            onClick = {
                                isTodayMode = true
                                selectedDayOfWeek = scheduleRepo.currentServiceDate().dayOfWeek
                            },
                            label = { Text(stringResource(R.string.ui_71958d), fontSize = 12.sp, maxLines = 1, softWrap = false) },
                            shape = RoundedCornerShape(20.dp)
                        )
                        FilterChip(
                            selected = !isTodayMode,
                            onClick = { showDayPickerDialog = true },
                            label = {
                                Text(
                                    text = if (isTodayMode) {
                                        stringResource(R.string.ui_4b545f)
                                    } else {
                                        "${dayOfWeekDisplayName(context, selectedDayOfWeek)} ▾"
                                    },
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            },
                            shape = RoundedCornerShape(20.dp)
                        )
                    }

                    if (dailyDepartures.isEmpty()) {
                        Text(
                            text = stringResource(R.string.ui_c5b4fc),
                            color = MaterialTheme.colorScheme.error,
                            fontWeight = FontWeight.Medium,
                            fontSize = 13.sp
                        )
                    } else {
                        val nowLocal = TransitScheduleRepository.nowIsrael()
                        val nowServiceDate = scheduleRepo.currentServiceDate(nowLocal)
                        val nowServiceSeconds = if (nowLocal.hour < 4) {
                            nowLocal.toLocalTime().toSecondOfDay() + 86400
                        } else {
                            nowLocal.toLocalTime().toSecondOfDay()
                        }
                        val isViewingToday = isTodayMode || selectedDayOfWeek == nowServiceDate.dayOfWeek
                        val primaryRouteIdForSchedule = ctx?.alternatives?.firstOrNull { !it.isMinor }?.primaryLine?.routeId
                            ?: ctx?.alternatives?.firstOrNull()?.primaryLine?.routeId
                            ?: baseLine.routeId
                        val hasAltDeparturesInSchedule = isAllAlternativesMode &&
                            dailyDepartures.any { it.routeId != primaryRouteIdForSchedule }

                        if (hasAltDeparturesInSchedule) {
                            Text(
                                text = stringResource(R.string.line_schedule_alt_legend),
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.secondary,
                                fontWeight = FontWeight.Medium
                            )
                        }

                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            dailyDepartures.forEach { dep ->
                                val isSpecial = dep.isLastFridayTrip || dep.isFirstSaturdayTrip
                                val isCurrentTrip = dep.tripId == selectedTripIdForTimeline
                                val isFinishedTrip = isViewingToday && (
                                    if (dep.endSeconds != null) {
                                        dep.endSeconds < nowServiceSeconds
                                    } else {
                                        dep.departureSeconds < nowServiceSeconds
                                    }
                                )
                                val isAltVariantTrip = hasAltDeparturesInSchedule && dep.routeId != primaryRouteIdForSchedule

                                val backgroundColor = when {
                                    isCurrentTrip -> MaterialTheme.colorScheme.primary
                                    isFinishedTrip -> Color.Transparent
                                    isSpecial -> Color(0xFFF57F17).copy(alpha = 0.20f)
                                    else -> MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)
                                }

                                val borderModifier = if (isFinishedTrip && !isCurrentTrip) {
                                    Modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp))
                                } else Modifier

                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = backgroundColor,
                                    modifier = Modifier
                                        .then(borderModifier)
                                        .padding(1.dp)
                                        .clickable(enabled = !isFinishedTrip) {
                                            selectedTripIdForTimeline = dep.tripId
                                            selectedTripRouteId = dep.routeId
                                        }
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.5.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                                    ) {
                                        if (isAltVariantTrip) {
                                            Box(
                                                modifier = Modifier
                                                    .size(5.dp)
                                                    .background(
                                                        color = if (isCurrentTrip) Color.White else MaterialTheme.colorScheme.secondary,
                                                        shape = CircleShape
                                                    )
                                            )
                                        }
                                        Text(
                                            text = dep.departureAt.format(timeFormatter),
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                            softWrap = false,
                                            fontWeight = if (isCurrentTrip) FontWeight.Bold else FontWeight.Medium,
                                            color = when {
                                                isCurrentTrip -> Color.White
                                                isFinishedTrip -> MaterialTheme.colorScheme.outline
                                                isSpecial -> Color(0xFFE65100)
                                                else -> MaterialTheme.colorScheme.onSurface
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (mapStorage.isMapAvailable()) {
                var lineMapInstance by remember { mutableStateOf<MapLibreMap?>(null) }

                LaunchedEffect(lineMapInstance, currentStops, activeVariant?.patternId) {
                    if (lineMapInstance != null && currentStops.size >= 2) {
                        renderLineOnMap(lineMapInstance!!)
                    }
                }

                Card(
                    modifier = Modifier.fillMaxWidth().height(200.dp),
                    shape = RoundedCornerShape(14.dp),
                    border = detailsCardBorder
                ) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        OfflineMapView(
                            pmtilesFile = mapStorage.getMapFile(),
                            modifier = Modifier.fillMaxSize(),
                            onMapReady = { map ->
                                lineMapInstance = map
                                renderLineOnMap(map)
                            }
                        )
                        FilledTonalButton(
                            onClick = { isMapFullScreen = true },
                            modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Text(stringResource(R.string.ui_401142), fontSize = 11.sp, maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }
    }
}
