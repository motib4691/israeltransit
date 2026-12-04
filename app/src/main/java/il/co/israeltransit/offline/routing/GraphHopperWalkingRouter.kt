package il.co.israeltransit.offline.routing

import android.content.Context
import il.co.israeltransit.offline.maps.OfflineMapStorage
import java.io.File
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * שכבת התיאום והמדיניות לחישוב מסלולי הליכה:
 * מחליטה מתי להפעיל את מנוע GraphHopperEngine, שומרת מטמון (Cache) למהירות,
 * ומוסיפה כיווני יציאה ותרגום נקי לעברית להוראות ההליכה.
 */
class GraphHopperWalkingRouter(context: Context) {

    private val mapStorage = OfflineMapStorage(context.applicationContext)

    companion object {
        private const val MAX_CACHE_ENTRIES = 300
        private const val MAX_VISITED_NODES_LIMIT = 120_000
        private const val MIN_ROUTE_DISTANCE_METERS = 5.0
        private const val MAX_WALK_AIR_DISTANCE_METERS = 15_000.0

        private val engine = GraphHopperEngine()
        private val cacheLock = Any()

        private var routeCacheGraphStamp: String = ""
        private val routeCache = object : LinkedHashMap<String, WalkingRouteResult>(128, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, WalkingRouteResult>?): Boolean {
                return size > MAX_CACHE_ENTRIES
            }
        }
    }

    fun isAvailable(): Boolean {
        return mapStorage.isWalkingGraphAvailable()
    }

    fun warmUp() {
        if (isAvailable()) {
            engine.ensureLoaded(mapStorage.getGraphHopperDirectory())
        }
    }

    fun getLastLoadError(): String? = engine.lastError

    fun findRoute(
        fromLat: Double,
        fromLon: Double,
        toLat: Double,
        toLon: Double
    ): WalkingRouteResult {
        if (!fromLat.isFinite() || !fromLon.isFinite() ||
            !toLat.isFinite() || !toLon.isFinite()
        ) {
            return WalkingRouteResult.InvalidInput("קואורדינטות לא תקינות לחישוב הליכה")
        }

        if (fromLat !in -90.0..90.0 || toLat !in -90.0..90.0 ||
            fromLon !in -180.0..180.0 || toLon !in -180.0..180.0
        ) {
            return WalkingRouteResult.InvalidInput("קואורדינטות מחוץ לטווח התקין")
        }

        val directAirDist = haversineMeters(fromLat, fromLon, toLat, toLon)
        if (directAirDist <= MIN_ROUTE_DISTANCE_METERS) {
            return WalkingRouteResult.Success(
                WalkingRoute(
                    nodeIds = emptyList(),
                    points = listOf(WalkingPoint(fromLat, fromLon), WalkingPoint(toLat, toLon)),
                    instructions = listOf(
                        WalkingInstruction("היעד נמצא ממש בסמוך לנקודת המוצא", directAirDist, null)
                    ),
                    distanceMeters = directAirDist,
                    estimatedSeconds = 5
                )
            )
        }

        if (directAirDist > MAX_WALK_AIR_DISTANCE_METERS || !isAvailable()) {
            return WalkingRouteResult.NoRoute
        }

        val rootDir = mapStorage.getGraphHopperDirectory()
        val resolvedDir = engine.resolveGraphDirectory(rootDir)
        val propsFile = File(resolvedDir, "properties")
        val stamp = "${resolvedDir.absolutePath}|${if (propsFile.isFile) propsFile.lastModified() else resolvedDir.lastModified()}"

        val cacheKey = cacheKeyFor(fromLat, fromLon, toLat, toLon)
        synchronized(cacheLock) {
            if (routeCacheGraphStamp != stamp) {
                routeCacheGraphStamp = stamp
                routeCache.clear()
            } else {
                routeCache[cacheKey]?.let { return it }
            }
        }

        val rawResult = engine.route(
            rootDir = rootDir,
            fromLat = fromLat,
            fromLon = fromLon,
            toLat = toLat,
            toLon = toLon,
            maxVisitedNodes = MAX_VISITED_NODES_LIMIT
        )

        val finalResult = when (rawResult) {
            is WalkingRouteResult.Success -> {
                WalkingRouteResult.Success(enrichRouteInstructions(rawResult.route))
            }
            else -> rawResult
        }

        // שמירה במטמון רק אם המנוע נטען בהצלחה
        if (finalResult is WalkingRouteResult.Success || engine.ensureLoaded(rootDir)) {
            synchronized(cacheLock) {
                routeCache[cacheKey] = finalResult
            }
        }

        return finalResult
    }

    private fun enrichRouteInstructions(route: WalkingRoute): WalkingRoute {
        val initialCompassDir = resolveInitialDirectionText(route.points)
        val enriched = ArrayList<WalkingInstruction>(route.instructions.size)

        route.instructions.forEachIndexed { idx, inst ->
            val translated = translateFallbackEnglish(inst.text)
            val streetName = inst.streetName

            val baseText = when {
                idx == 0 && initialCompassDir != null -> {
                    val hasTurn = translated.contains("ימינה") ||
                        translated.contains("שמאלה") ||
                        translated.contains("כיכר") ||
                        translated.contains("מעגל")
                    when {
                        hasTurn -> "$translated (לכיוון $initialCompassDir)"
                        streetName != null -> "צא לדרך לכיוון $initialCompassDir אל $streetName"
                        else -> "צא לדרך לכיוון $initialCompassDir"
                    }
                }
                else -> translated
            }

            val finalText = if (
                streetName != null &&
                !baseText.contains("יעד") &&
                !baseText.contains("הגעת") &&
                !baseText.contains(streetName)
            ) {
                "$baseText אל $streetName"
            } else {
                baseText
            }

            enriched.add(inst.copy(text = finalText))
        }

        return route.copy(instructions = enriched)
    }

    private fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val earthRadius = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2.0).let { it * it } +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2.0).let { it * it }
        return earthRadius * 2.0 * atan2(sqrt(a), sqrt(1.0 - a))
    }

    private fun calculateBearingDegrees(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val dLambda = Math.toRadians(lon2 - lon1)
        val y = sin(dLambda) * cos(phi2)
        val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLambda)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }

    private fun compassDirectionHebrew(bearingDegrees: Double): String {
        val sector = (((bearingDegrees % 360.0) + 360.0) % 360.0 + 22.5).toInt() / 45 % 8
        return when (sector) {
            0 -> "צפונה"
            1 -> "צפון-מזרחה"
            2 -> "מזרחה"
            3 -> "דרום-מזרחה"
            4 -> "דרומה"
            5 -> "דרום-מערבה"
            6 -> "מערבה"
            else -> "צפון-מערבה"
        }
    }

    private fun resolveInitialDirectionText(points: List<WalkingPoint>): String? {
        if (points.size < 2) return null
        val start = points.first()
        var target = points[1]
        for (i in 1 until points.size) {
            val cand = points[i]
            val dist = haversineMeters(start.latitude, start.longitude, cand.latitude, cand.longitude)
            target = cand
            if (dist >= 12.0) break
        }
        val d = haversineMeters(start.latitude, start.longitude, target.latitude, target.longitude)
        if (d < 2.0) return null
        return compassDirectionHebrew(
            calculateBearingDegrees(start.latitude, start.longitude, target.latitude, target.longitude)
        )
    }

    private fun translateFallbackEnglish(text: String): String {
        var out = text.trim()
        if (out.isEmpty()) return out
        val replacements = listOf(
            "Turn sharp left onto" to "פנה פנייה חדה שמאלה אל",
            "Turn sharp right onto" to "פנה פנייה חדה ימינה אל",
            "Turn slight left onto" to "פנה קלות שמאלה אל",
            "Turn slight right onto" to "פנה קלות ימינה אל",
            "Turn left onto" to "פנה שמאלה אל",
            "Turn right onto" to "פנה ימינה אל",
            "Keep left onto" to "היצמד לשמאל אל",
            "Keep right onto" to "היצמד לימין אל",
            "Continue onto" to "המשך אל",
            "Turn sharp left" to "פנה פנייה חדה שמאלה",
            "Turn sharp right" to "פנה פנייה חדה ימינה",
            "Turn slight left" to "פנה קלות שמאלה",
            "Turn slight right" to "פנה קלות ימינה",
            "Turn left" to "פנה שמאלה",
            "Turn right" to "פנה ימינה",
            "Keep left" to "היצמד לשמאל",
            "Keep right" to "היצמד לימין",
            "Continue" to "המשך ישר",
            "Arrive at destination" to "הגעת ליעד",
            "You have arrived" to "הגעת ליעד"
        )
        for ((en, he) in replacements) {
            if (out.startsWith(en, ignoreCase = true)) {
                val rest = out.substring(en.length).trim()
                out = if (rest.isNotEmpty()) "$he $rest" else he
                break
            }
        }
        return out
    }

    private fun cacheKeyFor(fromLat: Double, fromLon: Double, toLat: Double, toLon: Double): String {
        return String.format(Locale.US, "%.5f,%.5f>%.5f,%.5f", fromLat, fromLon, toLat, toLon)
    }
}
