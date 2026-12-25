package il.co.israeltransit.offline

import android.content.Context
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
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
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
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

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

private fun formatStopNameWithCode(name: String, stopCode: String, stopId: String = ""): String {
    if (stopId.startsWith("coord:") || stopId.startsWith("place:") || stopId.startsWith("city:")) {
        return name
    }
    val code = stopCode.trim().takeIf { it.isNotEmpty() }
        ?: stopId.takeIf { it.isNotEmpty() && it.all { ch -> ch.isDigit() } }
    return if (!code.isNullOrBlank() && !name.contains("($code)")) {
        "$name ($code)"
    } else {
        name
    }
}

private data class SegmentProjection(
    val segmentIndex: Int,
    val t: Double,
    val projLat: Double,
    val projLon: Double,
    val distMeters: Double
)

private fun projectOntoShapeSegments(
    shapePoints: List<Pair<Double, Double>>,
    targetLat: Double,
    targetLon: Double,
    startSegIdx: Int = 0,
    endSegIdxInclusive: Int = (shapePoints.size - 2).coerceAtLeast(0),
    minTOnStartSeg: Double = 0.0
): SegmentProjection {
    val safeStart = startSegIdx.coerceIn(0, (shapePoints.size - 2).coerceAtLeast(0))
    val safeEnd = endSegIdxInclusive.coerceIn(safeStart, (shapePoints.size - 2).coerceAtLeast(0))
    val cosLat = cos(Math.toRadians(targetLat)).coerceAtLeast(0.1)

    var best = SegmentProjection(
        segmentIndex = safeStart,
        t = minTOnStartSeg.coerceIn(0.0, 1.0),
        projLat = shapePoints[safeStart].first,
        projLon = shapePoints[safeStart].second,
        distMeters = Double.MAX_VALUE
    )

    for (i in safeStart..safeEnd) {
        val (aLat, aLon) = shapePoints[i]
        val (bLat, bLon) = shapePoints[i + 1]
        val abx = (bLon - aLon) * cosLat
        val aby = bLat - aLat
        val apx = (targetLon - aLon) * cosLat
        val apy = targetLat - aLat
        val lenSq = abx * abx + aby * aby
        val rawT = if (lenSq > 1e-14) ((apx * abx + apy * aby) / lenSq).coerceIn(0.0, 1.0) else 0.0
        val t = if (i == safeStart) rawT.coerceAtLeast(minTOnStartSeg) else rawT
        val pLat = aLat + t * (bLat - aLat)
        val pLon = aLon + t * (bLon - aLon)
        val dist = TransitRouteEngine.calculateDistanceMeters(targetLat, targetLon, pLat, pLon) ?: continue
        if (dist < best.distMeters) {
            best = SegmentProjection(i, t, pLat, pLon, dist)
        }
    }
    return best
}

private data class InsertedStopWaypoint(
    val segmentIndex: Int,
    val t: Double,
    val lat: Double,
    val lon: Double
)

private fun sliceShapeWithStops(
    shapePoints: List<Pair<Double, Double>>,
    slicedStops: List<TransitRepository.RouteStop>,
    fromLat: Double?,
    fromLon: Double?,
    toLat: Double?,
    toLon: Double?
): List<Pair<Double, Double>> {
    if (shapePoints.size < 2 || fromLat == null || fromLon == null || toLat == null || toLon == null) {
        return shapePoints
    }

    val startProj = projectOntoShapeSegments(shapePoints, fromLat, fromLon, 0)
    val endProj = projectOntoShapeSegments(
        shapePoints = shapePoints,
        targetLat = toLat,
        targetLon = toLon,
        startSegIdx = startProj.segmentIndex,
        minTOnStartSeg = startProj.t
    )

    if (endProj.segmentIndex < startProj.segmentIndex ||
        (endProj.segmentIndex == startProj.segmentIndex && endProj.t <= startProj.t)
    ) {
        val fallback = ArrayList<Pair<Double, Double>>(slicedStops.size + 2)
        fallback.add(fromLat to fromLon)
        if (slicedStops.size > 2) {
            for (i in 1 until slicedStops.lastIndex) {
                val s = slicedStops[i]
                if (s.latitude != null && s.longitude != null) {
                    fallback.add(s.latitude to s.longitude)
                }
            }
        }
        fallback.add(toLat to toLon)
        return fallback
    }

    // הטלת תחנות הביניים לפי סדר נסיעתן לאורך תוואי הכביש כדי שהקו יעבור דרכן ללא סטייה
    val insertedWaypoints = ArrayList<InsertedStopWaypoint>()
    if (slicedStops.size > 2) {
        var cursorSeg = startProj.segmentIndex
        var cursorT = startProj.t
        for (i in 1 until slicedStops.lastIndex) {
            val st = slicedStops[i]
            val sLat = st.latitude ?: continue
            val sLon = st.longitude ?: continue
            val proj = projectOntoShapeSegments(
                shapePoints = shapePoints,
                targetLat = sLat,
                targetLon = sLon,
                startSegIdx = cursorSeg,
                endSegIdxInclusive = endProj.segmentIndex,
                minTOnStartSeg = cursorT
            )
            if (proj.distMeters <= 85.0 &&
                (proj.segmentIndex < endProj.segmentIndex || proj.t <= endProj.t)
            ) {
                insertedWaypoints.add(InsertedStopWaypoint(proj.segmentIndex, proj.t, sLat, sLon))
                cursorSeg = proj.segmentIndex
                cursorT = proj.t
            }
        }
    }

    val waypointsBySeg = insertedWaypoints.groupBy { it.segmentIndex }
    val result = ArrayList<Pair<Double, Double>>(
        (endProj.segmentIndex - startProj.segmentIndex) + insertedWaypoints.size + 6
    )

    // חיבור מדויק מנקודת העלייה אל ציר הכביש
    result.add(fromLat to fromLon)
    if (startProj.distMeters > 4.0) {
        result.add(startProj.projLat to startProj.projLon)
    }

    for (seg in startProj.segmentIndex..endProj.segmentIndex) {
        val segWaypoints = waypointsBySeg[seg].orEmpty()
        for (wp in segWaypoints) {
            val last = result.lastOrNull()
            val dLast = if (last != null) {
                TransitRouteEngine.calculateDistanceMeters(last.first, last.second, wp.lat, wp.lon) ?: 99.0
            } else 99.0
            if (dLast > 2.0) {
                result.add(wp.lat to wp.lon)
            }
        }

        if (seg < endProj.segmentIndex) {
            val nextVertex = shapePoints[seg + 1]
            val dStart = TransitRouteEngine.calculateDistanceMeters(
                startProj.projLat, startProj.projLon, nextVertex.first, nextVertex.second
            ) ?: 99.0
            val dEnd = TransitRouteEngine.calculateDistanceMeters(
                nextVertex.first, nextVertex.second, endProj.projLat, endProj.projLon
            ) ?: 99.0

            val nearInsertedStop = segWaypoints.any { wp ->
                (TransitRouteEngine.calculateDistanceMeters(wp.lat, wp.lon, nextVertex.first, nextVertex.second) ?: 99.0) < 10.0
            } || waypointsBySeg[seg + 1].orEmpty().any { wp ->
                (TransitRouteEngine.calculateDistanceMeters(wp.lat, wp.lon, nextVertex.first, nextVertex.second) ?: 99.0) < 10.0
            }

            if (!nearInsertedStop &&
                (seg > startProj.segmentIndex || dStart > 6.0) &&
                (seg + 1 < endProj.segmentIndex || dEnd > 6.0)
            ) {
                result.add(nextVertex)
            }
        }
    }

    // חיבור מדויק מציר הכביש אל נקודת הירידה
    if (endProj.distMeters > 4.0) {
        val last = result.lastOrNull()
        val dLast = if (last != null) {
            TransitRouteEngine.calculateDistanceMeters(last.first, last.second, endProj.projLat, endProj.projLon) ?: 99.0
        } else 99.0
        if (dLast > 2.0) {
            result.add(endProj.projLat to endProj.projLon)
        }
    }
    result.add(toLat to toLon)

    return if (result.size >= 2) result else listOf(fromLat to fromLon, toLat to toLon)
}

private fun bearingDegrees(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val phi1 = Math.toRadians(lat1)
    val phi2 = Math.toRadians(lat2)
    val dLambda = Math.toRadians(lon2 - lon1)
    val y = sin(dLambda) * cos(phi2)
    val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLambda)
    return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
}

private fun compassTextLocalized(context: Context, bearing: Double): String {
    val sector = (((bearing % 360.0) + 360.0) % 360.0 + 22.5).toInt() / 45 % 8
    val resId = when (sector) {
        0 -> R.string.compass_north
        1 -> R.string.compass_northeast
        2 -> R.string.compass_east
        3 -> R.string.compass_southeast
        4 -> R.string.compass_south
        5 -> R.string.compass_southwest
        6 -> R.string.compass_west
        else -> R.string.compass_northwest
    }
    return context.getString(resId)
}

private fun computeArrivalHeadingDegrees(points: List<Pair<Double, Double>>): Double? {
    if (points.size < 2) return null
    val end = points.last()
    for (i in (points.lastIndex - 1) downTo 0) {
        val prev = points[i]
        val d = TransitRouteEngine.calculateDistanceMeters(prev.first, prev.second, end.first, end.second) ?: continue
        if (d >= 12.0 || i == 0) {
            return if (d >= 2.0) bearingDegrees(prev.first, prev.second, end.first, end.second) else null
        }
    }
    return null
}

private fun computeWalkStartHeadingDegrees(route: WalkingRoute): Double? {
    val pts = route.points
    if (pts.size < 2) return null
    val start = pts.first()
    for (i in 1 until pts.size) {
        val next = pts[i]
        val d = TransitRouteEngine.calculateDistanceMeters(start.latitude, start.longitude, next.latitude, next.longitude)
            ?: continue
        if (d >= 10.0 || i == pts.lastIndex) {
            return if (d >= 2.0) bearingDegrees(start.latitude, start.longitude, next.latitude, next.longitude) else null
        }
    }
    return null
}

private fun buildExitDirectionInstruction(
    context: Context,
    route: WalkingRoute?,
    busArrivalHeading: Double?,
    fromLat: Double?,
    fromLon: Double?,
    toLat: Double?,
    toLon: Double?,
    isExitingTransit: Boolean
): WalkingInstruction? {
    val walkHeading = route?.let { computeWalkStartHeadingDegrees(it) }
        ?: if (fromLat != null && fromLon != null && toLat != null && toLon != null) {
            val d = TransitRouteEngine.calculateDistanceMeters(fromLat, fromLon, toLat, toLon) ?: 0.0
            if (d >= 2.0) bearingDegrees(fromLat, fromLon, toLat, toLon) else null
        } else null

    walkHeading ?: return null
    val compass = compassTextLocalized(context, walkHeading)

    if (isExitingTransit && busArrivalHeading != null) {
        val diff = ((walkHeading - busArrivalHeading + 540.0) % 360.0) - 180.0
        val relativeTurn = context.getString(
            when {
                diff in -40.0..40.0 -> R.string.walk_exit_straight
                diff in 40.0..140.0 -> R.string.walk_exit_right
                diff in -140.0..-40.0 -> R.string.walk_exit_left
                else -> R.string.walk_exit_turn_around
            }
        )
        val firstStreet = route?.instructions?.firstOrNull()?.streetName?.let {
            context.getString(R.string.walk_exit_onto_street, it)
        } ?: ""
        return WalkingInstruction(
            text = context.getString(R.string.walk_exit_with_compass, relativeTurn, compass, firstStreet),
            distanceMeters = 0.0,
            streetName = null
        )
    }

    if (route == null) {
        return WalkingInstruction(
            text = context.getString(R.string.walk_start_compass_to_dest, compass),
            distanceMeters = TransitRouteEngine.calculateDistanceMeters(fromLat, fromLon, toLat, toLon) ?: 0.0,
            streetName = null
        )
    }
    return null
}

private fun enhanceInstructions(
    context: Context,
    route: WalkingRoute?,
    busArrivalHeading: Double?,
    fromLat: Double?,
    fromLon: Double?,
    toLat: Double?,
    toLon: Double?,
    isExitingTransit: Boolean
): List<WalkingInstruction> {
    val base = route?.instructions.orEmpty()
    val exitHint = buildExitDirectionInstruction(
        context = context,
        route = route,
        busArrivalHeading = busArrivalHeading,
        fromLat = fromLat,
        fromLon = fromLon,
        toLat = toLat,
        toLon = toLon,
        isExitingTransit = isExitingTransit
    ) ?: return base

    if (base.isEmpty()) return listOf(exitHint)
    return if (isExitingTransit) {
        val first = base.first()
        val isRedundantFirst = first.text.startsWith("צא לדרך") ||
            first.text.startsWith("Head ", ignoreCase = true)
        if (isRedundantFirst) {
            val exitHintWithDistance = if (exitHint.distanceMeters < 5.0 && first.distanceMeters >= 5.0) {
                exitHint.copy(distanceMeters = first.distanceMeters)
            } else {
                exitHint
            }
            listOf(exitHintWithDistance) + base.drop(1)
        } else {
            listOf(exitHint) + base
        }
    } else {
        base
    }
}

private fun instructionDirectionSymbol(text: String): String {
    return when {
        text.contains("לאחור") ||
            text.contains("turn around", ignoreCase = true) ||
            text.contains("u-turn", ignoreCase = true) -> "↩"
        text.contains("ימינה") || text.contains("right", ignoreCase = true) -> "↱"
        text.contains("שמאלה") || text.contains("left", ignoreCase = true) -> "↰"
        text.contains("כיכר") ||
            text.contains("מעגל") ||
            text.contains("roundabout", ignoreCase = true) -> "↻"
        text.contains("יעד") ||
            text.contains("הגעת") ||
            text.contains("destination", ignoreCase = true) ||
            text.contains("arrive", ignoreCase = true) -> "🏁"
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
                    WalkingPersonIcon(size = 18.dp, tint = walkGreen, animated = true)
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
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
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
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = walkGreen.copy(alpha = 0.14f)
                    ) {
                        Text(
                            text = stringResource(R.string.journey_walk_minutes_meters, walkMinutes, distanceMeters),
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = walkGreen,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }

                Text(
                    text = OperatorTheme.buildFromToAnnotatedText(fromToText),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface
                )

                if (instructions.isNotEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = walkGreen.copy(alpha = 0.11f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { expanded = !expanded }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 7.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.journey_walk_instructions_title),
                                fontSize = 12.sp,
                                color = walkGreen,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false
                            )
                            Text(
                                text = stringResource(
                                    if (expanded) R.string.journey_hide_instructions else R.string.journey_show_instructions
                                ),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                color = walkGreen,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }

                    AnimatedVisibility(visible = expanded) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            HorizontalDivider(color = walkGreen.copy(alpha = 0.2f))
                            instructions.forEach { inst ->
                                val distSuffix = if (inst.distanceMeters >= 5) {
                                    stringResource(R.string.journey_distance_meters_paren, inst.distanceMeters.roundToInt())
                                } else {
                                    ""
                                }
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
}

private fun formatJourneyDetailsSummaryHeader(
    context: Context,
    journey: TransitRouteEngine.Journey,
    totalWalkMins: Long
): String {
    if (journey.legs.isEmpty()) return context.getString(R.string.journey_walk_only_label)
    if (journey.legs.size == 1 && totalWalkMins == 0L) return context.getString(R.string.journey_direct_route_label)
    val busLabel = context.resources.getQuantityString(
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
        context.getString(R.string.journey_summary_buses_and_walk, busLabel, walkText)
    } else {
        busLabel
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
    onGoHome: () -> Unit = onBack,
    onNavigateToLine: ((routeId: String, lineNumber: String) -> Unit)? = null
) {
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current
    val scrollState = rememberScrollState()
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val dirArrow = if (isRtl) "←" else "→"
    fun bidi(text: String): String = if (isRtl || text.isBlank()) text else "\u2068$text\u2069"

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
        val formattedPrice = String.format(Locale.US, "%.2f", fare.priceNis)
        AlertDialog(
            onDismissRequest = { fareInfoToShow = null },
            title = { Text(stringResource(R.string.ui_0e0b84)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(R.string.ui_0e4472, formattedPrice),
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
    val initialLat = journey.initialWalk?.fromLat ?: firstLeg?.fromLat ?: 31.7683
    val initialLon = journey.initialWalk?.fromLon ?: firstLeg?.fromLon ?: 35.2137
    val mapFile: File = mapStorage.getMapFile()

    val fare = remember(journey) {
        if (isWalkOnly) null
        else FareCalculator.calculateJourneyFare(
            context = context,
            legs = journey.legs,
            durationMinutes = journey.durationMinutes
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
                    sliceShapeWithStops(rawShape, slicedStops, leg.fromLat, leg.fromLon, leg.toLat, leg.toLon)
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

    fun buildConnectedWalkPoints(
        ghRoute: WalkingRoute?,
        fromLat: Double?,
        fromLon: Double?,
        toLat: Double?,
        toLon: Double?,
        allBoundsCoords: MutableList<LatLng>
    ): List<Point> {
        val pts = ArrayList<Point>()
        if (fromLat != null && fromLon != null) {
            allBoundsCoords.add(LatLng(fromLat, fromLon))
            pts.add(Point.fromLngLat(fromLon, fromLat))
        }
        if (ghRoute != null && ghRoute.points.isNotEmpty()) {
            ghRoute.points.forEach { wp ->
                allBoundsCoords.add(LatLng(wp.latitude, wp.longitude))
                pts.add(Point.fromLngLat(wp.longitude, wp.latitude))
            }
        }
        if (toLat != null && toLon != null) {
            allBoundsCoords.add(LatLng(toLat, toLon))
            pts.add(Point.fromLngLat(toLon, toLat))
        }
        return pts
    }

    fun drawDetailedRouteOnMap(
        map: MapLibreMap,
        walks: Map<String, WalkingRoute>,
        visuals: Map<Int, LegPatternVisualData>,
        fullScreen: Boolean
    ) {
        map.getStyle { style ->
            if (!style.isFullyLoaded) return@getStyle

            val allBoundsCoords = mutableListOf<LatLng>()
            val transitLineFeatures = mutableListOf<Feature>()
            val walkLineFeatures = mutableListOf<Feature>()
            val intermediateStopFeatures = mutableListOf<Feature>()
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
                val pts = buildConnectedWalkPoints(
                    ghRoute = walks["initial"],
                    fromLat = iw.fromLat,
                    fromLon = iw.fromLon,
                    toLat = iw.toLat,
                    toLon = iw.toLon,
                    allBoundsCoords = allBoundsCoords
                )
                if (pts.size >= 2) {
                    walkLineFeatures.add(Feature.fromGeometry(LineString.fromLngLats(pts)))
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

                // תחנות ביניים (נקודות קטנות מתחת לתחנות העלייה/ירידה ומחוברות לקו)
                if (visual != null && visual.intermediateStops.size > 2) {
                    for (sIdx in 1 until visual.intermediateStops.lastIndex) {
                        val st = visual.intermediateStops[sIdx]
                        val sLat = st.latitude
                        val sLon = st.longitude
                        if (sLat != null && sLon != null) {
                            intermediateStopFeatures.add(
                                Feature.fromGeometry(Point.fromLngLat(sLon, sLat))
                            )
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
                        val pts = buildConnectedWalkPoints(
                            ghRoute = walks["transfer_$idx"],
                            fromLat = fLat,
                            fromLon = fLon,
                            toLat = tLat,
                            toLon = tLon,
                            allBoundsCoords = allBoundsCoords
                        )
                        if (pts.size >= 2) {
                            walkLineFeatures.add(Feature.fromGeometry(LineString.fromLngLats(pts)))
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
                val pts = buildConnectedWalkPoints(
                    ghRoute = walks["final"],
                    fromLat = fw.fromLat,
                    fromLon = fw.fromLon,
                    toLat = fw.toLat,
                    toLon = fw.toLon,
                    allBoundsCoords = allBoundsCoords
                )
                if (pts.size >= 2) {
                    walkLineFeatures.add(Feature.fromGeometry(LineString.fromLngLats(pts)))
                }
            }

            if (allBoundsCoords.size >= 2) {
                val boundsBuilder = LatLngBounds.Builder()
                allBoundsCoords.forEach { boundsBuilder.include(it) }
                val paddingPx = if (fullScreen) 110 else 55
                try {
                    map.easeCamera(CameraUpdateFactory.newLatLngBounds(boundsBuilder.build(), paddingPx), 800)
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

            val interSourceId = "journey-intermediate-stops-source"
            val interLayerId = "journey-intermediate-stops-layer"
            if (style.getLayer(interLayerId) != null) style.removeLayer(interLayerId)
            if (style.getSource(interSourceId) != null) style.removeSource(interSourceId)
            style.addSource(GeoJsonSource(interSourceId, FeatureCollection.fromFeatures(intermediateStopFeatures)))
            style.addLayer(
                CircleLayer(interLayerId, interSourceId).withProperties(
                    circleColor("#1976D2"),
                    circleRadius(4.2f),
                    circleStrokeColor("#FFFFFF"),
                    circleStrokeWidth(1.5f)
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

    LaunchedEffect(journeyMapInstance, walkingRoutesMap, legVisualDataMap, journey, isMapFullScreen) {
        journeyMapInstance?.let { map ->
            drawDetailedRouteOnMap(map, walkingRoutesMap, legVisualDataMap, isMapFullScreen)
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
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
            val totalWalkMinsSummary = (journey.initialWalk?.walkMinutes ?: 0L) +
                (journey.finalWalk?.walkMinutes ?: 0L) +
                journey.transferWalks.values.sumOf { it.walkMinutes }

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
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${journey.departureAt.format(journeyTimeFormatter)} $dirArrow ${journey.arrivalAt.format(journeyTimeFormatter)}",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = formatJourneyDetailsSummaryHeader(context, journey, totalWalkMinsSummary),
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                        ) {
                            Text(
                                text = stringResource(R.string.ui_c16405, journey.durationMinutes),
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                softWrap = false,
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
                            WalkingPersonIcon(size = 20.dp, tint = MaterialTheme.colorScheme.secondary, animated = true)
                            if (journey.legs.isNotEmpty()) {
                                Text(dirArrow, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            } else {
                                Text(
                                    text = stringResource(R.string.journey_walk_only_duration, journey.durationMinutes),
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.secondary
                                )
                            }
                        }
                        journey.legs.forEachIndexed { idx, leg ->
                            val badgeLabel = leg.lineNumber.ifBlank {
                                if (leg.isHeavyRail) stringResource(R.string.common_train) else leg.lineName.take(10)
                            }
                            val canOpenLine = onNavigateToLine != null && leg.routeId.isNotBlank()
                            TransitLineBadge(
                                lineNumber = badgeLabel,
                                agencyName = leg.agencyName,
                                routeType = if (leg.isHeavyRail) "2" else if (leg.isRail) "0" else "3",
                                modifier = if (canOpenLine) {
                                    Modifier.clickable { onNavigateToLine?.invoke(leg.routeId, leg.lineNumber) }
                                } else {
                                    Modifier
                                }
                            )
                            if (idx < journey.legs.lastIndex) {
                                Text(dirArrow, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                val nextLeg = journey.legs[idx + 1]
                                if (journey.transferWalks.containsKey(idx) || leg.toStopId != nextLeg.fromStopId) {
                                    WalkingPersonIcon(size = 20.dp, tint = MaterialTheme.colorScheme.secondary, animated = true)
                                    Text(dirArrow, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                        journey.finalWalk?.let {
                            Text(dirArrow, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            WalkingPersonIcon(size = 20.dp, tint = MaterialTheme.colorScheme.secondary, animated = true)
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilledTonalButton(
                            onClick = {
                                val summary = buildString {
                                    append(context.getString(R.string.journey_clipboard_header))
                                    append("\n")
                                    append(
                                        context.getString(
                                            R.string.journey_clipboard_times,
                                            journey.departureAt.format(journeyTimeFormatter),
                                            journey.arrivalAt.format(journeyTimeFormatter),
                                            journey.durationMinutes
                                        )
                                    )
                                    append("\n\n")
                                    journey.initialWalk?.let { iw ->
                                        val ghInit = walkingRoutesMap["initial"]
                                        val dist = ghInit?.distanceMeters?.roundToInt() ?: iw.distanceMeters.roundToInt()
                                        val walkTitle = context.getString(
                                            if (isWalkOnly) R.string.journey_walk_only_to_dest else R.string.journey_walk_to_stop
                                        )
                                        val toLabel = formatStopNameWithCode(iw.toStopName, iw.toStopCode, iw.toStopId)
                                        append(
                                            context.getString(
                                                R.string.journey_clipboard_walk_span,
                                                walkTitle,
                                                iw.fromName,
                                                toLabel,
                                                dist,
                                                iw.walkMinutes
                                            )
                                        )
                                        append("\n")
                                        enhanceInstructions(
                                            context = context,
                                            route = ghInit,
                                            busArrivalHeading = null,
                                            fromLat = iw.fromLat,
                                            fromLon = iw.fromLon,
                                            toLat = iw.toLat,
                                            toLon = iw.toLon,
                                            isExitingTransit = false
                                        ).forEach { inst ->
                                            val distSuffix = if (inst.distanceMeters >= 5) {
                                                context.getString(R.string.journey_distance_meters_paren, inst.distanceMeters.roundToInt())
                                            } else {
                                                ""
                                            }
                                            append("  • ${inst.text}$distSuffix\n")
                                        }
                                        append("\n")
                                    }
                                    journey.legs.forEachIndexed { i, leg ->
                                        val lineTitle = if (leg.lineNumber.isNotBlank()) {
                                            context.getString(R.string.ui_e041ba, leg.lineNumber)
                                        } else {
                                            leg.lineName.ifBlank { context.getString(R.string.common_train) }
                                        }
                                        val fromLabel = formatStopNameWithCode(leg.fromStopName, leg.fromStopCode, leg.fromStopId)
                                        val toLabel = formatStopNameWithCode(leg.toStopName, leg.toStopCode, leg.toStopId)
                                        append("${i + 1}. $lineTitle (${leg.agencyName})\n")
                                        append(
                                            context.getString(
                                                R.string.journey_clipboard_board,
                                                fromLabel,
                                                leg.departureAt.format(journeyTimeFormatter)
                                            )
                                        )
                                        append("\n")
                                        append(
                                            context.getString(
                                                R.string.journey_clipboard_alight,
                                                toLabel,
                                                leg.arrivalAt.format(journeyTimeFormatter)
                                            )
                                        )
                                        append("\n")
                                        walkingRoutesMap["transfer_$i"]?.let { tr ->
                                            append(
                                                context.getString(
                                                    R.string.journey_clipboard_transfer_walk,
                                                    tr.distanceMeters.roundToInt()
                                                )
                                            )
                                            append("\n")
                                            val busHeading = legVisualDataMap[i]?.mapPathPoints?.let { computeArrivalHeadingDegrees(it) }
                                            val nextLeg = journey.legs.getOrNull(i + 1)
                                            enhanceInstructions(
                                                context = context,
                                                route = tr,
                                                busArrivalHeading = busHeading,
                                                fromLat = leg.toLat,
                                                fromLon = leg.toLon,
                                                toLat = nextLeg?.fromLat,
                                                toLon = nextLeg?.fromLon,
                                                isExitingTransit = true
                                            ).forEach { inst ->
                                                val distSuffix = if (inst.distanceMeters >= 5) {
                                                    context.getString(R.string.journey_distance_meters_paren, inst.distanceMeters.roundToInt())
                                                } else {
                                                    ""
                                                }
                                                append("     • ${inst.text}$distSuffix\n")
                                            }
                                        }
                                    }
                                    journey.finalWalk?.let { fw ->
                                        val ghFin = walkingRoutesMap["final"]
                                        val dist = ghFin?.distanceMeters?.roundToInt() ?: fw.distanceMeters.roundToInt()
                                        val fromLabel = formatStopNameWithCode(fw.fromStopName, fw.fromStopCode, fw.fromStopId)
                                        val toLabel = formatStopNameWithCode(fw.toStopName, fw.toStopCode, fw.toStopId)
                                        append(
                                            context.getString(
                                                R.string.journey_clipboard_final_walk,
                                                dist,
                                                fw.walkMinutes,
                                                fromLabel,
                                                toLabel
                                            )
                                        )
                                        append("\n")
                                        val lastHeading = legVisualDataMap[journey.legs.lastIndex]?.mapPathPoints?.let { computeArrivalHeadingDegrees(it) }
                                        enhanceInstructions(
                                            context = context,
                                            route = ghFin,
                                            busArrivalHeading = lastHeading,
                                            fromLat = fw.fromLat,
                                            fromLon = fw.fromLon,
                                            toLat = fw.toLat,
                                            toLon = fw.toLon,
                                            isExitingTransit = !isWalkOnly
                                        ).forEach { inst ->
                                            val distSuffix = if (inst.distanceMeters >= 5) {
                                                context.getString(R.string.journey_distance_meters_paren, inst.distanceMeters.roundToInt())
                                            } else {
                                                ""
                                            }
                                            append("  • ${inst.text}$distSuffix\n")
                                        }
                                    }
                                }
                                clipboardManager.setText(AnnotatedString(summary))
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.journey_copied_toast),
                                    Toast.LENGTH_SHORT
                                ).show()
                            },
                            shape = RoundedCornerShape(20.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                text = stringResource(R.string.ui_1f9277),
                                fontSize = 12.sp,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        if (fare != null) {
                            val formattedBtnPrice = String.format(Locale.US, "%.2f", fare.priceNis)
                            FilledTonalButton(
                                onClick = { fareInfoToShow = fare },
                                shape = RoundedCornerShape(20.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    text = stringResource(R.string.ui_d10b6d, formattedBtnPrice),
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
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
                    val toStopLabel = formatStopNameWithCode(iw.toStopName, iw.toStopCode, iw.toStopId)
                    val initialInstructions = enhanceInstructions(
                        context = context,
                        route = ghWalk,
                        busArrivalHeading = null,
                        fromLat = iw.fromLat,
                        fromLon = iw.fromLon,
                        toLat = iw.toLat,
                        toLon = iw.toLon,
                        isExitingTransit = false
                    )
                    WalkTimelineSection(
                        title = stringResource(
                            if (isWalkOnly) R.string.journey_walk_only_to_dest else R.string.journey_walk_to_stop
                        ),
                        fromToText = stringResource(
                            R.string.journey_from_to_inline,
                            bidi(iw.fromName),
                            bidi(toStopLabel)
                        ),
                        distanceMeters = distMeters,
                        walkMinutes = walkMins,
                        instructions = initialInstructions,
                        defaultExpanded = false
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

                    val fromStopTitle = formatStopNameWithCode(leg.fromStopName, leg.fromStopCode, leg.fromStopId)
                    val toStopTitle = formatStopNameWithCode(leg.toStopName, leg.toStopCode, leg.toStopId)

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
                                    text = OperatorTheme.buildFromToAnnotatedText(
                                        stringResource(R.string.journey_from_prefix, bidi(fromStopTitle))
                                    ),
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
                                    val canOpenLine = onNavigateToLine != null && leg.routeId.isNotBlank()
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .then(
                                                if (canOpenLine) {
                                                    Modifier.clickable {
                                                        onNavigateToLine?.invoke(leg.routeId, leg.lineNumber)
                                                    }
                                                } else {
                                                    Modifier
                                                }
                                            ),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        val badgeLabel = leg.lineNumber.ifBlank {
                                            if (leg.isHeavyRail) stringResource(R.string.common_train) else leg.lineName.take(10)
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
                                        if (canOpenLine) {
                                            Text(
                                                text = dirArrow,
                                                fontSize = 14.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = opColor
                                            )
                                        }
                                    }

                                    val stopSteps = (intermediateStops.size - 1).coerceAtLeast(0)
                                    val rideText = pluralStringResource(
                                        R.plurals.journey_ride_minutes,
                                        rideMinutes.toInt(),
                                        rideMinutes.toInt()
                                    )
                                    val rideMeta = if (intermediateStops.size >= 2) {
                                        val stopsText = pluralStringResource(
                                            R.plurals.line_stops_count,
                                            stopSteps,
                                            stopSteps
                                        )
                                        "$rideText · $stopsText"
                                    } else {
                                        rideText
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
                                                text = stringResource(
                                                    if (showIntermediateStops) R.string.journey_hide_stops else R.string.journey_show_stops
                                                ),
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
                                                    text = stringResource(R.string.journey_no_intermediate_stops),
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
                                    text = OperatorTheme.buildFromToAnnotatedText(
                                        stringResource(R.string.journey_to_prefix, bidi(toStopTitle))
                                    ),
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
                        val totalGapMinutes = Duration.between(leg.arrivalAt, nextLeg.departureAt).toMinutes().coerceAtLeast(0)
                        val tw = journey.transferWalks[legIdx]
                        val sameStop = tw == null && leg.toStopId == nextLeg.fromStopId
                        val nextLineLabel = nextLeg.lineNumber.ifBlank {
                            if (nextLeg.isHeavyRail) stringResource(R.string.common_train) else nextLeg.lineName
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
                                        text = stringResource(
                                            R.string.journey_transfer_same_stop_wait,
                                            nextLineLabel,
                                            totalGapMinutes
                                        ),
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
                            val waitAfterWalk = (totalGapMinutes - walkMins).coerceAtLeast(0L)

                            val nextFromTitle = formatStopNameWithCode(nextLeg.fromStopName, nextLeg.fromStopCode, nextLeg.fromStopId)
                            val busHeading = visual?.mapPathPoints?.let { computeArrivalHeadingDegrees(it) }
                            val transferInstructions = enhanceInstructions(
                                context = context,
                                route = ghTransfer,
                                busArrivalHeading = busHeading,
                                fromLat = tw?.fromLat ?: leg.toLat,
                                fromLon = tw?.fromLon ?: leg.toLon,
                                toLat = tw?.toLat ?: nextLeg.fromLat,
                                toLon = tw?.toLon ?: nextLeg.fromLon,
                                isExitingTransit = true
                            )

                            WalkTimelineSection(
                                title = stringResource(
                                    R.string.journey_transfer_walk_title,
                                    nextLineLabel,
                                    waitAfterWalk
                                ),
                                fromToText = stringResource(
                                    R.string.journey_from_to_inline,
                                    bidi(toStopTitle),
                                    bidi(nextFromTitle)
                                ),
                                distanceMeters = distMeters,
                                walkMinutes = walkMins,
                                instructions = transferInstructions,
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
                    val fromLabel = formatStopNameWithCode(walk.fromStopName, walk.fromStopCode, walk.fromStopId)
                    val toLabel = formatStopNameWithCode(walk.toStopName, walk.toStopCode, walk.toStopId)
                    val lastBusHeading = legVisualDataMap[journey.legs.lastIndex]?.mapPathPoints?.let { computeArrivalHeadingDegrees(it) }
                    val finalInstructions = enhanceInstructions(
                        context = context,
                        route = ghFinal,
                        busArrivalHeading = lastBusHeading,
                        fromLat = walk.fromLat,
                        fromLon = walk.fromLon,
                        toLat = walk.toLat,
                        toLon = walk.toLon,
                        isExitingTransit = !isWalkOnly
                    )
                    WalkTimelineSection(
                        title = stringResource(R.string.journey_final_walk_title),
                        fromToText = stringResource(
                            R.string.journey_from_to_inline,
                            bidi(fromLabel),
                            bidi(toLabel)
                        ),
                        distanceMeters = distMeters,
                        walkMinutes = walkMins,
                        instructions = finalInstructions,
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
                        val lastLeg = journey.legs.lastOrNull()
                        val destLabel = when {
                            journey.finalWalk != null -> formatStopNameWithCode(
                                journey.finalWalk.toStopName, journey.finalWalk.toStopCode, journey.finalWalk.toStopId
                            )
                            lastLeg != null -> formatStopNameWithCode(
                                lastLeg.toStopName, lastLeg.toStopCode, lastLeg.toStopId
                            )
                            journey.initialWalk != null -> formatStopNameWithCode(
                                journey.initialWalk.toStopName, journey.initialWalk.toStopCode, journey.initialWalk.toStopId
                            )
                            else -> ""
                        }
                        Text(
                            text = OperatorTheme.buildFromToAnnotatedText(
                                stringResource(R.string.journey_arrive_at_dest, bidi(destLabel))
                            ),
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

            // חלונית המפה המוקטנת בתחתית (מוסרת רק בעת מסך מלא כדי לשמור על גלילה ומניעת כפילות MapView)
            if (mapStorage.isMapAvailable() && !isMapFullScreen) {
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
                                drawDetailedRouteOnMap(map, walkingRoutesMap, legVisualDataMap, false)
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

        if (isMapFullScreen && mapStorage.isMapAvailable()) {
            Box(modifier = Modifier.fillMaxSize()) {
                OfflineMapView(
                    pmtilesFile = mapFile,
                    modifier = Modifier.fillMaxSize(),
                    initialLatitude = initialLat,
                    initialLongitude = initialLon,
                    initialZoom = 13.0,
                    onMapReady = { map ->
                        journeyMapInstance = map
                        drawDetailedRouteOnMap(map, walkingRoutesMap, legVisualDataMap, true)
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
        }
    }
}
