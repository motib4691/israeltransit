package il.co.israeltransit.offline.routing

import android.content.Context
import il.co.israeltransit.offline.AppLanguage
import il.co.israeltransit.offline.R
import il.co.israeltransit.offline.TransitSettings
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

    private val appContext = context.applicationContext
    private val mapStorage = OfflineMapStorage(appContext)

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
            return WalkingRouteResult.InvalidInput(
                appContext.getString(R.string.walking_invalid_coordinates)
            )
        }

        if (fromLat !in -90.0..90.0 || toLat !in -90.0..90.0 ||
            fromLon !in -180.0..180.0 || toLon !in -180.0..180.0
        ) {
            return WalkingRouteResult.InvalidInput(
                appContext.getString(R.string.walking_coordinates_out_of_range)
            )
        }

        val directAirDist = haversineMeters(fromLat, fromLon, toLat, toLon)
        if (directAirDist <= MIN_ROUTE_DISTANCE_METERS) {
            return WalkingRouteResult.Success(
                WalkingRoute(
                    nodeIds = emptyList(),
                    points = listOf(WalkingPoint(fromLat, fromLon), WalkingPoint(toLat, toLon)),
                    instructions = listOf(
                        WalkingInstruction(
                            appContext.getString(R.string.walking_dest_very_close),
                            directAirDist,
                            null
                        )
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

        val appLang = TransitSettings(appContext).appLanguage
        val cacheKey = cacheKeyFor(appLang.name, fromLat, fromLon, toLat, toLon)
        synchronized(cacheLock) {
            if (routeCacheGraphStamp != stamp) {
                routeCacheGraphStamp = stamp
                routeCache.clear()
            } else {
                routeCache[cacheKey]?.let { return it }
            }
        }

        val rawResult = engine.route(
            context = appContext,
            rootDir = rootDir,
            fromLat = fromLat,
            fromLon = fromLon,
            toLat = toLat,
            toLon = toLon,
            maxVisitedNodes = MAX_VISITED_NODES_LIMIT
        )

        val finalResult = when (rawResult) {
            is WalkingRouteResult.Success -> {
                WalkingRouteResult.Success(enrichRouteInstructions(rawResult.route, appLang))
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

    private fun enrichRouteInstructions(
        route: WalkingRoute,
        appLang: AppLanguage
    ): WalkingRoute {
        val initialCompassDir = resolveInitialDirectionText(route.points)
        val enriched = ArrayList<WalkingInstruction>(route.instructions.size)

        route.instructions.forEachIndexed { idx, inst ->
            val translated = if (appLang == AppLanguage.HEBREW) {
                translateFallbackEnglish(inst.text)
            } else {
                inst.text.trim()
            }
            val streetName = inst.streetName

            val baseText = when {
                idx == 0 && initialCompassDir != null -> {
                    val hasTurn = translated.contains("ימינה") ||
                        translated.contains("שמאלה") ||
                        translated.contains("כיכר") ||
                        translated.contains("מעגל") ||
                        translated.contains("right", ignoreCase = true) ||
                        translated.contains("left", ignoreCase = true) ||
                        translated.contains("roundabout", ignoreCase = true)
                    when {
                        hasTurn -> appContext.getString(
                            R.string.walking_turn_towards_compass,
                            translated,
                            initialCompassDir
                        )
                        streetName != null -> appContext.getString(
                            R.string.walking_start_compass_onto_street,
                            initialCompassDir,
                            streetName
                        )
                        else -> appContext.getString(
                            R.string.walking_start_compass,
                            initialCompassDir
                        )
                    }
                }
                else -> translated
            }

            val isDestination = baseText.contains("יעד") ||
                baseText.contains("הגעת") ||
                baseText.contains("arrive", ignoreCase = true) ||
                baseText.contains("destination", ignoreCase = true)

            val finalText = if (
                streetName != null &&
                !isDestination &&
                !baseText.contains(streetName)
            ) {
                appContext.getString(R.string.walking_instruction_onto_street, baseText, streetName)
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
        return appContext.getString(resId)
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

    private fun cacheKeyFor(
        langKey: String,
        fromLat: Double,
        fromLon: Double,
        toLat: Double,
        toLon: Double
    ): String {
        return String.format(Locale.US, "%s:%.5f,%.5f>%.5f,%.5f", langKey, fromLat, fromLon, toLat, toLon)
    }
}
