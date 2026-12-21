
package il.co.israeltransit.offline

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import il.co.israeltransit.offline.database.TransitDatabase
import il.co.israeltransit.offline.database.TransitRepository
import il.co.israeltransit.offline.maps.AddressSearchRepository
import il.co.israeltransit.offline.maps.OfflineMapStorage
import il.co.israeltransit.offline.maps.TransitMapScreen
import il.co.israeltransit.offline.maps.TransitMyLocationControl
import il.co.israeltransit.offline.routing.GraphHopperWalkingRouter
import il.co.israeltransit.offline.routing.TransitRouteEngine
import il.co.israeltransit.offline.schedule.TransitScheduleRepository
import il.co.israeltransit.offline.ui.OperatorTheme
import il.co.israeltransit.offline.ui.TransitLineBadge
import il.co.israeltransit.offline.ui.WalkingPersonIcon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.roundToInt

private data class PlannerSavedStop(
    val stopId: String,
    val stopName: String,
    val customName: String,
    val stopCode: String = stopId
)

private enum class SearchCategoryFilter(@StringRes val labelRes: Int) {
    ALL(R.string.planner_filter_all),
    BUS(R.string.planner_filter_bus),
    LIGHT_RAIL(R.string.planner_filter_light_rail),
    RAIL(R.string.planner_filter_rail),
    PLACE(R.string.planner_filter_place),
    STREET(R.string.planner_filter_street)
}

private val NullableTransitStopSaver = Saver<TransitRepository.TransitStop?, String>(
    save = { stop ->
        if (stop == null) ""
        else JSONObject().apply {
            put("stopId", stop.stopId)
            put("name", stop.name)
            if (stop.latitude != null) put("lat", stop.latitude)
            if (stop.longitude != null) put("lon", stop.longitude)
            put("stopCode", stop.stopCode)
            if (stop.customName != null) put("customName", stop.customName)
            put("kind", stop.transportKind.name)
        }.toString()
    },
    restore = { raw ->
        if (raw.isBlank()) null
        else try {
            val obj = JSONObject(raw)
            val kind = try {
                TransitRepository.StopTransportKind.valueOf(
                    obj.optString("kind", TransitRepository.StopTransportKind.BUS.name)
                )
            } catch (_: Exception) {
                TransitRepository.StopTransportKind.BUS
            }
            TransitRepository.TransitStop(
                stopId = obj.getString("stopId"),
                name = obj.optString("name"),
                latitude = if (obj.has("lat") && !obj.isNull("lat")) obj.getDouble("lat") else null,
                longitude = if (obj.has("lon") && !obj.isNull("lon")) obj.getDouble("lon") else null,
                stopCode = obj.optString("stopCode"),
                customName = if (obj.has("customName") && !obj.isNull("customName")) obj.optString("customName") else null,
                transportKind = kind
            )
        } catch (_: Exception) {
            null
        }
    }
)

private val LocalDateTimeSaver = Saver<LocalDateTime, String>(
    save = { it.toString() },
    restore = { raw ->
        try {
            LocalDateTime.parse(raw)
        } catch (_: Exception) {
            TransitRouteEngine.nowIsrael()
        }
    }
)

private val RouteTimeModeSaver = Saver<RouteTimeMode, String>(
    save = { it.name },
    restore = { raw ->
        try {
            RouteTimeMode.valueOf(raw)
        } catch (_: Exception) {
            RouteTimeMode.NOW
        }
    }
)

private val NullableJourneySaver = Saver<TransitRouteEngine.Journey?, String>(
    save = { j ->
        if (j == null) ""
        else JSONObject().apply {
            put("dep", j.departureAt.toString())
            put("arr", j.arrivalAt.toString())
            put("dur", j.durationMinutes)
            put("tr", j.transfers)
            j.initialWalk?.let { iw ->
                put("iw", JSONObject().apply {
                    put("fromName", iw.fromName)
                    put("fromLat", iw.fromLat)
                    put("fromLon", iw.fromLon)
                    put("toStopId", iw.toStopId)
                    put("toStopName", iw.toStopName)
                    if (iw.toLat != null) put("toLat", iw.toLat)
                    if (iw.toLon != null) put("toLon", iw.toLon)
                    put("dist", iw.distanceMeters)
                    put("mins", iw.walkMinutes)
                    put("toStopCode", iw.toStopCode)
                })
            }
            j.finalWalk?.let { fw ->
                put("fw", JSONObject().apply {
                    put("fromStopId", fw.fromStopId)
                    put("fromStopName", fw.fromStopName)
                    if (fw.fromLat != null) put("fromLat", fw.fromLat)
                    if (fw.fromLon != null) put("fromLon", fw.fromLon)
                    put("toStopId", fw.toStopId)
                    put("toStopName", fw.toStopName)
                    if (fw.toLat != null) put("toLat", fw.toLat)
                    if (fw.toLon != null) put("toLon", fw.toLon)
                    put("dist", fw.distanceMeters)
                    put("mins", fw.walkMinutes)
                    put("fromStopCode", fw.fromStopCode)
                    put("toStopCode", fw.toStopCode)
                })
            }
            val legsArr = JSONArray()
            j.legs.forEach { leg ->
                legsArr.put(JSONObject().apply {
                    put("tripId", leg.tripId)
                    put("routeId", leg.routeId)
                    put("lineNumber", leg.lineNumber)
                    put("lineName", leg.lineName)
                    put("agencyName", leg.agencyName)
                    put("headsign", leg.headsign)
                    put("fromStopId", leg.fromStopId)
                    put("fromStopName", leg.fromStopName)
                    if (leg.fromLat != null) put("fromLat", leg.fromLat)
                    if (leg.fromLon != null) put("fromLon", leg.fromLon)
                    put("toStopId", leg.toStopId)
                    put("toStopName", leg.toStopName)
                    if (leg.toLat != null) put("toLat", leg.toLat)
                    if (leg.toLon != null) put("toLon", leg.toLon)
                    put("dep", leg.departureAt.toString())
                    put("arr", leg.arrivalAt.toString())
                    put("isRail", leg.isRail)
                    put("isHeavyRail", leg.isHeavyRail)
                    put("fromStopCode", leg.fromStopCode)
                    put("toStopCode", leg.toStopCode)
                })
            }
            put("legs", legsArr)
            val twObj = JSONObject()
            j.transferWalks.forEach { (idx, tw) ->
                twObj.put(idx.toString(), JSONObject().apply {
                    put("fromStopId", tw.fromStopId)
                    put("fromStopName", tw.fromStopName)
                    if (tw.fromLat != null) put("fromLat", tw.fromLat)
                    if (tw.fromLon != null) put("fromLon", tw.fromLon)
                    put("toStopId", tw.toStopId)
                    put("toStopName", tw.toStopName)
                    if (tw.toLat != null) put("toLat", tw.toLat)
                    if (tw.toLon != null) put("toLon", tw.toLon)
                    put("dist", tw.distanceMeters)
                    put("mins", tw.walkMinutes)
                    put("fromStopCode", tw.fromStopCode)
                    put("toStopCode", tw.toStopCode)
                })
            }
            put("tw", twObj)
        }.toString()
    },
    restore = { raw ->
        if (raw.isBlank()) null
        else try {
            val obj = JSONObject(raw)
            val iw = obj.optJSONObject("iw")?.let { w ->
                TransitRouteEngine.InitialWalk(
                    fromName = w.optString("fromName"),
                    fromLat = w.getDouble("fromLat"),
                    fromLon = w.getDouble("fromLon"),
                    toStopId = w.optString("toStopId"),
                    toStopName = w.optString("toStopName"),
                    toLat = if (w.has("toLat") && !w.isNull("toLat")) w.getDouble("toLat") else null,
                    toLon = if (w.has("toLon") && !w.isNull("toLon")) w.getDouble("toLon") else null,
                    distanceMeters = w.getDouble("dist"),
                    walkMinutes = w.getLong("mins"),
                    toStopCode = w.optString("toStopCode", "")
                )
            }
            val fw = obj.optJSONObject("fw")?.let { w ->
                TransitRouteEngine.FinalWalk(
                    fromStopId = w.optString("fromStopId"),
                    fromStopName = w.optString("fromStopName"),
                    fromLat = if (w.has("fromLat") && !w.isNull("fromLat")) w.getDouble("fromLat") else null,
                    fromLon = if (w.has("fromLon") && !w.isNull("fromLon")) w.getDouble("fromLon") else null,
                    toStopId = w.optString("toStopId"),
                    toStopName = w.optString("toStopName"),
                    toLat = if (w.has("toLat") && !w.isNull("toLat")) w.getDouble("toLat") else null,
                    toLon = if (w.has("toLon") && !w.isNull("toLon")) w.getDouble("toLon") else null,
                    distanceMeters = w.getDouble("dist"),
                    walkMinutes = w.getLong("mins"),
                    fromStopCode = w.optString("fromStopCode", ""),
                    toStopCode = w.optString("toStopCode", "")
                )
            }
            val legsArr = obj.getJSONArray("legs")
            val legs = buildList {
                for (i in 0 until legsArr.length()) {
                    val l = legsArr.getJSONObject(i)
                    add(
                        TransitRouteEngine.RouteLeg(
                            tripId = l.optString("tripId"),
                            routeId = l.optString("routeId"),
                            lineNumber = l.optString("lineNumber"),
                            lineName = l.optString("lineName"),
                            agencyName = l.optString("agencyName"),
                            headsign = l.optString("headsign"),
                            fromStopId = l.optString("fromStopId"),
                            fromStopName = l.optString("fromStopName"),
                            fromLat = if (l.has("fromLat") && !l.isNull("fromLat")) l.getDouble("fromLat") else null,
                            fromLon = if (l.has("fromLon") && !l.isNull("fromLon")) l.getDouble("fromLon") else null,
                            toStopId = l.optString("toStopId"),
                            toStopName = l.optString("toStopName"),
                            toLat = if (l.has("toLat") && !l.isNull("toLat")) l.getDouble("toLat") else null,
                            toLon = if (l.has("toLon") && !l.isNull("toLon")) l.getDouble("toLon") else null,
                            departureAt = LocalDateTime.parse(l.getString("dep")),
                            arrivalAt = LocalDateTime.parse(l.getString("arr")),
                            isRail = l.optBoolean("isRail", false),
                            isHeavyRail = l.optBoolean("isHeavyRail", false),
                            fromStopCode = l.optString("fromStopCode", ""),
                            toStopCode = l.optString("toStopCode", "")
                        )
                    )
                }
            }
            val twMap = LinkedHashMap<Int, TransitRouteEngine.TransferWalk>()
            obj.optJSONObject("tw")?.let { twObj ->
                val keys = twObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val idx = k.toIntOrNull() ?: continue
                    val w = twObj.getJSONObject(k)
                    twMap[idx] = TransitRouteEngine.TransferWalk(
                        fromStopId = w.optString("fromStopId"),
                        fromStopName = w.optString("fromStopName"),
                        fromLat = if (w.has("fromLat") && !w.isNull("fromLat")) w.getDouble("fromLat") else null,
                        fromLon = if (w.has("fromLon") && !w.isNull("fromLon")) w.getDouble("fromLon") else null,
                        toStopId = w.optString("toStopId"),
                        toStopName = w.optString("toStopName"),
                        toLat = if (w.has("toLat") && !w.isNull("toLat")) w.getDouble("toLat") else null,
                        toLon = if (w.has("toLon") && !w.isNull("toLon")) w.getDouble("toLon") else null,
                        distanceMeters = w.getDouble("dist"),
                        walkMinutes = w.getLong("mins"),
                        fromStopCode = w.optString("fromStopCode", ""),
                        toStopCode = w.optString("toStopCode", "")
                    )
                }
            }
            TransitRouteEngine.Journey(
                legs = legs,
                departureAt = LocalDateTime.parse(obj.getString("dep")),
                arrivalAt = LocalDateTime.parse(obj.getString("arr")),
                durationMinutes = obj.getLong("dur"),
                transfers = obj.getInt("tr"),
                initialWalk = iw,
                finalWalk = fw,
                transferWalks = twMap
            )
        } catch (_: Exception) {
            null
        }
    }
)

@Composable
private fun PlannerHomeIconGraphic(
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

private fun loadPlannerSavedStops(context: Context): List<PlannerSavedStop> {
    return try {
        val json = context.getSharedPreferences(
            "saved_transit_stops",
            Context.MODE_PRIVATE
        ).getString("stops", "[]") ?: "[]"

        val array = JSONArray(json)
        buildList {
            for (index in 0 until array.length()) {
                val item = array.getJSONObject(index)
                val sId = item.optString("stopId")
                val sCode = item.optString("stopCode").ifBlank { sId }
                add(
                    PlannerSavedStop(
                        stopId = sId,
                        stopName = item.optString("stopName"),
                        customName = item.optString("customName"),
                        stopCode = sCode
                    )
                )
            }
        }
    } catch (_: Exception) {
        emptyList()
    }
}

private fun toRouteEndpoint(stop: TransitRepository.TransitStop): TransitRouteEngine.RouteEndpoint {
    return when {
        stop.stopId.startsWith("city:") -> TransitRouteEngine.RouteEndpoint.City(
            cityName = stop.stopId.removePrefix("city:")
        )
        stop.stopId.startsWith("group:") -> {
            val ids = stop.stopId.removePrefix("group:")
                .split(",")
                .filter { it.isNotBlank() }
            TransitRouteEngine.RouteEndpoint.StopGroup(
                stopIds = ids,
                name = stop.name
            )
        }
        stop.stopId.startsWith("place:") && stop.latitude != null && stop.longitude != null -> {
            TransitRouteEngine.RouteEndpoint.Location(
                name = stop.name,
                latitude = stop.latitude,
                longitude = stop.longitude,
                maxWalkMeters = 1350.0
            )
        }
        stop.stopId.startsWith("coord:") && stop.latitude != null && stop.longitude != null -> {
            TransitRouteEngine.RouteEndpoint.Location(
                name = stop.name,
                latitude = stop.latitude,
                longitude = stop.longitude
            )
        }
        else -> TransitRouteEngine.RouteEndpoint.Stop(
            stopId = stop.stopId,
            name = stop.name
        )
    }
}

private fun addressToSyntheticStop(addr: AddressSearchRepository.AddressResult): Pair<TransitRepository.TransitStop, String> {
    if (addr.kind == AddressSearchRepository.ResultKind.CITY) {
        return TransitRepository.TransitStop(
            stopId = "city:${addr.title}",
            name = addr.title,
            latitude = addr.latitude,
            longitude = addr.longitude,
            stopCode = ""
        ) to "🏙️"
    }
    if (addr.kind == AddressSearchRepository.ResultKind.PLACE) {
        return TransitRepository.TransitStop(
            stopId = "place:${addr.latitude},${addr.longitude}",
            name = addr.title,
            latitude = addr.latitude,
            longitude = addr.longitude,
            stopCode = ""
        ) to "🏘️"
    }
    val city = addr.cityName.trim()
    val label = if (city.isNotBlank() && !addr.title.contains(city)) {
        "${addr.title}, $city"
    } else {
        addr.title
    }
    val icon = if (addr.kind == AddressSearchRepository.ResultKind.STREET) "🛣️" else "📍"
    return TransitRepository.TransitStop(
        stopId = "coord:${addr.latitude},${addr.longitude}",
        name = label,
        latitude = addr.latitude,
        longitude = addr.longitude,
        stopCode = ""
    ) to icon
}

private fun dualGroupToAutoStop(group: TransitRepository.DualStopGroup): TransitRepository.TransitStop {
    val ids = listOfNotNull(group.stop1.stopId, group.stop2?.stopId).distinct()
    val codes = listOfNotNull(group.stop1.stopCode.takeIf { it.isNotBlank() }, group.stop2?.stopCode?.takeIf { it.isNotBlank() })
        .distinct()
        .joinToString("/")
    return if (ids.size >= 2) {
        TransitRepository.TransitStop(
            stopId = "group:${ids.joinToString(",")}",
            name = group.baseName,
            latitude = group.stop1.latitude,
            longitude = group.stop1.longitude,
            stopCode = codes,
            customName = group.customName,
            transportKind = group.stop1.transportKind
        )
    } else {
        group.stop1
    }
}

private fun formatStopFieldDisplay(
    stop: TransitRepository.TransitStop,
    overrideSymbol: String? = null
): String {
    return when {
        stop.stopId.startsWith("city:") -> "🏙️ ${stop.name}"
        stop.stopId.startsWith("place:") -> "${overrideSymbol ?: "🏘️"} ${stop.name}"
        stop.stopId.startsWith("coord:") -> "${overrideSymbol ?: "📍"} ${stop.name}"
        else -> {
            val symbol = overrideSymbol ?: OperatorTheme.getStopKindSymbol(stop.transportKind)
            val codePart = stop.stopCode.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
            "$symbol ${stop.name}$codePart"
        }
    }
}

private fun addressKindIcon(addr: AddressSearchRepository.AddressResult): String {
    if (addr.placeKind == "train_station") return "🚆"
    if (addr.placeKind == "bus_station") return "🚏"
    return when (addr.kind) {
        AddressSearchRepository.ResultKind.CITY -> "🏙️"
        AddressSearchRepository.ResultKind.PLACE -> "🏘️"
        AddressSearchRepository.ResultKind.STREET -> "🛣️"
        AddressSearchRepository.ResultKind.ADDRESS -> "📍"
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StopSearchResultCard(
    group: TransitRepository.DualStopGroup,
    onSelectAuto: (TransitRepository.TransitStop) -> Unit,
    onSelectSpecific: (TransitRepository.TransitStop) -> Unit
) {
    val hasDual = group.stop2 != null
    val stopIcon = OperatorTheme.getStopKindSymbol(group.stop1.transportKind)
    var expanded by remember(group.stop1.stopId, group.stop2?.stopId) { mutableStateOf(false) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clickable {
                            if (hasDual) {
                                onSelectAuto(dualGroupToAutoStop(group))
                            } else {
                                onSelectSpecific(group.stop1)
                            }
                        }
                        .padding(10.dp)
                ) {
                    if (group.customName != null) {
                        Text(
                            "⭐ ${group.customName}",
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                            fontSize = 14.sp
                        )
                        Text("$stopIcon ${group.baseName}", fontSize = 12.sp)
                    } else {
                        Text("$stopIcon ${group.baseName}", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    }

                    if (!hasDual) {
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            stringResource(R.string.ui_cbe9f7, group.stop1.stopCode),
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.outline
                        )
                    }
                }

                if (hasDual) {
                    Box(
                        modifier = Modifier
                            .clickable { expanded = !expanded }
                            .padding(horizontal = 12.dp, vertical = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (expanded) "▴" else "▾",
                            fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f)
                        )
                    }
                }
            }

            AnimatedVisibility(visible = expanded && hasDual) {
                val stop2 = group.stop2
                if (stop2 != null) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 10.dp, end = 10.dp, bottom = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            listOf(group.stop1, stop2).forEach { individualStop ->
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = MaterialTheme.colorScheme.surface,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.3f)),
                                    modifier = Modifier.clickable { onSelectSpecific(individualStop) }
                                ) {
                                    Text(
                                        text = stringResource(R.string.ui_cbe9f7, individualStop.stopCode),
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private val plannerTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
private val plannerDateFormatter = DateTimeFormatter.ofPattern("dd/MM")

private fun formatCountdownLabel(
    context: Context,
    now: LocalDateTime,
    departureAt: LocalDateTime,
    isNowMode: Boolean
): Pair<String, Boolean> {
    val nowMinute = now.withSecond(0).withNano(0)
    val depMinute = departureAt.withSecond(0).withNano(0)
    val mins = Duration.between(nowMinute, depMinute).toMinutes()
    if (mins < 0L) {
        return if (isNowMode) "" to false else context.getString(R.string.planner_countdown_past) to true
    }
    if (mins == 0L) return context.getString(R.string.planner_countdown_departing_now) to false
    if (mins < 60L) {
        return context.resources.getQuantityString(
            R.plurals.planner_countdown_in_minutes,
            mins.toInt(),
            mins.toInt()
        ) to false
    }
    val hours = mins / 60L
    val remMins = mins % 60L
    val label = when {
        hours < 12L -> if (remMins == 0L) {
            context.resources.getQuantityString(
                R.plurals.planner_countdown_in_hours,
                hours.toInt(),
                hours.toInt()
            )
        } else {
            context.getString(R.string.planner_countdown_in_hours_mins, hours, remMins)
        }
        departureAt.toLocalDate() == now.toLocalDate().plusDays(1) ->
            context.getString(
                R.string.planner_countdown_tomorrow_at,
                departureAt.format(plannerTimeFormatter)
            )
        else -> context.getString(
            R.string.planner_countdown_on_date_at,
            departureAt.format(plannerDateFormatter),
            departureAt.format(plannerTimeFormatter)
        )
    }
    return label to false
}

private fun formatJourneyCollapsedSummary(
    context: Context,
    journey: TransitRouteEngine.Journey,
    totalWalkMins: Long
): String {
    if (journey.legs.isEmpty()) {
        val meters = journey.initialWalk?.distanceMeters?.roundToInt() ?: 0
        return if (meters > 0) {
            context.getString(R.string.planner_walk_only_summary_meters, meters)
        } else {
            context.getString(R.string.planner_walk_only_summary)
        }
    }
    if (journey.legs.size == 1 && totalWalkMins == 0L) {
        return context.getString(R.string.ui_11c0f3)
    }
    val busCountLabel = context.resources.getQuantityString(
        R.plurals.journey_buses_count,
        journey.legs.size,
        journey.legs.size
    )
    return if (totalWalkMins > 0L) {
        val walkText = context.resources.getQuantityString(
            R.plurals.journey_walk_minutes_word,
            totalWalkMins.toInt(),
            totalWalkMins.toInt()
        )
        context.getString(R.string.journey_summary_buses_and_walk, busCountLabel, walkText)
    } else {
        busCountLabel
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RoutePlannerScreen(
    onBack: () -> Unit,
    initialOrigin: TransitRepository.TransitStop? = null,
    initialDestination: TransitRepository.TransitStop? = null,
    focusDestinationInitially: Boolean = false,
    onClearInitialStops: () -> Unit = {},
    onNavigateToLine: ((routeId: String, lineNumber: String) -> Unit)? = null
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val dirArrow = if (isRtl) "←" else "→"
    fun bidi(text: String): String = if (isRtl || text.isBlank()) text else "\u2068$text\u2069"

    val database = remember(context) { TransitDatabase(context) }
    val repository = remember(database) { TransitRepository(database) }
    val addressRepository = remember(context) { AddressSearchRepository(context) }
    val walkingRouter = remember(context) { GraphHopperWalkingRouter(context) }
    val routeEngine = remember(database, walkingRouter) { TransitRouteEngine(database, walkingRouter) }
    val scheduleRepo = remember(database) { TransitScheduleRepository(database) }
    val mapStorage = remember(context) { OfflineMapStorage(context) }
    var settingsVersion by remember { mutableIntStateOf(0) }
    val settings = remember(context, settingsVersion) { TransitSettings(context) }
    val locationControl = remember(context) { TransitMyLocationControl(context) }

    val scope = rememberCoroutineScope()
    val scrollState = rememberScrollState()

    val savedStops = remember(context, settingsVersion) { loadPlannerSavedStops(context) }
    var savedKindsMap by remember { mutableStateOf<Map<String, TransitRepository.StopTransportKind>>(emptyMap()) }
    LaunchedEffect(savedStops) {
        if (savedStops.isNotEmpty()) {
            savedKindsMap = withContext(Dispatchers.IO) {
                repository.getTransportKindsForStopIds(savedStops.map { it.stopId })
            }
        }
    }

    val savedRefs = remember(savedStops) {
        savedStops.map {
            TransitRepository.SavedStopRef(
                stopId = it.stopId,
                customName = it.customName,
                stopCode = it.stopCode
            )
        }
    }

    var appliedInitialKey by rememberSaveable { mutableStateOf("") }
    var selectedOrigin by rememberSaveable(stateSaver = NullableTransitStopSaver) {
        mutableStateOf(initialOrigin)
    }
    var selectedDestination by rememberSaveable(stateSaver = NullableTransitStopSaver) {
        mutableStateOf(initialDestination)
    }
    var selectedOriginLabel by rememberSaveable {
        mutableStateOf(initialOrigin?.let { formatStopFieldDisplay(it) }.orEmpty())
    }
    var selectedDestinationLabel by rememberSaveable {
        mutableStateOf(initialDestination?.let { formatStopFieldDisplay(it) }.orEmpty())
    }

    LaunchedEffect(Unit) {
        val bothPrefilled = selectedOrigin != null && selectedDestination != null
        withContext(Dispatchers.IO) {
            coroutineScope {
                launch { repository.warmUpStopIndex() }
                launch { addressRepository.warmUpIndex() }
                if (bothPrefilled) {
                    launch { routeEngine.warmUpNetwork() }
                    launch { walkingRouter.warmUp() }
                }
            }
            if (!bothPrefilled) {
                coroutineScope {
                    launch { routeEngine.warmUpNetwork() }
                    launch { walkingRouter.warmUp() }
                }
            }
        }
    }

    var originQuery by rememberSaveable { mutableStateOf(selectedOriginLabel) }
    var destinationQuery by rememberSaveable { mutableStateOf(selectedDestinationLabel) }

    var originStopResults by remember { mutableStateOf(emptyList<TransitRepository.DualStopGroup>()) }
    var originAddressResults by remember { mutableStateOf(emptyList<AddressSearchRepository.AddressResult>()) }
    var destinationStopResults by remember { mutableStateOf(emptyList<TransitRepository.DualStopGroup>()) }
    var destinationAddressResults by remember { mutableStateOf(emptyList<AddressSearchRepository.AddressResult>()) }

    var originCategoryFilter by remember { mutableStateOf(SearchCategoryFilter.ALL) }
    var destCategoryFilter by remember { mutableStateOf(SearchCategoryFilter.ALL) }

    var activeField by rememberSaveable {
        mutableStateOf(if (focusDestinationInitially || initialOrigin != null) "destination" else "origin")
    }

    var searching by remember { mutableStateOf(false) }
    var calculating by remember { mutableStateOf(false) }
    var detectingLocation by remember { mutableStateOf(false) }

    var routeResult by remember { mutableStateOf<TransitRouteEngine.SearchResult?>(null) }
    var expandedResultsCount by rememberSaveable { mutableStateOf(false) }
    var timeMode by rememberSaveable(stateSaver = RouteTimeModeSaver) {
        mutableStateOf(RouteTimeMode.NOW)
    }
    var departureTime by rememberSaveable(stateSaver = LocalDateTimeSaver) {
        mutableStateOf(TransitRouteEngine.nowIsrael())
    }
    var currentNow by remember { mutableStateOf(TransitRouteEngine.nowIsrael()) }
    var lastSearchExecutedAt by remember { mutableStateOf<LocalDateTime?>(null) }
    var lastSearchedPairKey by remember { mutableStateOf<String?>(null) }
    var activeSearchJob by remember { mutableStateOf<Job?>(null) }

    var expandedJourneyIndex by rememberSaveable { mutableIntStateOf(-1) }
    var detailedJourney by rememberSaveable(stateSaver = NullableJourneySaver) {
        mutableStateOf(null)
    }
    var wasViewingDetails by remember { mutableStateOf(false) }

    var pickingOnMapForField by rememberSaveable { mutableStateOf<String?>(null) }
    var showMapNotInstalledDialog by remember { mutableStateOf(false) }

    var scrollColumnTopInRoot by remember { mutableFloatStateOf(0f) }
    var originRowContentY by remember { mutableIntStateOf(0) }
    var destRowContentY by remember { mutableIntStateOf(0) }

    val originFocusRequester = remember { FocusRequester() }
    val destFocusRequester = remember { FocusRequester() }

    val isCompact = settings.densityMode == AppDensityMode.COMPACT
    val cardPad = if (isCompact) 10.dp else 14.dp

    fun searchRoute(
        overrideMode: RouteTimeMode = timeMode,
        overrideTime: LocalDateTime = departureTime,
        silent: Boolean = false,
        overrideMaxResults: Int? = null,
        resetExpanded: Boolean = !silent
    ) {
        val origin = selectedOrigin ?: return
        val destination = selectedDestination ?: return

        if (origin.stopId == destination.stopId) return

        if (resetExpanded) {
            expandedResultsCount = false
        }

        val queryTime = if (overrideMode == RouteTimeMode.NOW) {
            TransitRouteEngine.nowIsrael().also { departureTime = it }
        } else {
            overrideTime
        }
        val isCityToCity = origin.stopId.startsWith("city:") && destination.stopId.startsWith("city:")
        val targetMaxResults = overrideMaxResults ?: when {
            isCityToCity -> 10
            expandedResultsCount -> 10
            else -> 5
        }

        activeSearchJob?.cancel()
        if (!silent) {
            calculating = true
            routeResult = null
            expandedJourneyIndex = -1
        }

        val maxWait = if (settings.maxTransferWaitEnabled) settings.maxTransferWaitMinutes.toLong() else null
        val sortPref = settings.routeSortPreference
        val pairKey = "${origin.stopId}>${destination.stopId}|$overrideMode|$queryTime"

        activeSearchJob = scope.launch {
            val result = withContext(Dispatchers.IO) {
                routeEngine.findJourneys(
                    origin = toRouteEndpoint(origin),
                    destination = toRouteEndpoint(destination),
                    departureTime = queryTime,
                    maxTransfers = settings.maxTransfers,
                    minimumTransferMinutes = settings.minTransferMinutes.toLong(),
                    allowWalkingTransfers = settings.allowWalkingTransfers,
                    maxResults = targetMaxResults,
                    transitModePreference = settings.transitModePreference,
                    isArriveBy = (overrideMode == RouteTimeMode.ARRIVE_BY),
                    maxTransferWaitMinutes = maxWait,
                    routeSortPreference = sortPref,
                    isCancelled = { !isActive }
                )
            }
            if (!isActive) return@launch
            if (!silent || result.journeys.isNotEmpty() || result.error != null) {
                routeResult = result
            }
            currentNow = TransitRouteEngine.nowIsrael()
            lastSearchExecutedAt = currentNow
            lastSearchedPairKey = pairKey
            calculating = false
        }
    }

    fun scrollToDestinationField() {
        scope.launch {
            delay(110)
            val targetY = destRowContentY.coerceAtLeast(0)
            if (targetY > 0) {
                scrollState.animateScrollTo(targetY.coerceAtMost(scrollState.maxValue))
            }
        }
    }

    // יישום פרמטרי פתיחה חדשים בלבד (בלי לדרוס שינויים לאחר סיבוב מסך)
    LaunchedEffect(initialOrigin?.stopId, initialDestination?.stopId) {
        val incomingKey = "${initialOrigin?.stopId.orEmpty()}|${initialDestination?.stopId.orEmpty()}"
        if ((initialOrigin != null || initialDestination != null) && appliedInitialKey != incomingKey) {
            appliedInitialKey = incomingKey
            if (initialOrigin != null) {
                val formatted = formatStopFieldDisplay(initialOrigin)
                selectedOrigin = initialOrigin
                selectedOriginLabel = formatted
                originQuery = formatted
                originStopResults = emptyList()
                originAddressResults = emptyList()
                activeField = "destination"
            }
            if (initialDestination != null) {
                val formatted = formatStopFieldDisplay(initialDestination)
                selectedDestination = initialDestination
                selectedDestinationLabel = formatted
                destinationQuery = formatted
                destinationStopResults = emptyList()
                destinationAddressResults = emptyList()
            }
            routeResult = null
            expandedResultsCount = false
            lastSearchedPairKey = null
            onClearInitialStops()
        }
    }

    LaunchedEffect(Unit) {
        delay(220)
        if (selectedOrigin != null && selectedDestination != null) {
            keyboardController?.hide()
        } else if (focusDestinationInitially || (selectedOrigin != null && selectedDestination == null)) {
            destFocusRequester.requestFocus()
            scrollToDestinationField()
        } else if (selectedOrigin == null) {
            originFocusRequester.requestFocus()
        }
    }

    // רענון כשחוזרים מפירוט מסלול במצב "עכשיו" בלבד
    LaunchedEffect(detailedJourney) {
        if (detailedJourney != null) {
            wasViewingDetails = true
            return@LaunchedEffect
        }
        if (wasViewingDetails) {
            wasViewingDetails = false
            if (selectedOrigin != null && selectedDestination != null && timeMode == RouteTimeMode.NOW) {
                val now = TransitRouteEngine.nowIsrael()
                currentNow = now
                val nowMinute = now.withSecond(0).withNano(0)
                val lastAt = lastSearchExecutedAt
                val existing = routeResult
                val anyExpired = existing?.journeys?.any {
                    it.departureAt.withSecond(0).withNano(0).isBefore(nowMinute)
                } == true
                val stale = lastAt == null || Duration.between(lastAt, now).seconds >= 30
                if (anyExpired || stale) {
                    searchRoute(silent = existing != null, resetExpanded = false)
                }
            }
        }
    }

    DisposableEffect(lifecycleOwner, timeMode, selectedOrigin, selectedDestination) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                settingsVersion++
                val now = TransitRouteEngine.nowIsrael()
                currentNow = now
                if (detailedJourney == null && pickingOnMapForField == null &&
                    !calculating && routeResult != null &&
                    selectedOrigin != null && selectedDestination != null &&
                    timeMode == RouteTimeMode.NOW
                ) {
                    val nowMinute = now.withSecond(0).withNano(0)
                    val lastAt = lastSearchExecutedAt
                    val anyExpired = routeResult?.journeys?.any {
                        it.departureAt.withSecond(0).withNano(0).isBefore(nowMinute)
                    } == true
                    if (anyExpired || (lastAt != null && Duration.between(lastAt, now).seconds >= 30)) {
                        searchRoute(silent = true, resetExpanded = false)
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // טיימר רענון אוטומטי במצב "עכשיו" בלבד
    LaunchedEffect(
        timeMode,
        detailedJourney,
        pickingOnMapForField,
        selectedOrigin,
        selectedDestination,
        calculating,
        routeResult != null
    ) {
        if (timeMode != RouteTimeMode.NOW ||
            detailedJourney != null || pickingOnMapForField != null ||
            selectedOrigin == null || selectedDestination == null ||
            calculating || routeResult == null
        ) {
            return@LaunchedEffect
        }
        while (isActive) {
            delay(15_000L)
            val now = TransitRouteEngine.nowIsrael()
            currentNow = now
            departureTime = now
            val res = routeResult ?: continue
            val nowMinute = now.withSecond(0).withNano(0)
            val anyExpired = res.journeys.any {
                it.departureAt.withSecond(0).withNano(0).isBefore(nowMinute)
            }
            val remaining = res.journeys.filter {
                !it.departureAt.withSecond(0).withNano(0).isBefore(nowMinute)
            }
            val lastAt = lastSearchExecutedAt
            val passedMinute = lastAt == null || Duration.between(lastAt, now).seconds >= 55
            val minKeep = if (expandedResultsCount) 5 else 3
            if (anyExpired || (passedMinute && remaining.size < minKeep)) {
                searchRoute(silent = remaining.isNotEmpty(), resetExpanded = false)
            }
        }
    }

    fun findAndSetNearestStopFromGPS() {
        detectingLocation = true
        scope.launch {
            val locationResult = locationControl.getCurrentLocation()
            detectingLocation = false

            locationResult.onSuccess { loc ->
                val nearest = withContext(Dispatchers.IO) {
                    repository.findNearestStop(loc.latitude, loc.longitude)
                }

                if (nearest != null) {
                    val formatted = formatStopFieldDisplay(nearest)
                    selectedOrigin = nearest
                    selectedOriginLabel = formatted
                    originQuery = formatted
                    originStopResults = emptyList()
                    originAddressResults = emptyList()
                    activeField = "destination"
                    routeResult = null
                    expandedResultsCount = false
                    lastSearchedPairKey = null
                    Toast.makeText(
                        context,
                        context.getString(R.string.planner_nearest_stop_selected, nearest.name, nearest.stopCode),
                        Toast.LENGTH_SHORT
                    ).show()
                    destFocusRequester.requestFocus()
                    scrollToDestinationField()
                } else {
                    val label = withContext(Dispatchers.IO) {
                        addressRepository.findNearestPlaceLabel(loc.latitude, loc.longitude)
                    } ?: context.getString(R.string.planner_my_current_location)
                    val locStop = TransitRepository.TransitStop(
                        stopId = "coord:${loc.latitude},${loc.longitude}",
                        name = label,
                        latitude = loc.latitude,
                        longitude = loc.longitude,
                        stopCode = ""
                    )
                    val formatted = formatStopFieldDisplay(locStop, "📍")
                    selectedOrigin = locStop
                    selectedOriginLabel = formatted
                    originQuery = formatted
                    originStopResults = emptyList()
                    originAddressResults = emptyList()
                    activeField = "destination"
                    routeResult = null
                    expandedResultsCount = false
                    lastSearchedPairKey = null
                    destFocusRequester.requestFocus()
                    scrollToDestinationField()
                }
            }.onFailure {
                Toast.makeText(
                    context,
                    context.getString(R.string.planner_location_unavailable_manual),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    val locationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val granted = permissions[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            permissions[Manifest.permission.ACCESS_COARSE_LOCATION] == true

        if (granted) {
            findAndSetNearestStopFromGPS()
        } else {
            Toast.makeText(
                context,
                context.getString(R.string.planner_location_permission_denied_manual),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    // חיפוש מוצא משולב ומקבילי
    LaunchedEffect(originQuery, activeField, settings.homeCity) {
        if (activeField != "origin") return@LaunchedEffect
        val value = originQuery.trim()
        if (value.isEmpty() || (selectedOrigin != null && value == selectedOriginLabel)) {
            originStopResults = emptyList()
            originAddressResults = emptyList()
            originCategoryFilter = SearchCategoryFilter.ALL
            searching = false
        } else {
            delay(80)
            searching = true
            val homeCity = settings.homeCity
            val (stops, addrs) = withContext(Dispatchers.IO) {
                coroutineScope {
                    val stopsDeferred = async {
                        repository.searchGroupedStops(value, 60, savedRefs, homeCity, isCancelled = { !isActive })
                    }
                    val addrsDeferred = async {
                        addressRepository.search(value, 15, homeCity, isCancelled = { !isActive })
                    }
                    stopsDeferred.await() to addrsDeferred.await()
                }
            }
            if (!isActive) return@LaunchedEffect
            originStopResults = stops
            originAddressResults = addrs
            originCategoryFilter = SearchCategoryFilter.ALL
            searching = false
        }
    }

    // חיפוש יעד משולב ומקבילי
    LaunchedEffect(destinationQuery, activeField, settings.homeCity) {
        if (activeField != "destination") return@LaunchedEffect
        val value = destinationQuery.trim()
        if (value.isEmpty() || (selectedDestination != null && value == selectedDestinationLabel)) {
            destinationStopResults = emptyList()
            destinationAddressResults = emptyList()
            destCategoryFilter = SearchCategoryFilter.ALL
            searching = false
        } else {
            delay(80)
            searching = true
            val homeCity = settings.homeCity
            val (stops, addrs) = withContext(Dispatchers.IO) {
                coroutineScope {
                    val stopsDeferred = async {
                        repository.searchGroupedStops(value, 60, savedRefs, homeCity, isCancelled = { !isActive })
                    }
                    val addrsDeferred = async {
                        addressRepository.search(value, 15, homeCity, isCancelled = { !isActive })
                    }
                    stopsDeferred.await() to addrsDeferred.await()
                }
            }
            if (!isActive) return@LaunchedEffect
            destinationStopResults = stops
            destinationAddressResults = addrs
            destCategoryFilter = SearchCategoryFilter.ALL
            searching = false
        }
    }

    val isTypingActive = (activeField == "destination" && selectedDestination == null && destinationQuery.isNotEmpty()) ||
        (activeField == "origin" && selectedOrigin == null && originQuery.isNotEmpty())

    // הצמדת שדה הכתיבה הפעיל לקצה העליון של המסך ברגע שמתחילים להקליד בו
    LaunchedEffect(
        isTypingActive,
        activeField,
        originQuery,
        destinationQuery,
        originStopResults.size,
        originAddressResults.size,
        destinationStopResults.size,
        destinationAddressResults.size
    ) {
        if (!isTypingActive) return@LaunchedEffect
        delay(60)
        val initialTarget = if (activeField == "origin") originRowContentY else destRowContentY
        if (initialTarget > 0) {
            scrollState.animateScrollTo(initialTarget.coerceAtMost(scrollState.maxValue))
        }
        delay(220)
        val settledTarget = if (activeField == "origin") originRowContentY else destRowContentY
        if (settledTarget > 0 && abs(scrollState.value - settledTarget) > 4) {
            scrollState.animateScrollTo(settledTarget.coerceAtMost(scrollState.maxValue))
        }
    }

    // הפעלה יחידה אוטומטית ברגע ששני השדות נבחרו (או אחרי סיבוב מסך אם טרם חושבו תוצאות)
    LaunchedEffect(selectedOrigin?.stopId, selectedDestination?.stopId) {
        val orig = selectedOrigin
        val dest = selectedDestination
        if (orig != null && dest != null && orig.stopId != dest.stopId) {
            val curKeyPrefix = "${orig.stopId}>${dest.stopId}|"
            if (routeResult == null || lastSearchedPairKey?.startsWith(curKeyPrefix) != true) {
                searchRoute()
            }
        }
    }

    BackHandler(enabled = pickingOnMapForField != null) {
        pickingOnMapForField = null
    }

    if (pickingOnMapForField != null) {
        if (!mapStorage.isMapAvailable()) {
            pickingOnMapForField = null
            showMapNotInstalledDialog = true
        } else {
            val targetField = pickingOnMapForField
            val bannerMsg = stringResource(
                if (targetField == "origin") R.string.planner_map_pick_origin_banner
                else R.string.planner_map_pick_dest_banner
            )

            TransitMapScreen(
                pmtilesFile = mapStorage.getMapFile(),
                modifier = Modifier.fillMaxSize(),
                onPlanRouteFrom = if (targetField == "origin") {
                    { picked ->
                        val formatted = formatStopFieldDisplay(picked)
                        selectedOrigin = picked
                        selectedOriginLabel = formatted
                        originQuery = formatted
                        originStopResults = emptyList()
                        originAddressResults = emptyList()
                        pickingOnMapForField = null
                        activeField = "destination"
                        routeResult = null
                        expandedResultsCount = false
                        lastSearchedPairKey = null
                    }
                } else null,
                onPlanRouteTo = if (targetField == "destination") {
                    { picked ->
                        val formatted = formatStopFieldDisplay(picked)
                        selectedDestination = picked
                        selectedDestinationLabel = formatted
                        destinationQuery = formatted
                        destinationStopResults = emptyList()
                        destinationAddressResults = emptyList()
                        pickingOnMapForField = null
                        routeResult = null
                        expandedResultsCount = false
                        lastSearchedPairKey = null
                    }
                } else null,
                onBack = { pickingOnMapForField = null },
                showSearchBar = true,
                topBannerMessage = bannerMsg
            )
            return
        }
    }

    if (detailedJourney != null) {
        JourneyDetailsScreen(
            journey = detailedJourney!!,
            repository = repository,
            walkingRouter = walkingRouter,
            mapStorage = mapStorage,
            onBack = { detailedJourney = null },
            onGoHome = onBack,
            onNavigateToLine = onNavigateToLine
        )
        return
    }

    if (showMapNotInstalledDialog) {
        AlertDialog(
            onDismissRequest = { showMapNotInstalledDialog = false },
            title = { Text(stringResource(R.string.ui_884984)) },
            text = {
                Text(stringResource(R.string.planner_map_not_installed_message))
            },
            confirmButton = {
                TextButton(onClick = { showMapNotInstalledDialog = false }) {
                    Text(stringResource(R.string.common_got_it))
                }
            }
        )
    }

    @Composable
    fun SearchResultsPanel(
        addrs: List<AddressSearchRepository.AddressResult>,
        stops: List<TransitRepository.DualStopGroup>,
        activeFilter: SearchCategoryFilter,
        onFilterChange: (SearchCategoryFilter) -> Unit,
        onSelectAddress: (AddressSearchRepository.AddressResult) -> Unit,
        onSelectStop: (TransitRepository.TransitStop) -> Unit
    ) {
        val placeAddrs = remember(addrs) {
            addrs.filter { it.kind == AddressSearchRepository.ResultKind.CITY || it.kind == AddressSearchRepository.ResultKind.PLACE }
        }
        val streetAddrs = remember(addrs) {
            addrs.filter { it.kind == AddressSearchRepository.ResultKind.STREET || it.kind == AddressSearchRepository.ResultKind.ADDRESS }
        }
        val busStops = remember(stops) { stops.filter { it.stop1.transportKind == TransitRepository.StopTransportKind.BUS } }
        val lightRailStops = remember(stops) { stops.filter { it.stop1.transportKind == TransitRepository.StopTransportKind.LIGHT_RAIL } }
        val railStops = remember(stops) { stops.filter { it.stop1.transportKind == TransitRepository.StopTransportKind.RAIL } }

        val availableFilters = buildList {
            add(SearchCategoryFilter.ALL to (addrs.size + stops.size))
            if (busStops.isNotEmpty()) add(SearchCategoryFilter.BUS to busStops.size)
            if (lightRailStops.isNotEmpty()) add(SearchCategoryFilter.LIGHT_RAIL to lightRailStops.size)
            if (railStops.isNotEmpty()) add(SearchCategoryFilter.RAIL to railStops.size)
            if (placeAddrs.isNotEmpty()) add(SearchCategoryFilter.PLACE to placeAddrs.size)
            if (streetAddrs.isNotEmpty()) add(SearchCategoryFilter.STREET to streetAddrs.size)
        }

        if (availableFilters.size > 2) {
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(availableFilters) { (filter, count) ->
                    FilterChip(
                        selected = activeFilter == filter,
                        onClick = { onFilterChange(filter) },
                        label = {
                            Text(
                                text = "${stringResource(filter.labelRes)} ($count)",
                                fontSize = 11.sp,
                                maxLines = 1,
                                softWrap = false
                            )
                        },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.height(30.dp)
                    )
                }
            }
        }

        val visibleAddrs = when (activeFilter) {
            SearchCategoryFilter.ALL -> addrs
            SearchCategoryFilter.PLACE -> placeAddrs
            SearchCategoryFilter.STREET -> streetAddrs
            else -> emptyList()
        }
        val visibleStops = when (activeFilter) {
            SearchCategoryFilter.ALL -> stops
            SearchCategoryFilter.BUS -> busStops
            SearchCategoryFilter.LIGHT_RAIL -> lightRailStops
            SearchCategoryFilter.RAIL -> railStops
            else -> emptyList()
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 260.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            items(
                items = visibleAddrs,
                key = { "addr|${it.kind}|${it.title}|${it.subtitle}" }
            ) { addr ->
                val icon = addressKindIcon(addr)
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelectAddress(addr) },
                    shape = RoundedCornerShape(10.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f))
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(icon, fontSize = 16.sp)
                        Column(modifier = Modifier.weight(1f)) {
                            Text(addr.title, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                            Text(addr.subtitle, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }

            items(
                items = visibleStops,
                key = { "stop|${it.stop1.stopId}|${it.stop2?.stopId.orEmpty()}" }
            ) { group ->
                StopSearchResultCard(
                    group = group,
                    onSelectAuto = onSelectStop,
                    onSelectSpecific = onSelectStop
                )
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .onGloballyPositioned { coords ->
                scrollColumnTopInRoot = coords.positionInRoot().y
            }
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // כותרת עליונה וכפתור בית קומפקטי
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                stringResource(R.string.ui_b2c126),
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
                PlannerHomeIconGraphic(tint = MaterialTheme.colorScheme.primary)
            }
        }

        // כרטיס שדות החיפוש המאוחד
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)),
            elevation = CardDefaults.cardElevation(2.dp)
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(stringResource(R.string.ui_0b8eef), fontWeight = FontWeight.Bold, fontSize = 13.5.sp)
                    FilledTonalButton(
                        onClick = {
                            val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                            val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
                            if (fine || coarse) findAndSetNearestStopFromGPS()
                            else locationPermissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                        },
                        enabled = !detectingLocation,
                        shape = RoundedCornerShape(20.dp),
                        modifier = Modifier.height(30.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                    ) {
                        Text(
                            text = stringResource(
                                if (detectingLocation) R.string.planner_locating else R.string.planner_my_location_btn
                            ),
                            fontSize = 11.sp,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }

                // שדה מוצא
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .onGloballyPositioned { coords ->
                            originRowContentY = (coords.positionInRoot().y - scrollColumnTopInRoot + scrollState.value)
                                .roundToInt()
                                .coerceAtLeast(0)
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    OutlinedTextField(
                        value = originQuery,
                        onValueChange = {
                            originQuery = it
                            selectedOrigin = null
                            selectedOriginLabel = ""
                            activeField = "origin"
                            routeResult = null
                            expandedResultsCount = false
                            lastSearchedPairKey = null
                        },
                        modifier = Modifier
                            .weight(1f)
                            .focusRequester(originFocusRequester)
                            .onFocusChanged { if (it.isFocused) activeField = "origin" },
                        label = {
                            Text(
                                stringResource(R.string.planner_type_origin_label),
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        trailingIcon = {
                            if (originQuery.isNotEmpty()) {
                                IconButton(onClick = {
                                    originQuery = ""
                                    selectedOrigin = null
                                    selectedOriginLabel = ""
                                    routeResult = null
                                    expandedResultsCount = false
                                    lastSearchedPairKey = null
                                }) { Text("✕") }
                            }
                        },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                        keyboardActions = KeyboardActions(onNext = {
                            activeField = "destination"
                            destFocusRequester.requestFocus()
                            scrollToDestinationField()
                        })
                    )

                    OutlinedButton(
                        onClick = { pickingOnMapForField = "origin" },
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp)
                    ) {
                        Text("🗺️", fontSize = 16.sp)
                    }
                }

                if (searching && activeField == "origin" && selectedOrigin == null && originQuery.isNotBlank()) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp)
                            .height(2.dp)
                    )
                }

                if (activeField == "origin" && (originAddressResults.isNotEmpty() || originStopResults.isNotEmpty())) {
                    SearchResultsPanel(
                        addrs = originAddressResults,
                        stops = originStopResults,
                        activeFilter = originCategoryFilter,
                        onFilterChange = { originCategoryFilter = it },
                        onSelectAddress = { addr ->
                            val (synthetic, icon) = addressToSyntheticStop(addr)
                            val formatted = formatStopFieldDisplay(synthetic, icon)
                            selectedOrigin = synthetic
                            selectedOriginLabel = formatted
                            originQuery = formatted
                            originStopResults = emptyList()
                            originAddressResults = emptyList()
                            expandedResultsCount = false
                            activeField = "destination"
                            destFocusRequester.requestFocus()
                            scrollToDestinationField()
                        },
                        onSelectStop = { chosenStop ->
                            val formatted = formatStopFieldDisplay(chosenStop)
                            selectedOrigin = chosenStop
                            selectedOriginLabel = formatted
                            originQuery = formatted
                            originStopResults = emptyList()
                            originAddressResults = emptyList()
                            expandedResultsCount = false
                            activeField = "destination"
                            destFocusRequester.requestFocus()
                            scrollToDestinationField()
                        }
                    )
                }

                // כפתור החלפת מוצא ויעד צמוד ישירות בין שתי השדות
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 1.dp),
                    contentAlignment = Alignment.Center
                ) {
                    HorizontalDivider(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 40.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                    )
                    FilledTonalButton(
                        onClick = {
                            val oldOrig = selectedOrigin
                            val oldOrigLabel = selectedOriginLabel
                            val oldOrigQ = originQuery

                            selectedOrigin = selectedDestination
                            selectedOriginLabel = selectedDestinationLabel
                            originQuery = destinationQuery

                            selectedDestination = oldOrig
                            selectedDestinationLabel = oldOrigLabel
                            destinationQuery = oldOrigQ

                            originStopResults = emptyList()
                            originAddressResults = emptyList()
                            destinationStopResults = emptyList()
                            destinationAddressResults = emptyList()
                            routeResult = null
                            expandedResultsCount = false
                            lastSearchedPairKey = null
                        },
                        shape = RoundedCornerShape(20.dp),
                        modifier = Modifier.height(28.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant,
                            contentColor = MaterialTheme.colorScheme.primary
                        )
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("⇅", fontSize = 14.sp, fontWeight = FontWeight.Bold)
                            Spacer(modifier = Modifier.width(5.dp))
                            Text(
                                stringResource(R.string.ui_8844ea),
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }

                // כותרת קומפקטית מעל שדה היעד (תואמת ל"מוצא" בלי להרחיק בין השדות)
                Text(
                    text = stringResource(R.string.ui_83ab34),
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.5.sp,
                    modifier = Modifier.fillMaxWidth()
                )

                // שדה יעד
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .onGloballyPositioned { coords ->
                            destRowContentY = (coords.positionInRoot().y - scrollColumnTopInRoot + scrollState.value)
                                .roundToInt()
                                .coerceAtLeast(0)
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    OutlinedTextField(
                        value = destinationQuery,
                        onValueChange = {
                            destinationQuery = it
                            selectedDestination = null
                            selectedDestinationLabel = ""
                            activeField = "destination"
                            routeResult = null
                            expandedResultsCount = false
                            lastSearchedPairKey = null
                        },
                        modifier = Modifier
                            .weight(1f)
                            .focusRequester(destFocusRequester)
                            .onFocusChanged {
                                if (it.isFocused) {
                                    activeField = "destination"
                                    scrollToDestinationField()
                                }
                            },
                        label = {
                            Text(
                                stringResource(R.string.planner_type_dest_label),
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        trailingIcon = {
                            if (destinationQuery.isNotEmpty()) {
                                IconButton(onClick = {
                                    destinationQuery = ""
                                    selectedDestination = null
                                    selectedDestinationLabel = ""
                                    routeResult = null
                                    expandedResultsCount = false
                                    lastSearchedPairKey = null
                                }) { Text("✕") }
                            }
                        },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = {
                            keyboardController?.hide()
                            var destinationJustAssigned = false
                            if (selectedDestination == null) {
                                val trimmedQ = destinationQuery.trim()
                                val firstStop = destinationStopResults.firstOrNull()
                                val firstAddr = destinationAddressResults.firstOrNull()
                                val isNumericStopQuery = trimmedQ.isNotEmpty() && trimmedQ.all { it.isDigit() }
                                val preferAddr = firstAddr != null && !isNumericStopQuery && (
                                    trimmedQ.contains(",") ||
                                        firstAddr.kind == AddressSearchRepository.ResultKind.ADDRESS ||
                                        firstAddr.kind == AddressSearchRepository.ResultKind.CITY ||
                                        firstStop == null
                                    )

                                if (preferAddr && firstAddr != null) {
                                    val (synthetic, icon) = addressToSyntheticStop(firstAddr)
                                    val formatted = formatStopFieldDisplay(synthetic, icon)
                                    selectedDestination = synthetic
                                    selectedDestinationLabel = formatted
                                    destinationQuery = formatted
                                    destinationJustAssigned = true
                                } else if (firstStop != null) {
                                    val autoStop = dualGroupToAutoStop(firstStop)
                                    val formatted = formatStopFieldDisplay(autoStop)
                                    selectedDestination = autoStop
                                    selectedDestinationLabel = formatted
                                    destinationQuery = formatted
                                    destinationJustAssigned = true
                                } else if (firstAddr != null) {
                                    val (synthetic, icon) = addressToSyntheticStop(firstAddr)
                                    val formatted = formatStopFieldDisplay(synthetic, icon)
                                    selectedDestination = synthetic
                                    selectedDestinationLabel = formatted
                                    destinationQuery = formatted
                                    destinationJustAssigned = true
                                }
                                destinationStopResults = emptyList()
                                destinationAddressResults = emptyList()
                            }
                            if (!destinationJustAssigned) {
                                searchRoute()
                            }
                        })
                    )

                    OutlinedButton(
                        onClick = { pickingOnMapForField = "destination" },
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp)
                    ) {
                        Text("🗺️", fontSize = 16.sp)
                    }
                }

                if (searching && activeField == "destination" && selectedDestination == null && destinationQuery.isNotBlank()) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp)
                            .height(2.dp)
                    )
                }

                if (activeField == "destination" && (destinationAddressResults.isNotEmpty() || destinationStopResults.isNotEmpty())) {
                    SearchResultsPanel(
                        addrs = destinationAddressResults,
                        stops = destinationStopResults,
                        activeFilter = destCategoryFilter,
                        onFilterChange = { destCategoryFilter = it },
                        onSelectAddress = { addr ->
                            val (synthetic, icon) = addressToSyntheticStop(addr)
                            val formatted = formatStopFieldDisplay(synthetic, icon)
                            selectedDestination = synthetic
                            selectedDestinationLabel = formatted
                            destinationQuery = formatted
                            destinationStopResults = emptyList()
                            destinationAddressResults = emptyList()
                            expandedResultsCount = false
                            keyboardController?.hide()
                        },
                        onSelectStop = { chosenStop ->
                            val formatted = formatStopFieldDisplay(chosenStop)
                            selectedDestination = chosenStop
                            selectedDestinationLabel = formatted
                            destinationQuery = formatted
                            destinationStopResults = emptyList()
                            destinationAddressResults = emptyList()
                            expandedResultsCount = false
                            keyboardController?.hide()
                        }
                    )
                }

                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.planner_search_hint_description),
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 11.5.sp,
                    lineHeight = 15.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (savedStops.isNotEmpty()) {
            Text(stringResource(R.string.ui_cd78bd), fontWeight = FontWeight.Bold, fontSize = 13.sp)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                savedStops.take(4).forEach { saved ->
                    val resolvedKind = savedKindsMap[saved.stopId] ?: TransitRepository.StopTransportKind.BUS
                    val kindIcon = OperatorTheme.getStopKindSymbol(resolvedKind)
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.10f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)),
                        modifier = Modifier
                            .clickable {
                                val s = TransitRepository.TransitStop(
                                    stopId = saved.stopId,
                                    name = saved.stopName,
                                    latitude = null,
                                    longitude = null,
                                    stopCode = saved.stopCode,
                                    customName = saved.customName,
                                    transportKind = resolvedKind
                                )
                                val formatted = formatStopFieldDisplay(s)
                                expandedResultsCount = false
                                if (activeField == "origin") {
                                    selectedOrigin = s
                                    selectedOriginLabel = formatted
                                    originQuery = formatted
                                    originStopResults = emptyList()
                                    originAddressResults = emptyList()
                                    activeField = "destination"
                                    destFocusRequester.requestFocus()
                                    scrollToDestinationField()
                                } else {
                                    selectedDestination = s
                                    selectedDestinationLabel = formatted
                                    destinationQuery = formatted
                                    destinationStopResults = emptyList()
                                    destinationAddressResults = emptyList()
                                    keyboardController?.hide()
                                }
                            }
                            .padding(2.dp)
                    ) {
                        Text(
                            "$kindIcon ⭐ ${saved.customName}",
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        DepartureDateTimePicker(
            mode = timeMode,
            value = departureTime,
            onModeChange = { newMode ->
                timeMode = newMode
                expandedResultsCount = false
                if (selectedOrigin != null && selectedDestination != null && selectedOrigin?.stopId != selectedDestination?.stopId) {
                    searchRoute(overrideMode = newMode, overrideTime = departureTime)
                } else {
                    routeResult = null
                }
            },
            onValueChange = { newValue ->
                departureTime = newValue
                expandedResultsCount = false
                if (selectedOrigin != null && selectedDestination != null && selectedOrigin?.stopId != selectedDestination?.stopId) {
                    searchRoute(overrideMode = timeMode, overrideTime = newValue)
                } else {
                    routeResult = null
                }
            },
            onRefreshNow = {
                val now = TransitRouteEngine.nowIsrael()
                timeMode = RouteTimeMode.NOW
                departureTime = now
                currentNow = now
                expandedResultsCount = false
                if (selectedOrigin != null && selectedDestination != null && selectedOrigin?.stopId != selectedDestination?.stopId) {
                    searchRoute(overrideMode = RouteTimeMode.NOW, overrideTime = now)
                } else {
                    routeResult = null
                }
            },
            modifier = Modifier.fillMaxWidth()
        )

        Button(
            onClick = {
                keyboardController?.hide()
                searchRoute()
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = selectedOrigin != null && selectedDestination != null && selectedOrigin?.stopId != selectedDestination?.stopId && !calculating,
            shape = RoundedCornerShape(20.dp)
        ) {
            Text(
                stringResource(
                    if (calculating) R.string.planner_calculating_btn else R.string.planner_search_btn
                )
            )
        }

        if (calculating) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                CircularProgressIndicator()
            }
        }

        routeResult?.let { res ->
            val nowMinute = currentNow.withSecond(0).withNano(0)
            val displayedJourneys = if (timeMode == RouteTimeMode.NOW) {
                res.journeys.filter { !it.departureAt.withSecond(0).withNano(0).isBefore(nowMinute) }
            } else {
                res.journeys
            }

            if (res.error != null) {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                    Text(res.error, modifier = Modifier.padding(14.dp), color = MaterialTheme.colorScheme.onErrorContainer)
                }
            } else if (displayedJourneys.isEmpty()) {
                Card {
                    Text(stringResource(R.string.ui_30d89c), modifier = Modifier.padding(14.dp))
                }
            } else {
                Text(stringResource(R.string.ui_d78d89), fontWeight = FontWeight.Bold, fontSize = 16.sp, color = MaterialTheme.colorScheme.primary)

                if (res.arrivalDeadlineMissed) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
                    ) {
                        Text(
                            text = stringResource(R.string.planner_arrival_deadline_missed),
                            modifier = Modifier.padding(12.dp),
                            color = MaterialTheme.colorScheme.error,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.5.sp
                        )
                    }
                }

                displayedJourneys.forEachIndexed { idx, journey ->
                    val isExpanded = expandedJourneyIndex == idx
                    val (countdownText, isPastDeparture) = formatCountdownLabel(
                        context = context,
                        now = currentNow,
                        departureAt = journey.departureAt,
                        isNowMode = (timeMode == RouteTimeMode.NOW)
                    )

                    val totalWalkMins = (journey.initialWalk?.walkMinutes ?: 0L) +
                        (journey.finalWalk?.walkMinutes ?: 0L) +
                        journey.transferWalks.values.sumOf { it.walkMinutes }

                    val collapsedSummaryText = formatJourneyCollapsedSummary(
                        context = context,
                        journey = journey,
                        totalWalkMins = totalWalkMins
                    )

                    var nextDeparturesReal by remember(journey) { mutableStateOf<List<String>>(emptyList()) }
                    val firstLeg = journey.legs.firstOrNull()

                    LaunchedEffect(isExpanded, journey) {
                        if (isExpanded && firstLeg != null && nextDeparturesReal.isEmpty()) {
                            val upcoming = withContext(Dispatchers.IO) {
                                scheduleRepo.upcomingDeparturesForRoute(
                                    stopId = firstLeg.fromStopId,
                                    routeId = firstLeg.routeId,
                                    now = firstLeg.departureAt.plusMinutes(1),
                                    limit = 3
                                ).map { it.departureAt.format(plannerTimeFormatter) }
                            }
                            nextDeparturesReal = upcoming
                        }
                    }

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)),
                        elevation = CardDefaults.cardElevation(2.dp)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { expandedJourneyIndex = if (isExpanded) -1 else idx }
                                .padding(cardPad)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    stringResource(R.string.ui_c16405, journey.durationMinutes),
                                    fontSize = 20.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary,
                                    maxLines = 1,
                                    softWrap = false
                                )

                                Column(horizontalAlignment = Alignment.End) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Text(
                                            text = journey.departureAt.format(plannerTimeFormatter),
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 14.sp,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                        Text(
                                            text = dirArrow,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 14.sp,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                        Text(
                                            text = journey.arrivalAt.format(plannerTimeFormatter),
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 14.sp,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                    if (countdownText.isNotEmpty()) {
                                        Text(
                                            text = countdownText,
                                            color = if (isPastDeparture) MaterialTheme.colorScheme.outline else Color(0xFF2E7D32),
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 12.sp,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(6.dp))

                            // שורת תגיות הקווים והליכות
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                itemVerticalAlignment = Alignment.CenterVertically
                            ) {
                                journey.initialWalk?.let {
                                    WalkingPersonIcon(size = 20.dp, tint = MaterialTheme.colorScheme.secondary)
                                    if (journey.legs.isNotEmpty()) {
                                        Text(dirArrow, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                                journey.legs.forEachIndexed { i, leg ->
                                    val badgeLabel = leg.lineNumber.ifBlank {
                                        if (leg.isHeavyRail) stringResource(R.string.common_train) else leg.lineName.take(10)
                                    }
                                    TransitLineBadge(
                                        lineNumber = badgeLabel,
                                        agencyName = leg.agencyName,
                                        routeType = if (leg.isHeavyRail) "2" else if (leg.isRail) "0" else "3"
                                    )
                                    if (i < journey.legs.lastIndex) {
                                        Text(dirArrow, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                        val nextLeg = journey.legs[i + 1]
                                        val hasTransferWalk = journey.transferWalks.containsKey(i) ||
                                            leg.toStopId != nextLeg.fromStopId
                                        if (hasTransferWalk) {
                                            WalkingPersonIcon(size = 20.dp, tint = MaterialTheme.colorScheme.secondary)
                                            Text(dirArrow, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                        }
                                    }
                                }
                                journey.finalWalk?.let {
                                    Text(dirArrow, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    WalkingPersonIcon(size = 20.dp, tint = MaterialTheme.colorScheme.secondary)
                                }
                            }

                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = collapsedSummaryText,
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontWeight = FontWeight.Medium
                            )

                            AnimatedVisibility(visible = isExpanded) {
                                val isWalkOnly = journey.legs.isEmpty()
                                Column(
                                    modifier = Modifier.padding(top = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                                    journey.initialWalk?.let { iw ->
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            WalkingPersonIcon(size = 18.dp, tint = MaterialTheme.colorScheme.secondary)
                                            val prefix = stringResource(
                                                if (isWalkOnly) R.string.planner_walking_on_foot else R.string.planner_walking_prefix
                                            )
                                            Text(
                                                text = OperatorTheme.buildFromToAnnotatedText(
                                                    stringResource(
                                                        R.string.planner_walk_summary_line,
                                                        prefix,
                                                        iw.walkMinutes,
                                                        iw.distanceMeters.roundToInt(),
                                                        bidi(iw.fromName),
                                                        bidi(iw.toStopName)
                                                    )
                                                ),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurface
                                            )
                                        }
                                    }

                                    journey.legs.forEachIndexed { legIdx, leg ->
                                        val legTimeStr = "${leg.departureAt.format(plannerTimeFormatter)}–${leg.arrivalAt.format(plannerTimeFormatter)}"
                                        val lineDesc = if (leg.lineNumber.isNotBlank()) {
                                            stringResource(R.string.ui_e041ba, leg.lineNumber)
                                        } else if (leg.isHeavyRail) {
                                            stringResource(R.string.common_train)
                                        } else {
                                            leg.lineName
                                        }
                                        Text(
                                            text = OperatorTheme.buildFromToAnnotatedText(
                                                stringResource(
                                                    R.string.planner_leg_summary_line,
                                                    lineDesc,
                                                    leg.agencyName,
                                                    legTimeStr,
                                                    bidi(leg.fromStopName),
                                                    bidi(leg.toStopName)
                                                )
                                            ),
                                            style = MaterialTheme.typography.bodySmall
                                        )

                                        if (legIdx < journey.legs.lastIndex) {
                                            val nextLeg = journey.legs[legIdx + 1]
                                            val totalGapMins = Duration.between(leg.arrivalAt, nextLeg.departureAt).toMinutes().coerceAtLeast(0)
                                            val tw = journey.transferWalks[legIdx]
                                            if (tw != null || leg.toStopId != nextLeg.fromStopId) {
                                                val walkMins = tw?.walkMinutes ?: 1L
                                                val waitAfterWalkMins = (totalGapMins - walkMins).coerceAtLeast(0)
                                                val distText = tw?.let {
                                                    stringResource(
                                                        R.string.planner_transfer_walk_dist,
                                                        it.walkMinutes,
                                                        it.distanceMeters.roundToInt()
                                                    )
                                                } ?: stringResource(R.string.planner_transfer_walk_short)
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                                ) {
                                                    WalkingPersonIcon(size = 18.dp, tint = MaterialTheme.colorScheme.secondary)
                                                    Text(
                                                        text = OperatorTheme.buildFromToAnnotatedText(
                                                            stringResource(
                                                                R.string.planner_transfer_walk_summary_line,
                                                                distText,
                                                                bidi(leg.toStopName),
                                                                bidi(nextLeg.fromStopName),
                                                                waitAfterWalkMins
                                                            )
                                                        ),
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.secondary
                                                    )
                                                }
                                            } else {
                                                Text(
                                                    text = stringResource(
                                                        R.string.planner_same_stop_transfer_line,
                                                        totalGapMins
                                                    ),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                    }

                                    journey.finalWalk?.let { fw ->
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            WalkingPersonIcon(size = 18.dp, tint = MaterialTheme.colorScheme.secondary)
                                            Text(
                                                text = OperatorTheme.buildFromToAnnotatedText(
                                                    stringResource(
                                                        R.string.planner_final_walk_summary_line,
                                                        fw.walkMinutes,
                                                        fw.distanceMeters.roundToInt(),
                                                        bidi(fw.fromStopName),
                                                        bidi(fw.toStopName)
                                                    )
                                                ),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurface
                                            )
                                        }
                                    }

                                    if (nextDeparturesReal.isNotEmpty()) {
                                        Text(
                                            stringResource(
                                                R.string.planner_more_departures,
                                                nextDeparturesReal.joinToString(" • ")
                                            ),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }

                                    Button(
                                        onClick = { detailedJourney = journey },
                                        shape = RoundedCornerShape(20.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(top = 4.dp)
                                    ) {
                                        Text(
                                            stringResource(R.string.ui_83dce9),
                                            textAlign = TextAlign.Center
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                val isCityToCity = selectedOrigin?.stopId?.startsWith("city:") == true &&
                    selectedDestination?.stopId?.startsWith("city:") == true
                if (!isCityToCity && !expandedResultsCount && !calculating && displayedJourneys.isNotEmpty()) {
                    OutlinedButton(
                        onClick = {
                            expandedResultsCount = true
                            searchRoute(overrideMaxResults = 10, resetExpanded = false)
                        },
                        shape = RoundedCornerShape(20.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = stringResource(R.string.planner_show_more_routes),
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }
        }

        if (isTypingActive) {
            Spacer(modifier = Modifier.height(500.dp))
        }
    }
}
