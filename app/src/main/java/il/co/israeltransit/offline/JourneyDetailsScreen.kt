package il.co.israeltransit.offline

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import il.co.israeltransit.offline.database.TransitRepository
import il.co.israeltransit.offline.maps.OfflineMapStorage
import il.co.israeltransit.offline.maps.OfflineMapView
import il.co.israeltransit.offline.routing.FareCalculator
import il.co.israeltransit.offline.routing.FareResult
import il.co.israeltransit.offline.routing.GraphHopperWalkingRouter
import il.co.israeltransit.offline.routing.TransitRouteEngine
import il.co.israeltransit.offline.routing.WalkingInstruction
import il.co.israeltransit.offline.routing.WalkingRoute
import il.co.israeltransit.offline.routing.WalkingRouteResult
import il.co.israeltransit.offline.ui.OperatorTheme
import il.co.israeltransit.offline.ui.TransitLineBadge
import il.co.israeltransit.offline.ui.WalkingPersonIcon
import kotlinx.coroutines.Dispatchers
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
import java.io.File
import java.time.Duration
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

private val journeyTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

private data class LegPatternVisualData(
    val intermediateStops: List<TransitRepository.RouteStop>,
    val mapPathPoints: List<Pair<Double, Double>>,
    val loaded: Boolean
)

@Composable
private fun JourneyHomeIconGraphic(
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

private fun sliceShapeToEndpoints(
    shapePoints: List<Pair<Double, Double>>,
    fromLat: Double?,
    fromLon: Double?,
    toLat: Double?,
    toLon: Double?
): List<Pair<Double, Double>> {
    if (shapePoints.size < 2 || fromLat == null || fromLon == null || toLat == null || toLon == null) {
        return shapePoints
    }
    var bestStartIdx = 0
    var bestStartDist = Double.MAX_VALUE
    for (i in shapePoints.indices) {
        val d = TransitRouteEngine.calculateDistanceMeters(fromLat, fromLon, shapePoints[i].first, shapePoints[i].second)
            ?: continue
        if (d < bestStartDist) {
            bestStartDist = d
            bestStartIdx = i
        }
    }
    var bestEndIdx = shapePoints.lastIndex
    var bestEndDist = Double.MAX_VALUE
    for (i in bestStartIdx until shapePoints.size) {
        val d = TransitRouteEngine.calculateDistanceMeters(toLat, toLon, shapePoints[i].first, shapePoints[i].second)
            ?: continue
        if (d < bestEndDist) {
            bestEndDist = d
            bestEndIdx = i
        }
    }
    return if (bestEndIdx > bestStartIdx) {
        shapePoints.subList(bestStartIdx, bestEndIdx + 1)
    } else {
        shapePoints
    }
}

private fun instructionDirectionSymbol(text: String): String {
    return when {
        text.contains("ימינה") -> "↱"
        text.contains("שמאלה") -> "↰"
        text.contains("כיכר") || text.contains("מעגל") -> "↻"
        text.contains("יעד") || text.contains("הגעת") -> "🏁"
        else -> "↑"
    }
}

@Composable
private fun DottedTimelineLine(
    color: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.width(4.dp)) {
        drawLine(
            color = color,
            start = Offset(size.width / 2f, 0f),
            end = Offset(size.width / 2f, size.height),
            strokeWidth = 3.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 10f), 0f)
        )
    }
}

@Composable
private fun WalkTimelineSection(
    title: String,
    fromToText: String,
    distanceMeters: Int,
    walkMinutes: Long,
    instructions: List<WalkingInstruction>,
    defaultExpanded: Boolean = false
) {
    var expanded by remember(title, instructions.size) { mutableStateOf(defaultExpanded) }
    val walkGreen = Color(0xFF2E7D32)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(
            modifier = Modifier
                .width(28.dp)
                .fillMaxHeight(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Surface(
                shape = CircleShape,
                color = walkGreen.copy(alpha = 0.15f),
                modifier = Modifier.size(28.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    WalkingPersonIcon(size = 18.dp, tint = walkGreen)
                }
            }
            DottedTimelineLine(
                color = walkGreen.copy(alpha = 0.7f),
                modifier = Modifier
                    .weight(1f)
                    .padding(vertical = 3.dp)
            )
        }

        Card(
            modifier = Modifier
                .weight(1f)
                .padding(bottom = 8.dp),
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(
                containerColor = walkGreen.copy(alpha = 0.07f)
            ),
            border = BorderStroke(1.dp, walkGreen.copy(alpha = 0.22f))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = instructions.isNotEmpty()) { expanded = !expanded }
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = title,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.5.sp,
                        color = walkGreen,
                        modifier = Modifier.weight(1f)
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = walkGreen.copy(alpha = 0.14f)
                        ) {
                            Text(
                                text = "$walkMinutes דק' · $distanceMeters מ'",
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = walkGreen,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                            )
                        }
                        if (instructions.isNotEmpty()) {
                            Text(
                                text = if (expanded) "▲" else "▼",
                                fontSize = 11.sp,
                                color = walkGreen
                            )
                        }
                    }
                }

                Text(
                    text = OperatorTheme.buildFromToAnnotatedText(fromToText),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface
                )

                AnimatedVisibility(visible = expanded && instructions.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        HorizontalDivider(color = walkGreen.copy(alpha = 0.2f))
                        instructions.forEach { inst ->
                            val distSuffix = if (inst.distanceMeters >= 5) " (${inst.distanceMeters.roundToInt()} מ')" else ""
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = instructionDirectionSymbol(inst.text),
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = walkGreen
                                )
                                Text(
                                    text = "${inst.text}$distSuffix",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun JourneyDetailsScreen(
    journey: TransitRouteEngine.Journey,
    repository: TransitRepository,
    walkingRouter: GraphHopperWalkingRouter,
    mapStorage: OfflineMapStorage,
    onBack: () -> Unit,
    onGoHome: () -> Unit = onBack
) {
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current

    var isMapFullScreen by remember { mutableStateOf(false) }
    var fareInfoToShow by remember { mutableStateOf<FareResult?>(null) }

    BackHandler {
        if (isMapFullScreen) {
            isMapFullScreen = false
        } else {
            onBack()
        }
    }

    fareInfoToShow?.let { fare ->
        AlertDialog(
            onDismissRequest = { fareInfoToShow = null },
            title = { Text(stringResource(R.string.ui_0e0b84)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(R.string.ui_0e4472, fare.priceNis),
                        fontWeight = FontWeight.Bold,
                        fontSize = 18.sp,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(fare.description, fontSize = 13.sp)
                }
            },
            confirmButton = {
                TextButton(onClick = { fareInfoToShow = null }) {
                    Text(stringResource(R.string.ui_39d88b))
                }
            }
        )
    }

    val isWalkOnly = journey.legs.isEmpty()
    val firstLeg = journey.legs.firstOrNull()
    val lastLeg = journey.legs.lastOrNull()
    val initialLat = journey.initialWalk?.fromLat ?: firstLeg?.fromLat ?: 31.7683
    val initialLon = journey.initialWalk?.fromLon ?: firstLeg?.fromLon ?: 35.2137
    val mapFile: File = mapStorage.getMapFile()

    val aerialOriginToDest = TransitRouteEngine.calculateDistanceMeters(
        firstLeg?.fromLat, firstLeg?.fromLon,
        lastLeg?.toLat, lastLeg?.toLon
    )
    val totalLegMeters = journey.legs.sumOf { leg ->
        TransitRouteEngine.calculateDistanceMeters(leg.fromLat, leg.fromLon, leg.toLat, leg.toLon) ?: 3000.0
    }
    val fareMeters = aerialOriginToDest?.takeIf { it > 0.0 } ?: totalLegMeters

    val isHeavyTrain = journey.legs.any { it.isHeavyRail || it.agencyName.contains("רכבת ישראל") }
    val hasBusLeg = journey.legs.any { !it.isHeavyRail && !it.agencyName.contains("רכבת ישראל") }
    val fare = remember(journey) {
        if (isWalkOnly) null
        else FareCalculator.calculateFare(
            totalDistanceMeters = fareMeters,
            isTrainIncluded = isHeavyTrain,
            durationMinutes = journey.durationMinutes,
            hasBusLeg = hasBusLeg
        )
    }

    var walkingRoutesMap by remember(journey) { mutableStateOf<Map<String, WalkingRoute>>(emptyMap()) }
    var legVisualDataMap by remember(journey) { mutableStateOf<Map<Int, LegPatternVisualData>>(emptyMap()) }
    var journeyMapInstance by remember { mutableStateOf<MapLibreMap?>(null) }

    LaunchedEffect(journey) {
        val (walksComputed, visualsComputed) = withContext(Dispatchers.IO) {
            val wMap = mutableMapOf<String, WalkingRoute>()

            journey.initialWalk?.let { iw ->
                if (iw.toLat != null && iw.toLon != null) {
                    val res = walkingRouter.findRoute(iw.fromLat, iw.fromLon, iw.toLat, iw.toLon)
                    if (res is WalkingRouteResult.Success) {
                        wMap["initial"] = res.route
                    }
                }
            }

            for (i in 0 until journey.legs.lastIndex) {
                val cur = journey.legs[i]
                val next = journey.legs[i + 1]
                val tw = journey.transferWalks[i]
                val fLat = tw?.fromLat ?: cur.toLat
                val fLon = tw?.fromLon ?: cur.toLon
                val tLat = tw?.toLat ?: next.fromLat
                val tLon = tw?.toLon ?: next.fromLon
                if ((tw != null || cur.toStopId != next.fromStopId) &&
                    fLat != null && fLon != null && tLat != null && tLon != null
                ) {
                    val res = walkingRouter.findRoute(fLat, fLon, tLat, tLon)
                    if (res is WalkingRouteResult.Success) {
                        wMap["transfer_$i"] = res.route
                    }
                }
            }

            journey.finalWalk?.let { fw ->
                if (fw.fromLat != null && fw.fromLon != null && fw.toLat != null && fw.toLon != null) {
                    val res = walkingRouter.findRoute(fw.fromLat, fw.fromLon, fw.toLat, fw.toLon)
                    if (res is WalkingRouteResult.Success) {
                        wMap["final"] = res.route
                    }
                }
            }

            val vMap = mutableMapOf<Int, LegPatternVisualData>()
            journey.legs.forEachIndexed { idx, leg ->
                val patternId = leg.tripId.substringBefore(":").toIntOrNull()
                val allStops = if (patternId != null && patternId > 0) {
                    repository.getStopsForPattern(patternId, 500)
                        .ifEmpty { repository.getStopsForLine(leg.routeId, 500) }
                } else {
                    repository.getStopsForLine(leg.routeId, 500)
                }

                val fromIndex = allStops.indexOfFirst { it.stopId == leg.fromStopId }
                val toIndex = if (fromIndex >= 0) {
                    ((fromIndex + 1) until allStops.size).firstOrNull { allStops[it].stopId == leg.toStopId } ?: -1
                } else {
                    -1
                }

                val slicedStops = if (fromIndex != -1 && toIndex != -1 && fromIndex < toIndex) {
                    allStops.subList(fromIndex, toIndex + 1)
                } else {
                    emptyList()
                }

                val rawShape = if (patternId != null && patternId > 0) {
                    repository.getShapeCoordinatesForPattern(patternId)
                } else {
                    emptyList()
                }

                val pathCoords = if (rawShape.size >= 2) {
                    sliceShapeToEndpoints(rawShape, leg.fromLat, leg.fromLon, leg.toLat, leg.toLon)
                } else {
                    val stopCoords = slicedStops.mapNotNull { st ->
                        if (st.latitude != null && st.longitude != null) st.latitude to st.longitude else null
                    }
                    if (stopCoords.size >= 2) {
                        stopCoords
                    } else {
                        listOfNotNull(
                            if (leg.fromLat != null && leg.fromLon != null) leg.fromLat to leg.fromLon else null,
                            if (leg.toLat != null && leg.toLon != null) leg.toLat to leg.toLon else null
                        )
                    }
                }

                vMap[idx] = LegPatternVisualData(
                    intermediateStops = slicedStops,
                    mapPathPoints = pathCoords,
                    loaded = true
                )
            }

            wMap to vMap
        }

        walkingRoutesMap = walksComputed
        legVisualDataMap = visualsComputed
    }

    fun drawDetailedRouteOnMap(
        map: MapLibreMap,
        walks: Map<String, WalkingRoute>,
        visuals: Map<Int, LegPatternVisualData>
    ) {
        map.getStyle { style ->
            if (!style.isFullyLoaded) return@getStyle

            val allBoundsCoords = mutableListOf<LatLng>()
            val transitLineFeatures = mutableListOf<Feature>()
            val walkLineFeatures = mutableListOf<Feature>()
            val markerFeatures = mutableListOf<Feature>()

            journey.initialWalk?.let { iw ->
                allBoundsCoords.add(LatLng(iw.fromLat, iw.fromLon))
                markerFeatures.add(
                    Feature.fromGeometry(Point.fromLngLat(iw.fromLon, iw.fromLat)).apply {
                        addStringProperty("marker_color", "#2E7D32")
                    }
                )
                if (isWalkOnly && iw.toLat != null && iw.toLon != null) {
                    allBoundsCoords.add(LatLng(iw.toLat, iw.toLon))
                    markerFeatures.add(
                        Feature.fromGeometry(Point.fromLngLat(iw.toLon, iw.toLat)).apply {
                            addStringProperty("marker_color", "#C62828")
                        }
                    )
                }
                val ghWalk = walks["initial"]
                if (ghWalk != null && ghWalk.points.size >= 2) {
                    val pts = ghWalk.points.map {
                        allBoundsCoords.add(LatLng(it.latitude, it.longitude))
                        Point.fromLngLat(it.longitude, it.latitude)
                    }
                    walkLineFeatures.add(Feature.fromGeometry(LineString.fromLngLats(pts)))
                } else if (iw.toLat != null && iw.toLon != null) {
                    allBoundsCoords.add(LatLng(iw.toLat, iw.toLon))
                    walkLineFeatures.add(
                        Feature.fromGeometry(
                            LineString.fromLngLats(
                                listOf(
                                    Point.fromLngLat(iw.fromLon, iw.fromLat),
                                    Point.fromLngLat(iw.toLon, iw.toLat)
                                )
                            )
                        )
                    )
                }
            }

            journey.legs.forEachIndexed { idx, leg ->
                val visual = visuals[idx]
                val legPts = if (visual != null && visual.mapPathPoints.size >= 2) {
                    visual.mapPathPoints.map { (lat, lon) ->
                        allBoundsCoords.add(LatLng(lat, lon))
                        Point.fromLngLat(lon, lat)
                    }
                } else {
                    buildList {
                        if (leg.fromLat != null && leg.fromLon != null) {
                            allBoundsCoords.add(LatLng(leg.fromLat, leg.fromLon))
                            add(Point.fromLngLat(leg.fromLon, leg.fromLat))
                        }
                        if (leg.toLat != null && leg.toLon != null) {
                            allBoundsCoords.add(LatLng(leg.toLat, leg.toLon))
                            add(Point.fromLngLat(leg.toLon, leg.toLat))
                        }
                    }
                }

                if (leg.fromLat != null && leg.fromLon != null) {
                    val color = if (idx == 0 && journey.initialWalk == null) "#2E7D32" else "#EF6C00"
                    markerFeatures.add(
                        Feature.fromGeometry(Point.fromLngLat(leg.fromLon, leg.fromLat)).apply {
                            addStringProperty("marker_color", color)
                        }
                    )
                }
                if (leg.toLat != null && leg.toLon != null) {
                    val isFinalStop = idx == journey.legs.lastIndex && journey.finalWalk == null
                    val color = if (isFinalStop) "#C62828" else "#EF6C00"
                    markerFeatures.add(
                        Feature.fromGeometry(Point.fromLngLat(leg.toLon, leg.toLat)).apply {
                            addStringProperty("marker_color", color)
                        }
                    )
                }
                if (legPts.size >= 2) {
                    transitLineFeatures.add(Feature.fromGeometry(LineString.fromLngLats(legPts)))
                }

                if (idx < journey.legs.lastIndex) {
                    val nextLeg = journey.legs[idx + 1]
                    val tw = journey.transferWalks[idx]
                    val fLat = tw?.fromLat ?: leg.toLat
                    val fLon = tw?.fromLon ?: leg.toLon
                    val tLat = tw?.toLat ?: nextLeg.fromLat
                    val tLon = tw?.toLon ?: nextLeg.fromLon
                    if (tw != null || leg.toStopId != nextLeg.fromStopId) {
                        val ghTransfer = walks["transfer_$idx"]
                        if (ghTransfer != null && ghTransfer.points.size >= 2) {
                            val pts = ghTransfer.points.map {
                                allBoundsCoords.add(LatLng(it.latitude, it.longitude))
                                Point.fromLngLat(it.longitude, it.latitude)
                            }
                            walkLineFeatures.add(Feature.fromGeometry(LineString.fromLngLats(pts)))
                        } else if (fLat != null && fLon != null && tLat != null && tLon != null) {
                            walkLineFeatures.add(
                                Feature.fromGeometry(
                                    LineString.fromLngLats(
                                        listOf(
                                            Point.fromLngLat(fLon, fLat),
                                            Point.fromLngLat(tLon, tLat)
                                        )
                                    )
                                )
                            )
                        }
                    }
                }
            }

            journey.finalWalk?.let { fw ->
                if (fw.toLat != null && fw.toLon != null) {
                    allBoundsCoords.add(LatLng(fw.toLat, fw.toLon))
                    markerFeatures.add(
                        Feature.fromGeometry(Point.fromLngLat(fw.toLon, fw.toLat)).apply {
                            addStringProperty("marker_color", "#C62828")
                        }
                    )
                }
                val ghFinal = walks["final"]
                if (ghFinal != null && ghFinal.points.size >= 2) {
                    val pts = ghFinal.points.map {
                        allBoundsCoords.add(LatLng(it.latitude, it.longitude))
                        Point.fromLngLat(it.longitude, it.latitude)
                    }
                    walkLineFeatures.add(Feature.fromGeometry(LineString.fromLngLats(pts)))
                } else if (fw.fromLat != null && fw.fromLon != null && fw.toLat != null && fw.toLon != null) {
                    walkLineFeatures.add(
                        Feature.fromGeometry(
                            LineString.fromLngLats(
                                listOf(
                                    Point.fromLngLat(fw.fromLon, fw.fromLat),
                                    Point.fromLngLat(fw.toLon, fw.toLat)
                                )
                            )
                        )
                    )
                }
            }

            if (allBoundsCoords.size >= 2) {
                val boundsBuilder = LatLngBounds.Builder()
                allBoundsCoords.forEach { boundsBuilder.include(it) }
                try {
                    map.easeCamera(CameraUpdateFactory.newLatLngBounds(boundsBuilder.build(), 90), 900)
                } catch (_: Exception) {
                    map.easeCamera(CameraUpdateFactory.newLatLngZoom(allBoundsCoords.first(), 13.5))
                }
            } else if (allBoundsCoords.size == 1) {
                map.easeCamera(CameraUpdateFactory.newLatLngZoom(allBoundsCoords.first(), 14.5))
            }

            val transitSourceId = "journey-path-source"
            val transitLayerId = "journey-path-layer"
            if (style.getLayer(transitLayerId) != null) style.removeLayer(transitLayerId)
            if (style.getSource(transitSourceId) != null) style.removeSource(transitSourceId)
            style.addSource(GeoJsonSource(transitSourceId, FeatureCollection.fromFeatures(transitLineFeatures)))
            style.addLayer(
                LineLayer(transitLayerId, transitSourceId).withProperties(
                    lineColor("#1769AA"),
                    lineWidth(4.5f),
                    lineCap("round"),
                    lineJoin("round")
                )
            )

            val walkSourceId = "journey-walk-source"
            val walkLayerId = "journey-walk-layer"
            if (style.getLayer(walkLayerId) != null) style.removeLayer(walkLayerId)
            if (style.getSource(walkSourceId) != null) style.removeSource(walkSourceId)
            style.addSource(GeoJsonSource(walkSourceId, FeatureCollection.fromFeatures(walkLineFeatures)))
            style.addLayer(
                LineLayer(walkLayerId, walkSourceId).withProperties(
                    lineColor("#2E7D32"),
                    lineWidth(4.0f),
                    lineCap("round"),
                    lineJoin("round"),
                    lineDasharray(arrayOf(2.0f, 1.8f))
                )
            )

            val stopsSourceId = "journey-stops-source"
            val stopsLayerId = "journey-stops-layer"
            if (style.getLayer(stopsLayerId) != null) style.removeLayer(stopsLayerId)
            if (style.getSource(stopsSourceId) != null) style.removeSource(stopsSourceId)
            style.addSource(GeoJsonSource(stopsSourceId, FeatureCollection.fromFeatures(markerFeatures)))
            style.addLayer(
                CircleLayer(stopsLayerId, stopsSourceId).withProperties(
                    circleColor(Expression.get("marker_color")),
                    circleRadius(7.5f),
                    circleStrokeColor("#FFFFFF"),
                    circleStrokeWidth(2.5f)
                )
            )
        }
    }

    LaunchedEffect(journeyMapInstance, walkingRoutesMap, legVisualDataMap, journey) {
        journeyMapInstance?.let { map ->
            drawDetailedRouteOnMap(map, walkingRoutesMap, legVisualDataMap)
        }
    }

    if (isMapFullScreen) {
        Box(modifier = Modifier.fillMaxSize()) {
            OfflineMapView(
                pmtilesFile = mapFile,
                modifier = Modifier.fillMaxSize(),
                initialLatitude = initialLat,
                initialLongitude = initialLon,
                initialZoom = 13.0,
                onMapReady = { map ->
                    journeyMapInstance = map
                    drawDetailedRouteOnMap(map, walkingRoutesMap, legVisualDataMap)
                }
            )
            FilledTonalButton(
                onClick = { isMapFullScreen = false },
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(16.dp),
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
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // כותרת המסך וכפתור בית קומפקטי לחזרה למסך הראשי
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                stringResource(R.string.ui_1a22ab),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f)
            )
            OutlinedIconButton(
                onClick = onGoHome,
                modifier = Modifier.size(42.dp),
                shape = CircleShape,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                JourneyHomeIconGraphic(tint = MaterialTheme.colorScheme.primary)
            }
        }

        // כרטיס סיכום המסלול העליון
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
            elevation = CardDefaults.cardElevation(2.dp)
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = "${journey.departureAt.format(journeyTimeFormatter)} ← ${journey.arrivalAt.format(journeyTimeFormatter)}",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        val transfersText = when {
                            isWalkOnly -> "הליכה רגלית בלבד"
                            journey.transfers == 0 && journey.legs.size == 1 -> "מסלול ישיר"
                            journey.transfers == 1 -> "החלפה אחת"
                            else -> "${journey.transfers} החלפות"
                        }
                        Text(
                            text = transfersText,
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                    ) {
                        Text(
                            text = "${journey.durationMinutes} דק'",
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                        )
                    }
                }

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                    itemVerticalAlignment = Alignment.CenterVertically
                ) {
                    journey.initialWalk?.let {
                        WalkingPersonIcon(size = 20.dp, tint = MaterialTheme.colorScheme.secondary)
                        if (journey.legs.isNotEmpty()) {
                            Text("←", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        } else {
                            Text(
                                text = "הליכה רגלית (${journey.durationMinutes} דק')",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.secondary
                            )
                        }
                    }
                    journey.legs.forEachIndexed { idx, leg ->
                        val badgeLabel = leg.lineNumber.ifBlank {
                            if (leg.isHeavyRail) "רכבת" else leg.lineName.take(10)
                        }
                        TransitLineBadge(
                            lineNumber = badgeLabel,
                            agencyName = leg.agencyName,
                            routeType = if (leg.isHeavyRail) "2" else if (leg.isRail) "0" else "3"
                        )
                        if (idx < journey.legs.lastIndex) {
                            Text("←", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            val nextLeg = journey.legs[idx + 1]
                            if (journey.transferWalks.containsKey(idx) || leg.toStopId != nextLeg.fromStopId) {
                                WalkingPersonIcon(size = 20.dp, tint = MaterialTheme.colorScheme.secondary)
                                Text("←", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                    journey.finalWalk?.let {
                        Text("←", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        WalkingPersonIcon(size = 20.dp, tint = MaterialTheme.colorScheme.secondary)
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilledTonalButton(
                        onClick = {
                            val summary = buildString {
                                append("פירוט מסלול נסיעה:\n")
                                append("יציאה: ${journey.departureAt.format(journeyTimeFormatter)} | הגעה: ${journey.arrivalAt.format(journeyTimeFormatter)} (${journey.durationMinutes} דק')\n\n")
                                journey.initialWalk?.let { iw ->
                                    val dist = walkingRoutesMap["initial"]?.distanceMeters?.roundToInt() ?: iw.distanceMeters.roundToInt()
                                    val walkTitle = if (isWalkOnly) "הליכה רגלית ליעד" else "הליכה לתחנה"
                                    append("$walkTitle: מ-${iw.fromName} ל-${iw.toStopName} (כ-$dist מ', ${iw.walkMinutes} דק')\n")
                                    walkingRoutesMap["initial"]?.instructions?.forEach { inst ->
                                        append("  • ${inst.text} (${inst.distanceMeters.roundToInt()} מ')\n")
                                    }
                                    append("\n")
                                }
                                journey.legs.forEachIndexed { i, leg ->
                                    val lineTitle = if (leg.lineNumber.isNotBlank()) "קו ${leg.lineNumber}" else leg.lineName.ifBlank { "רכבת" }
                                    append("${i + 1}. $lineTitle (${leg.agencyName})\n")
                                    append("   עליה: ${leg.fromStopName} בשעה ${leg.departureAt.format(journeyTimeFormatter)}\n")
                                    append("   ירידה: ${leg.toStopName} בשעה ${leg.arrivalAt.format(journeyTimeFormatter)}\n")
                                    walkingRoutesMap["transfer_$i"]?.let { tr ->
                                        append("   הליכה להחלפה (${tr.distanceMeters.roundToInt()} מ'):\n")
                                        tr.instructions.forEach { inst ->
                                            append("     • ${inst.text} (${inst.distanceMeters.roundToInt()} מ')\n")
                                        }
                                    }
                                }
                                journey.finalWalk?.let { fw ->
                                    val dist = walkingRoutesMap["final"]?.distanceMeters?.roundToInt() ?: fw.distanceMeters.roundToInt()
                                    append("הליכה מסכמת ליעד: כ-$dist מ' (${fw.walkMinutes} דק') מ-${fw.fromStopName} ל-${fw.toStopName}\n")
                                    walkingRoutesMap["final"]?.instructions?.forEach { inst ->
                                        append("  • ${inst.text} (${inst.distanceMeters.roundToInt()} מ')\n")
                                    }
                                }
                            }
                            clipboardManager.setText(AnnotatedString(summary))
                            Toast.makeText(context, "סיכום הנסיעה הועתק ללוח!", Toast.LENGTH_SHORT).show()
                        },
                        shape = RoundedCornerShape(20.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(stringResource(R.string.ui_1f9277), fontSize = 12.sp, maxLines = 1)
                    }

                    if (fare != null) {
                        FilledTonalButton(
                            onClick = { fareInfoToShow = fare },
                            shape = RoundedCornerShape(20.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(stringResource(R.string.ui_d10b6d, fare.priceNis), fontSize = 12.sp, maxLines = 1)
                        }
                    }
                }
            }
        }

        // ציר הזמן המלא (Timeline)
        Column(modifier = Modifier.fillMaxWidth()) {
            // 1. הליכה ראשונית (או הליכה רגלית בלבד)
            journey.initialWalk?.let { iw ->
                val ghWalk = walkingRoutesMap["initial"]
                val distMeters = ghWalk?.distanceMeters?.roundToInt() ?: iw.distanceMeters.roundToInt()
                val walkMins = ghWalk?.let { kotlin.math.ceil(it.estimatedSeconds / 60.0).toLong().coerceAtLeast(1L) } ?: iw.walkMinutes
                WalkTimelineSection(
                    title = if (isWalkOnly) "הליכה רגלית ליעד" else "הליכה לתחנה",
                    fromToText = "מ-${iw.fromName} ל-${iw.toStopName}",
                    distanceMeters = distMeters,
                    walkMinutes = walkMins,
                    instructions = ghWalk?.instructions.orEmpty(),
                    defaultExpanded = isWalkOnly
                )
            }

            // 2. מקטעי נסיעה והחלפות
            journey.legs.forEachIndexed { legIdx, leg ->
                val opColor = OperatorTheme.getOperatorColor(leg.agencyName)
                val visual = legVisualDataMap[legIdx]
                val intermediateStops = visual?.intermediateStops.orEmpty()
                val stopsLoaded = visual?.loaded == true
                val rideMinutes = Duration.between(leg.departureAt, leg.arrivalAt).toMinutes().coerceAtLeast(1L)
                var showIntermediateStops by remember(leg.tripId, legIdx) { mutableStateOf(false) }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .width(28.dp)
                            .fillMaxHeight(),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Box(
                            modifier = Modifier
                                .size(14.dp)
                                .background(MaterialTheme.colorScheme.surface, CircleShape)
                                .border(3.dp, opColor, CircleShape)
                        )
                        Box(
                            modifier = Modifier
                                .width(4.dp)
                                .weight(1f)
                                .background(opColor, RoundedCornerShape(2.dp))
                        )
                        Box(
                            modifier = Modifier
                                .size(14.dp)
                                .background(opColor, CircleShape)
                                .border(2.dp, MaterialTheme.colorScheme.surface, CircleShape)
                        )
                    }

                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(bottom = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = OperatorTheme.buildFromToAnnotatedText("מ-${leg.fromStopName}"),
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                text = leg.departureAt.format(journeyTimeFormatter),
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                color = opColor
                            )
                        }

                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                            border = BorderStroke(1.dp, opColor.copy(alpha = 0.25f)),
                            elevation = CardDefaults.cardElevation(1.dp)
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    val badgeLabel = leg.lineNumber.ifBlank {
                                        if (leg.isHeavyRail) "רכבת" else leg.lineName.take(10)
                                    }
                                    TransitLineBadge(
                                        lineNumber = badgeLabel,
                                        agencyName = leg.agencyName,
                                        routeType = if (leg.isHeavyRail) "2" else if (leg.isRail) "0" else "3"
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = leg.headsign.ifBlank { leg.lineName },
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        Text(
                                            text = leg.agencyName,
                                            fontSize = 11.5.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }

                                val rideMeta = if (intermediateStops.size >= 2) {
                                    "נסיעה של $rideMinutes דק' · ${intermediateStops.size - 1} תחנות"
                                } else {
                                    "נסיעה של $rideMinutes דק'"
                                }

                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = opColor.copy(alpha = 0.08f),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { showIntermediateStops = !showIntermediateStops }
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 10.dp, vertical = 7.dp),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = rideMeta,
                                            fontSize = 12.sp,
                                            color = opColor,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Text(
                                            text = if (showIntermediateStops) "הסתר תחנות ▲" else "תחנות ביניים ▼",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = opColor,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                }

                                AnimatedVisibility(visible = showIntermediateStops) {
                                    Column(
                                        modifier = Modifier
                                            .padding(top = 4.dp, start = 4.dp, end = 4.dp)
                                            .fillMaxWidth(),
                                        verticalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        if (!stopsLoaded) {
                                            Text(stringResource(R.string.ui_fbf5b8), style = MaterialTheme.typography.bodySmall)
                                        } else if (intermediateStops.isEmpty()) {
                                            Text(
                                                text = "לא זמינה רשימת תחנות ביניים לנסיעה זו",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        } else {
                                            intermediateStops.forEachIndexed { sIdx, s ->
                                                val isEndpoint = sIdx == 0 || sIdx == intermediateStops.lastIndex
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                                ) {
                                                    Box(
                                                        modifier = Modifier
                                                            .size(if (isEndpoint) 8.dp else 6.dp)
                                                            .background(
                                                                if (isEndpoint) opColor else opColor.copy(alpha = 0.45f),
                                                                CircleShape
                                                            )
                                                    )
                                                    Text(
                                                        text = "${s.name} (${s.stopCode})",
                                                        style = MaterialTheme.typography.bodySmall,
                                                        fontWeight = if (isEndpoint) FontWeight.Bold else FontWeight.Normal,
                                                        color = MaterialTheme.colorScheme.onSurface
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = OperatorTheme.buildFromToAnnotatedText("ל-${leg.toStopName}"),
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                text = leg.arrivalAt.format(journeyTimeFormatter),
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                color = opColor
                            )
                        }
                    }
                }

                if (legIdx < journey.legs.lastIndex) {
                    val nextLeg = journey.legs[legIdx + 1]
                    val waitMinutes = Duration.between(leg.arrivalAt, nextLeg.departureAt).toMinutes().coerceAtLeast(0)
                    val tw = journey.transferWalks[legIdx]
                    val sameStop = tw == null && leg.toStopId == nextLeg.fromStopId
                    val nextLineLabel = nextLeg.lineNumber.ifBlank {
                        if (nextLeg.isHeavyRail) "רכבת" else nextLeg.lineName
                    }

                    if (sameStop) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(IntrinsicSize.Min)
                                .padding(vertical = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .width(28.dp)
                                    .fillMaxHeight(),
                                contentAlignment = Alignment.Center
                            ) {
                                DottedTimelineLine(
                                    color = MaterialTheme.colorScheme.outlineVariant,
                                    modifier = Modifier.fillMaxHeight()
                                )
                                Surface(
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.secondaryContainer,
                                    modifier = Modifier.size(22.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text("⇄", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSecondaryContainer)
                                    }
                                }
                            }

                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(vertical = 4.dp)
                            ) {
                                Text(
                                    text = "המתנה להחלפה לקו $nextLineLabel באותה תחנה · $waitMinutes דק'",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                                )
                            }
                        }
                    } else {
                        val ghTransfer = walkingRoutesMap["transfer_$legIdx"]
                        val distMeters = ghTransfer?.distanceMeters?.roundToInt()
                            ?: tw?.distanceMeters?.roundToInt()
                            ?: TransitRouteEngine.calculateDistanceMeters(
                                leg.toLat, leg.toLon, nextLeg.fromLat, nextLeg.fromLon
                            )?.times(1.25)?.roundToInt()
                            ?: 120
                        val walkMins = ghTransfer?.let { kotlin.math.ceil(it.estimatedSeconds / 60.0).toLong().coerceAtLeast(1L) }
                            ?: tw?.walkMinutes
                            ?: TransitRouteEngine.estimateWalkingMinutes(distMeters.toDouble())

                        WalkTimelineSection(
                            title = "הליכה להחלפה לקו $nextLineLabel (המתנה $waitMinutes דק')",
                            fromToText = "מ-${leg.toStopName} ל-${nextLeg.fromStopName}",
                            distanceMeters = distMeters,
                            walkMinutes = walkMins,
                            instructions = ghTransfer?.instructions.orEmpty(),
                            defaultExpanded = false
                        )
                    }
                }
            }

            // 3. הליכה מסכמת ליעד
            journey.finalWalk?.let { walk ->
                val ghFinal = walkingRoutesMap["final"]
                val distMeters = ghFinal?.distanceMeters?.roundToInt() ?: walk.distanceMeters.roundToInt()
                val walkMins = ghFinal?.let { kotlin.math.ceil(it.estimatedSeconds / 60.0).toLong().coerceAtLeast(1L) } ?: walk.walkMinutes
                WalkTimelineSection(
                    title = "הליכה מסכמת ליעד",
                    fromToText = "מ-${walk.fromStopName} ל-${walk.toStopName}",
                    distanceMeters = distMeters,
                    walkMinutes = walkMins,
                    instructions = ghFinal?.instructions.orEmpty(),
                    defaultExpanded = false
                )
            }

            // סמן הגעה סופית ליעד
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = CircleShape,
                    color = Color(0xFFC62828),
                    modifier = Modifier.size(28.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text("🏁", fontSize = 13.sp)
                    }
                }
                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val destLabel = journey.finalWalk?.toStopName
                        ?: lastLeg?.toStopName
                        ?: journey.initialWalk?.toStopName.orEmpty()
                    Text(
                        text = OperatorTheme.buildFromToAnnotatedText("הגעה ל-$destLabel"),
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = journey.arrivalAt.format(journeyTimeFormatter),
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                        color = Color(0xFFC62828)
                    )
                }
            }
        }

        // חלונית המפה המוקטנת בתחתית
        if (mapStorage.isMapAvailable()) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(220.dp),
                shape = RoundedCornerShape(14.dp)
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    OfflineMapView(
                        pmtilesFile = mapFile,
                        modifier = Modifier.fillMaxSize(),
                        initialLatitude = initialLat,
                        initialLongitude = initialLon,
                        initialZoom = 13.0,
                        onMapReady = { map ->
                            journeyMapInstance = map
                            drawDetailedRouteOnMap(map, walkingRoutesMap, legVisualDataMap)
                        }
                    )
                    FilledTonalButton(
                        onClick = { isMapFullScreen = true },
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(8.dp),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Text(stringResource(R.string.ui_401142), fontSize = 11.sp)
                    }
                }
            }
        }

        OutlinedButton(
            onClick = onBack,
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(stringResource(R.string.ui_fff64f))
        }
    }
}
