package il.co.israeltransit.offline.routing

import android.database.sqlite.SQLiteDatabase
import il.co.israeltransit.offline.AppLanguage
import il.co.israeltransit.offline.R
import il.co.israeltransit.offline.RouteSortPreference
import il.co.israeltransit.offline.TransitModePreference
import il.co.israeltransit.offline.TransitSettings
import il.co.israeltransit.offline.database.TransitDatabase
import il.co.israeltransit.offline.database.TransitV6Codec
import il.co.israeltransit.offline.ui.OperatorTheme
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
class TransitRouteEngine(
    
    private val databaseProvider: TransitDatabase,
    private val walkingRouter: GraphHopperWalkingRouter? = null
) {
    private val appContext = databaseProvider.context

    private fun bidi(text: String): String {
        if (text.isBlank()) return text
        return if (TransitSettings(appContext).appLanguage == AppLanguage.ENGLISH) {
            "\u2068$text\u2069"
        } else {
            text
        }
    }

    companion object {
        const val MAX_ALLOWED_TRANSFERS = 5
        private const val MAX_JOURNEY_MINUTES = 720L
        const val DEFAULT_MINIMUM_TRANSFER_MINUTES = 3L
        const val MAX_WALK_TRANSFER_DISTANCE_METERS = 450.0
        const val MAX_TRANSFER_WALK_MINUTES = 6L
        private const val WALK_URBAN_DETOUR_FACTOR = 1.25
        const val MAX_ENDPOINT_WALK_METERS = 900.0
        const val FALLBACK_ENDPOINT_WALK_METERS = 1500.0
        const val EXTENDED_ENDPOINT_WALK_METERS = 2200.0
        private const val MAX_WALK_ONLY_AIR_METERS = 950.0
        private const val MAX_WALK_ONLY_MINUTES = 15L
        private const val MAX_ENDPOINT_CANDIDATES = 10
        private const val MAX_COVERAGE_ENDPOINT_CANDIDATES = 16
        private const val MIN_ENDPOINT_CANDIDATES = 3
        const val MAX_TRANSFER_NEIGHBORS = 16
        private const val RAIL_STATION_CITY_MAX_DISTANCE_METERS = 500.0
        const val CITY_TO_CITY_MAX_RESULTS = 10
        private const val MAX_TRANSIT_AIR_SPEED_MPS = 45.0
        private const val MIN_GH_REFINE_DISTANCE_METERS = 55.0
        private const val INF_SEC = Int.MAX_VALUE / 4
        private const val NEG_INF_SEC = Int.MIN_VALUE / 4

        private val ISRAEL_ZONE: ZoneId = ZoneId.of("Asia/Jerusalem")

        private val CITY_REGEX = Regex(
            "עיר:\\s*([^\\n\\r]+?)(?=\\s+(?:רציף|קומה|רחוב|שכונה|אזור):|$)"
        )

        private val CITY_ALIASES = mapOf(
            "תלאביב" to "תלאביביפו",
            "תלאביביפו" to "תלאביב",
            "נוףהגליל" to "נצרתעילית",
            "נצרתעילית" to "נוףהגליל",
            "יהוד" to "יהודמונוסון",
            "יהודמונוסון" to "יהוד",
            "בנימינה" to "בנימינהגבעתעדה",
            "בנימינהגבעתעדה" to "בנימינה",
            "קדימה" to "קדימהצורן",
            "קדימהצורן" to "קדימה"
        )

        // תחנות רכבת ששמן מתאים לעיר/מועצה אחרת מזו שבה הן נמצאות בפועל (שם תחנה מנורמל -> עיר מנורמלת)
        private val RAIL_STATION_CITY_OVERRIDES = mapOf(
            "חוףהכרמל" to "חיפה",
            "סגולה" to "פתחתקווה",
            "קיסריהפרדסחנה" to "פרדסחנהכרכור",
            "שומרוןטייבה" to "טייבה",
            "צומתחולון" to "חולון"
        )

        private val networkLock = Any()

        @Volatile
        private var cachedStamp: String? = null

        @Volatile
        private var cachedNetwork: TransitNetwork? = null

        fun nowIsrael(): LocalDateTime = LocalDateTime.now(ISRAEL_ZONE)

        fun calculateDistanceMeters(
            lat1: Double?, lon1: Double?,
            lat2: Double?, lon2: Double?
        ): Double? {
            if (lat1 == null || lon1 == null || lat2 == null || lon2 == null) return null
            if (!lat1.isFinite() || !lon1.isFinite() || !lat2.isFinite() || !lon2.isFinite()) return null
            val earthRadius = 6371000.0
            val dLat = Math.toRadians(lat2 - lat1)
            val dLon = Math.toRadians(lon2 - lon1)
            val a = sin(dLat / 2).let { it * it } +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
                sin(dLon / 2).let { it * it }
            val c = 2.0 * atan2(sqrt(a), sqrt(1.0 - a))
            return earthRadius * c
        }

        fun estimateWalkingMinutes(distanceMeters: Double?): Long {
            if (distanceMeters == null || distanceMeters <= 0.0) return 0L
            return ceil(distanceMeters / 70.0).toLong().coerceAtLeast(1L)
        }
    }

    sealed class RouteEndpoint {
        data class Stop(
            val stopId: String,
            val name: String = ""
        ) : RouteEndpoint()

        data class StopGroup(
            val stopIds: List<String>,
            val name: String = ""
        ) : RouteEndpoint()

        data class Location(
            val name: String,
            val latitude: Double,
            val longitude: Double,
            val maxWalkMeters: Double = MAX_ENDPOINT_WALK_METERS
        ) : RouteEndpoint()

        data class City(
            val cityName: String
        ) : RouteEndpoint()
    }

    data class RouteLeg(
        val tripId: String,
        val routeId: String,
        val lineNumber: String,
        val lineName: String,
        val agencyName: String,
        val headsign: String,
        val fromStopId: String,
        val fromStopName: String,
        val fromLat: Double? = null,
        val fromLon: Double? = null,
        val toStopId: String,
        val toStopName: String,
        val toLat: Double? = null,
        val toLon: Double? = null,
        val departureAt: LocalDateTime,
        val arrivalAt: LocalDateTime,
        val isRail: Boolean = false,
        val isHeavyRail: Boolean = false,
        val fromStopCode: String = "",
        val toStopCode: String = ""
    )

    data class InitialWalk(
        val fromName: String,
        val fromLat: Double,
        val fromLon: Double,
        val toStopId: String,
        val toStopName: String,
        val toLat: Double? = null,
        val toLon: Double? = null,
        val distanceMeters: Double,
        val walkMinutes: Long,
        val toStopCode: String = ""
    )

    data class FinalWalk(
        val fromStopId: String,
        val fromStopName: String,
        val fromLat: Double? = null,
        val fromLon: Double? = null,
        val toStopId: String,
        val toStopName: String,
        val toLat: Double? = null,
        val toLon: Double? = null,
        val distanceMeters: Double,
        val walkMinutes: Long,
        val fromStopCode: String = "",
        val toStopCode: String = ""
    )

    data class TransferWalk(
        val fromStopId: String,
        val fromStopName: String,
        val fromLat: Double? = null,
        val fromLon: Double? = null,
        val toStopId: String,
        val toStopName: String,
        val toLat: Double? = null,
        val toLon: Double? = null,
        val distanceMeters: Double,
        val walkMinutes: Long,
        val fromStopCode: String = "",
        val toStopCode: String = ""
    )

    data class Journey(
        val legs: List<RouteLeg>,
        val departureAt: LocalDateTime,
        val arrivalAt: LocalDateTime,
        val durationMinutes: Long,
        val transfers: Int,
        val initialWalk: InitialWalk? = null,
        val finalWalk: FinalWalk? = null,
        val transferWalks: Map<Int, TransferWalk> = emptyMap()
    )

    data class SearchResult(
        val journeys: List<Journey>,
        val error: String? = null,
        val arrivalDeadlineMissed: Boolean = false
    )

    private data class NearbyStop(
        val stopIdx: Int,
        val stopId: String,
        val stopCode: String,
        val stopName: String,
        val lat: Double,
        val lon: Double,
        val distanceMeters: Double,
        val walkMinutes: Long
    )

    private data class TransferNeighbor(
        val stopIdx: Int,
        val distanceMeters: Double,
        val walkMinutes: Long
    )

    private data class GeoTargetBound(
        val centerLat: Double,
        val centerLon: Double,
        val maxRadiusMeters: Double
    )

    private class PatternData(
        val patternId: Int,
        val routeIdx: Int,
        val stopIndices: IntArray,
        val stopFlags: ByteArray,
        val tripCount: Int,
        val startSecs: IntArray,
        val serviceIndices: IntArray,
        val profileIds: IntArray,
        val headsignIndices: IntArray,
        val minArrOffsetSec: Int,
        val maxDepOffsetSec: Int
    )

    private class CalendarData(
        val weekdayMask: Int,
        val startDate: Int,
        val endDate: Int
    )

    private class CalendarException(
        val serviceIdx: Int,
        val exceptionType: Int
    )

    private class TransitNetwork(
        val stopCount: Int,
        val stopIds: Array<String>,
        val stopCodes: Array<String>,
        val stopNames: Array<String>,
        val stopLats: DoubleArray,
        val stopLons: DoubleArray,
        val stopCityNorms: Array<String>,
        val stopHasAnyPickup: BooleanArray,
        val stopHasAnyDropOff: BooleanArray,
        val stopIdToIdx: HashMap<String, Int>,
        val parentToChildIndices: HashMap<String, IntArray>,
        val cityNormToStopIndices: HashMap<String, IntArray>,
        val stopsGrid: HashMap<Long, IntArray>,
        val routeIds: Array<String>,
        val routeLineNumbers: Array<String>,
        val routeLineNames: Array<String>,
        val routeAgencyNames: Array<String>,
        val routeIsRail: BooleanArray,
        val routeIsHeavyRail: BooleanArray,
        val headsigns: Array<String>,
        val patterns: Array<PatternData?>,
        val patternsByStop: Array<IntArray>,
        val profiles: Array<TransitV6Codec.DecodedProfile?>,
        val calendars: Array<CalendarData?>,
        val calendarExceptionsByDate: HashMap<Int, List<CalendarException>>,
        val minDateInt: Int,
        val maxDateInt: Int
    ) {
        private val transferCache = AtomicReferenceArray<List<TransferNeighbor>>(stopCount)
        private val activeServiceCache = ConcurrentHashMap<LocalDate, BooleanArray>()

        fun resolveCanonicalCityNorm(rawCity: String): String {
            val norm = OperatorTheme.normalizeHebrew(rawCity)
            if (norm.isEmpty()) return ""
            if (cityNormToStopIndices.containsKey(norm)) return norm
            val alias = CITY_ALIASES[norm]
            if (alias != null && cityNormToStopIndices.containsKey(alias)) return alias
            return norm
        }

        fun getCityStopIndices(cityNorm: String): IntArray {
            if (cityNorm.isEmpty()) return IntArray(0)
            cityNormToStopIndices[cityNorm]?.let { return it }
            val alias = CITY_ALIASES[cityNorm]
            if (alias != null) {
                cityNormToStopIndices[alias]?.let { return it }
            }
            return IntArray(0)
        }

        fun getTransferNeighbors(stopIdx: Int): List<TransferNeighbor> {
            transferCache.get(stopIdx)?.let { return it }

            val lat = stopLats[stopIdx]
            val lon = stopLons[stopIdx]
            if (!lat.isFinite() || !lon.isFinite()) {
                transferCache.compareAndSet(stopIdx, null, emptyList())
                return emptyList()
            }

            val dLatBox = MAX_WALK_TRANSFER_DISTANCE_METERS / 110500.0
            val cosLat = cos(Math.toRadians(lat)).coerceAtLeast(0.1)
            val dLonBox = MAX_WALK_TRANSFER_DISTANCE_METERS / (110500.0 * cosLat)

            val latIdx = (lat * 200).toInt()
            val lonIdx = (lon * 200).toInt()
            val candidates = mutableListOf<TransferNeighbor>()

            for (dLat in -1..1) {
                for (dLon in -1..1) {
                    val key = ((latIdx + dLat).toLong() shl 32) or ((lonIdx + dLon).toLong() and 0xFFFFFFFFL)
                    val cell = stopsGrid[key] ?: continue
                    for (targetIdx in cell) {
                        if (targetIdx == stopIdx) continue
                        if (patternsByStop[targetIdx].isEmpty()) continue
                        val tLat = stopLats[targetIdx]
                        val tLon = stopLons[targetIdx]
                        if (abs(lat - tLat) > dLatBox || abs(lon - tLon) > dLonBox) continue
                        val airDist = calculateDistanceMeters(lat, lon, tLat, tLon) ?: continue
                        if (airDist > MAX_WALK_TRANSFER_DISTANCE_METERS) continue

                        val walkDist = airDist * WALK_URBAN_DETOUR_FACTOR
                        val walkMins = estimateWalkingMinutes(walkDist)
                        if (walkMins <= MAX_TRANSFER_WALK_MINUTES) {
                            candidates.add(TransferNeighbor(targetIdx, walkDist, walkMins))
                        }
                    }
                }
            }

            val sortedAll = candidates
                .sortedWith(compareBy<TransferNeighbor> { it.walkMinutes }.thenBy { it.distanceMeters })

            // מכל התחנות שבטווח ההליכה נשארות רק אלה שמוסיפות קו חדש
            // (קו שלא עוצר כבר בתחנה הנוכחית או באחת השכנות הקרובות יותר).
            val coveredRoutes = HashSet<Int>()
            for (pId in patternsByStop[stopIdx]) {
                val rIdx = patterns[pId]?.routeIdx ?: continue
                coveredRoutes.add(rIdx)
            }
            val sorted = ArrayList<TransferNeighbor>()
            for (neighbor in sortedAll) {
                if (sorted.size >= MAX_TRANSFER_NEIGHBORS) break
                var addsRoute = false
                for (pId in patternsByStop[neighbor.stopIdx]) {
                    val rIdx = patterns[pId]?.routeIdx ?: continue
                    if (coveredRoutes.add(rIdx)) addsRoute = true
                }
                if (addsRoute) sorted.add(neighbor)
            }
            transferCache.compareAndSet(stopIdx, null, sorted)
            return transferCache.get(stopIdx) ?: sorted
        }

        fun getActiveServicesFor(date: LocalDate): BooleanArray {
            return activeServiceCache.getOrPut(date) {
                val effectiveDate = resolveEffectiveDateInMemory(date)
                val dateInt = TransitV6Codec.toDateInt(effectiveDate)
                val bit = TransitV6Codec.weekdayBit(effectiveDate.dayOfWeek)
                val flags = BooleanArray(calendars.size)

                for (sIdx in calendars.indices) {
                    val cal = calendars[sIdx] ?: continue
                    if (cal.startDate <= dateInt && cal.endDate >= dateInt && (cal.weekdayMask and bit) != 0) {
                        flags[sIdx] = true
                    }
                }

                val exceptions = calendarExceptionsByDate[dateInt]
                if (exceptions != null) {
                    for (ex in exceptions) {
                        if (ex.serviceIdx in flags.indices) {
                            if (ex.exceptionType == 1) flags[ex.serviceIdx] = true
                            else if (ex.exceptionType == 2) flags[ex.serviceIdx] = false
                        }
                    }
                }
                flags
            }
        }

        private fun resolveEffectiveDateInMemory(targetDate: LocalDate): LocalDate {
            if (minDateInt <= 0 || maxDateInt < minDateInt) return targetDate
            val targetInt = TransitV6Codec.toDateInt(targetDate)
            if (targetInt in minDateInt..maxDateInt) return targetDate

            val minDate = TransitV6Codec.fromDateInt(minDateInt) ?: return targetDate
            val maxDate = TransitV6Codec.fromDateInt(maxDateInt) ?: return targetDate
            val anchor = if (targetInt > maxDateInt) maxDate else minDate
            val desiredDow = targetDate.dayOfWeek
            val bit = TransitV6Codec.weekdayBit(desiredDow)
            val step = if (targetInt > maxDateInt) -1L else 1L

            var base: LocalDate? = null
            var cur = anchor
            for (i in 0 until 7) {
                if (cur.dayOfWeek == desiredDow) {
                    base = cur
                    break
                }
                cur = cur.plusDays(step)
            }
            val firstMatch = base ?: return targetDate

            var bestDate = firstMatch
            var bestCount = -1
            for (weekOffset in 0L..2L) {
                val checkDate = firstMatch.plusDays(weekOffset * 7L * step)
                val checkInt = TransitV6Codec.toDateInt(checkDate)
                if (checkInt !in minDateInt..maxDateInt) break
                var activeCount = 0
                for (cal in calendars) {
                    if (cal != null && cal.startDate <= checkInt && cal.endDate >= checkInt && (cal.weekdayMask and bit) != 0) {
                        activeCount++
                    }
                }
                if (activeCount > bestCount) {
                    bestCount = activeCount
                    bestDate = checkDate
                }
            }
            return bestDate
        }
    }

    private class RaptorStep(
        val stopIdx: Int,
        val arrivalSec: Int,
        val previous: RaptorStep?,
        val patternId: Int,
        val tripIndex: Int,
        val serviceDayOffset: Int,
        val boardStopIdx: Int,
        val boardSec: Int,
        val alightSec: Int,
        val isWalkTransfer: Boolean,
        val walkDistanceMeters: Double = 0.0,
        val usesRail: Boolean = false
    )

    private class ReverseStep(
        val boardStopIdx: Int,
        val boardSec: Int,
        val alightStopIdx: Int,
        val alightSec: Int,
        val patternId: Int,
        val tripIndex: Int,
        val serviceDayOffset: Int,
        val isWalkTransfer: Boolean,
        val walkDistanceMeters: Double = 0.0,
        val usesRail: Boolean = false,
        val next: ReverseStep?
    )

    fun warmUpNetwork() {
        try {
            getOrLoadNetwork()
        } catch (_: Throwable) {
        }
    }

    private fun getOrLoadNetwork(): TransitNetwork? {
        val stamp = databaseProvider.getDatabaseStamp()
        if (stamp.isEmpty()) return null

        val existing = cachedNetwork
        if (existing != null && cachedStamp == stamp) {
            return existing
        }

        synchronized(networkLock) {
            val currentStamp = databaseProvider.getDatabaseStamp()
            if (currentStamp.isEmpty()) return null
            val again = cachedNetwork
            if (again != null && cachedStamp == currentStamp) {
                return again
            }

            val db = databaseProvider.openReadOnly() ?: return null
            return try {
                val loaded = loadNetworkFromDatabase(db)
                cachedNetwork = loaded
                cachedStamp = currentStamp
                loaded
            } finally {
                db.close()
            }
        }
    }

    private fun extractCityFromStopDesc(desc: String): String {
        if (desc.isBlank()) return ""
        return CITY_REGEX.find(desc)?.groupValues?.getOrNull(1)?.trim().orEmpty()
    }

    /**
     * תחנות רכבת בנתוני משרד התחבורה מגיעות בלי שדה "עיר", ולכן חיפושים שמערבים עיר
     * (עיר לעיר, עיר לתחנה, עיר לכתובת) לא כללו אותן בכלל.
     * כאן משלימים עיר לכל תחנה כזו: קודם לפי טבלת חריגים, אחר כך לפי שם התחנה,
     * ואם אין התאמה - לפי התחנה הקרובה ביותר (עד 500 מ') שיש לה עיר.
     */
    private fun fillMissingCitiesForRailStops(
        stopCityNorms: Array<String>,
        stopNames: Array<String>,
        stopLats: DoubleArray,
        stopLons: DoubleArray,
        patternsByStop: Array<IntArray>,
        patterns: Array<PatternData?>,
        routeIsRail: BooleanArray
    ) {
        val stopCount = stopCityNorms.size
        val hadCity = BooleanArray(stopCount) { stopCityNorms[it].isNotEmpty() }

        val railStops = ArrayList<Int>()
        for (idx in 0 until stopCount) {
            if (hadCity[idx]) continue
            var servesRail = false
            for (pId in patternsByStop[idx]) {
                val rIdx = patterns[pId]?.routeIdx ?: continue
                if (rIdx in routeIsRail.indices && routeIsRail[rIdx]) {
                    servesRail = true
                    break
                }
            }
            if (servesRail) railStops.add(idx)
        }
        if (railStops.isEmpty()) return

        val knownCities = HashSet<String>()
        for (idx in 0 until stopCount) {
            if (hadCity[idx]) knownCities.add(stopCityNorms[idx])
        }
        if (knownCities.isEmpty()) return

        val unresolved = ArrayList<Int>()
        for (idx in railStops) {
            val nameNorm = OperatorTheme.normalizeHebrew(stopNames[idx])

            val overrideCity = RAIL_STATION_CITY_OVERRIDES[nameNorm]
            if (overrideCity != null && knownCities.contains(overrideCity)) {
                stopCityNorms[idx] = overrideCity
                continue
            }

            var bestCity = ""
            var bestLen = 0
            for (city in knownCities) {
                if (city.length >= 3 && city.length > bestLen && nameNorm.startsWith(city)) {
                    bestCity = city
                    bestLen = city.length
                }
            }
            for ((aliasKey, aliasTarget) in CITY_ALIASES) {
                if (aliasKey.length >= 3 &&
                    aliasKey.length > bestLen &&
                    nameNorm.startsWith(aliasKey) &&
                    knownCities.contains(aliasTarget)
                ) {
                    bestCity = aliasTarget
                    bestLen = aliasKey.length
                }
            }

            if (bestCity.isNotEmpty()) {
                stopCityNorms[idx] = bestCity
            } else {
                unresolved.add(idx)
            }
        }

        for (idx in unresolved) {
            val lat = stopLats[idx]
            val lon = stopLons[idx]
            if (!lat.isFinite() || !lon.isFinite()) continue
            var bestDist = RAIL_STATION_CITY_MAX_DISTANCE_METERS
            var bestCity = ""
            for (j in 0 until stopCount) {
                if (!hadCity[j]) continue
                val tLat = stopLats[j]
                val tLon = stopLons[j]
                if (!tLat.isFinite() || !tLon.isFinite()) continue
                if (abs(lat - tLat) > 0.006 || abs(lon - tLon) > 0.006) continue
                val d = calculateDistanceMeters(lat, lon, tLat, tLon) ?: continue
                if (d <= bestDist) {
                    bestDist = d
                    bestCity = stopCityNorms[j]
                }
            }
            if (bestCity.isNotEmpty()) stopCityNorms[idx] = bestCity
        }
    }

    private fun loadNetworkFromDatabase(db: SQLiteDatabase): TransitNetwork {
        var hasParentStation = false
        var hasStopDesc = false
        var hasStopFlags = false
        try {
            db.rawQuery("PRAGMA table_info(stops)", null).use { cursor ->
                val nameCol = cursor.getColumnIndex("name")
                if (nameCol >= 0) {
                    while (cursor.moveToNext()) {
                        when (cursor.getString(nameCol)) {
                            "parent_station" -> hasParentStation = true
                            "stop_desc" -> hasStopDesc = true
                        }
                    }
                }
            }
            db.rawQuery("PRAGMA table_info(route_pattern_stops)", null).use { cursor ->
                val nameCol = cursor.getColumnIndex("name")
                if (nameCol >= 0) {
                    while (cursor.moveToNext()) {
                        if (cursor.getString(nameCol) == "flags") {
                            hasStopFlags = true
                            break
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }

        val maxStopIdx = queryMaxInt(db, "SELECT COALESCE(MAX(stop_idx), -1) FROM stops")
        val stopCount = (maxStopIdx + 1).coerceAtLeast(0)
        val stopIds = Array(stopCount) { "" }
        val stopCodes = Array(stopCount) { "" }
        val stopNames = Array(stopCount) { "" }
        val stopLats = DoubleArray(stopCount) { Double.NaN }
        val stopLons = DoubleArray(stopCount) { Double.NaN }
        val stopCityNorms = Array(stopCount) { "" }
        val stopParentIds = Array(stopCount) { "" }
        val stopIdToIdx = HashMap<String, Int>(stopCount * 2)
        val parentLists = HashMap<String, MutableList<Int>>()
        val gridBuckets = HashMap<Long, MutableList<Int>>()

        val parentSql = if (hasParentStation) "COALESCE(parent_station, '')" else "''"
        val descSql = if (hasStopDesc) "COALESCE(stop_desc, '')" else "''"

        db.rawQuery(
            """
            SELECT
                stop_idx,
                stop_id,
                COALESCE(NULLIF(TRIM(stop_code), ''), stop_id) AS real_stop_code,
                COALESCE(stop_name, ''),
                stop_lat,
                stop_lon,
                $parentSql,
                $descSql
            FROM stops
            """.trimIndent(),
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val idx = cursor.getInt(0)
                if (idx !in 0 until stopCount) continue
                val sId = cursor.getString(1) ?: ""
                val sCode = cursor.getString(2) ?: sId
                val sName = cursor.getString(3) ?: ""
                val lat = if (cursor.isNull(4)) Double.NaN else cursor.getDouble(4)
                val lon = if (cursor.isNull(5)) Double.NaN else cursor.getDouble(5)
                val parent = cursor.getString(6) ?: ""
                val desc = cursor.getString(7) ?: ""

                stopIds[idx] = sId
                stopCodes[idx] = sCode
                stopNames[idx] = sName
                stopLats[idx] = lat
                stopLons[idx] = lon
                stopParentIds[idx] = parent

                val rawCity = extractCityFromStopDesc(desc)
                if (rawCity.isNotEmpty()) {
                    stopCityNorms[idx] = OperatorTheme.normalizeHebrew(rawCity)
                }

                if (sId.isNotEmpty()) stopIdToIdx[sId] = idx
                if (parent.isNotEmpty()) {
                    parentLists.getOrPut(parent) { mutableListOf() }.add(idx)
                }
                if (lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0) {
                    val cellKey = spatialCellKey(lat, lon)
                    gridBuckets.getOrPut(cellKey) { mutableListOf() }.add(idx)
                }
            }
        }

        for (idx in 0 until stopCount) {
            if (stopCityNorms[idx].isEmpty() && stopParentIds[idx].isNotEmpty()) {
                val parentIdx = stopIdToIdx[stopParentIds[idx]]
                if (parentIdx != null && stopCityNorms[parentIdx].isNotEmpty()) {
                    stopCityNorms[idx] = stopCityNorms[parentIdx]
                }
            }
        }

        val parentToChildIndices = HashMap<String, IntArray>(parentLists.size * 2)
        for ((k, list) in parentLists) {
            parentToChildIndices[k] = list.toIntArray()
        }
        val stopsGrid = HashMap<Long, IntArray>(gridBuckets.size * 2)
        for ((k, list) in gridBuckets) {
            stopsGrid[k] = list.toIntArray()
        }

        val maxRouteIdx = queryMaxInt(db, "SELECT COALESCE(MAX(route_idx), -1) FROM routes")
        val routeCount = (maxRouteIdx + 1).coerceAtLeast(0)
        val routeIds = Array(routeCount) { "" }
        val routeLineNumbers = Array(routeCount) { "" }
        val routeLineNames = Array(routeCount) { "" }
        val routeAgencyNames = Array(routeCount) { "" }
        val routeIsRail = BooleanArray(routeCount)
        val routeIsHeavyRail = BooleanArray(routeCount)

        db.rawQuery(
            """
            SELECT r.route_idx, r.route_id, COALESCE(r.route_short_name, ''),
                   COALESCE(r.route_long_name, ''), COALESCE(a.agency_name, ''),
                   COALESCE(r.route_type, '3')
            FROM routes r
            LEFT JOIN agency a ON a.agency_id = r.agency_id
            """.trimIndent(),
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val idx = cursor.getInt(0)
                if (idx !in 0 until routeCount) continue
                val rId = cursor.getString(1) ?: ""
                val shortName = cursor.getString(2) ?: ""
                val longName = cursor.getString(3) ?: ""
                val agencyName = cursor.getString(4) ?: ""
                val routeType = cursor.getString(5) ?: "3"

                routeIds[idx] = rId
                routeLineNumbers[idx] = shortName
                routeLineNames[idx] = longName
                routeAgencyNames[idx] = agencyName
                val isHeavy = routeType == "2" || agencyName.contains("רכבת ישראל")
                routeIsHeavyRail[idx] = isHeavy
                routeIsRail[idx] = isHeavy || routeType == "0" ||
                    agencyName.contains("כפיר") ||
                    agencyName.contains("דנקל") ||
                    agencyName.contains("תבל")
            }
        }

        val maxHeadsignIdx = queryMaxInt(db, "SELECT COALESCE(MAX(headsign_idx), -1) FROM headsigns")
        val headsigns = Array((maxHeadsignIdx + 1).coerceAtLeast(1)) { "" }
        db.rawQuery("SELECT headsign_idx, text FROM headsigns", null).use { cursor ->
            while (cursor.moveToNext()) {
                val idx = cursor.getInt(0)
                if (idx in headsigns.indices) {
                    headsigns[idx] = cursor.getString(1) ?: ""
                }
            }
        }

        val maxServiceIdx = queryMaxInt(db, "SELECT COALESCE(MAX(service_idx), -1) FROM calendar")
        val calendars = Array<CalendarData?>((maxServiceIdx + 1).coerceAtLeast(0)) { null }
        var minDateInt = Int.MAX_VALUE
        var maxDateInt = Int.MIN_VALUE

        db.rawQuery("SELECT service_idx, weekday_mask, start_date, end_date FROM calendar", null).use { cursor ->
            while (cursor.moveToNext()) {
                val idx = cursor.getInt(0)
                val mask = cursor.getInt(1)
                val startD = cursor.getInt(2)
                val endD = cursor.getInt(3)
                if (idx in calendars.indices) {
                    calendars[idx] = CalendarData(mask, startD, endD)
                }
                if (startD in 19000101 until minDateInt) minDateInt = startD
                if (endD in (maxDateInt + 1)..29991231) maxDateInt = endD
            }
        }
        if (minDateInt == Int.MAX_VALUE) minDateInt = 0
        if (maxDateInt == Int.MIN_VALUE) maxDateInt = 0

        val calendarExceptionsByDate = HashMap<Int, MutableList<CalendarException>>()
        try {
            db.rawQuery("SELECT service_idx, date, exception_type FROM calendar_dates", null).use { cursor ->
                while (cursor.moveToNext()) {
                    val sIdx = cursor.getInt(0)
                    val dateInt = cursor.getInt(1)
                    val exType = cursor.getInt(2)
                    calendarExceptionsByDate.getOrPut(dateInt) { mutableListOf() }
                        .add(CalendarException(sIdx, exType))
                }
            }
        } catch (_: Exception) {
        }
        val exceptionsImmutable = HashMap<Int, List<CalendarException>>(calendarExceptionsByDate.size * 2)
        for ((d, list) in calendarExceptionsByDate) {
            exceptionsImmutable[d] = list
        }

        val maxProfileId = queryMaxInt(db, "SELECT COALESCE(MAX(profile_id), -1) FROM timing_profiles")
        val profileCapacity = (maxProfileId + 1).coerceAtLeast(0)
        val profiles = Array<TransitV6Codec.DecodedProfile?>(profileCapacity) { null }
        val profileMinArr = IntArray(profileCapacity)
        val profileMaxDep = IntArray(profileCapacity)

        db.rawQuery("SELECT profile_id, stop_count, data FROM timing_profiles", null).use { cursor ->
            while (cursor.moveToNext()) {
                val pId = cursor.getInt(0)
                val k = cursor.getInt(1)
                val blob = cursor.getBlob(2) ?: continue
                if (pId in profiles.indices) {
                    val decoded = TransitV6Codec.decodeProfile(k, blob)
                    profiles[pId] = decoded
                    var minA = Int.MAX_VALUE
                    var maxD = Int.MIN_VALUE
                    for (v in decoded.arrOffsets) {
                        if (v < minA) minA = v
                    }
                    for (v in decoded.depOffsets) {
                        if (v > maxD) maxD = v
                    }
                    profileMinArr[pId] = if (minA == Int.MAX_VALUE) 0 else minA
                    profileMaxDep[pId] = if (maxD == Int.MIN_VALUE) 0 else maxD
                }
            }
        }

        val maxPatternId = queryMaxInt(db, "SELECT COALESCE(MAX(pattern_id), 0) FROM route_patterns")
        val patternStopLists = Array<IntArray?>(maxPatternId + 1) { null }
        val patternFlagsLists = Array<ByteArray?>(maxPatternId + 1) { null }
        val patternStopPos = IntArray(maxPatternId + 1)

        db.rawQuery(
            "SELECT pattern_id, stop_count FROM route_patterns",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val pId = cursor.getInt(0)
                val sc = cursor.getInt(1)
                if (pId in patternStopLists.indices && sc > 0) {
                    patternStopLists[pId] = IntArray(sc)
                    patternFlagsLists[pId] = ByteArray(sc) { 3.toByte() }
                }
            }
        }

        val stopToPatternLists = Array(stopCount) { mutableListOf<Int>() }
        val flagsSql = if (hasStopFlags) "COALESCE(flags, 3)" else "3"
        db.rawQuery(
            "SELECT pattern_id, stop_idx, $flagsSql FROM route_pattern_stops ORDER BY pattern_id, stop_sequence",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val pId = cursor.getInt(0)
                val sIdx = cursor.getInt(1)
                val flagByte = (if (cursor.isNull(2)) 3 else cursor.getInt(2)).toByte()
                if (pId !in patternStopLists.indices || sIdx !in 0 until stopCount) continue
                val arr = patternStopLists[pId] ?: continue
                val flagsArr = patternFlagsLists[pId] ?: continue
                val pos = patternStopPos[pId]
                if (pos < arr.size) {
                    arr[pos] = sIdx
                    flagsArr[pos] = flagByte
                    patternStopPos[pId] = pos + 1
                    val list = stopToPatternLists[sIdx]
                    if (list.isEmpty() || list.last() != pId) {
                        list.add(pId)
                    }
                }
            }
        }

        val patterns = Array<PatternData?>(maxPatternId + 1) { null }
        db.rawQuery(
            """
            SELECT rp.pattern_id, rp.route_idx, ps.trip_count, ps.trips_blob
            FROM route_patterns rp
            JOIN pattern_schedules ps ON ps.pattern_id = rp.pattern_id
            """.trimIndent(),
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val pId = cursor.getInt(0)
                val rIdx = cursor.getInt(1)
                val tripCount = cursor.getInt(2)
                val blob = cursor.getBlob(3) ?: continue
                if (pId !in patterns.indices) continue
                val stopArr = patternStopLists[pId] ?: continue
                val flagsArr = patternFlagsLists[pId] ?: continue
                if (patternStopPos[pId] < 2) continue

                val sched = TransitV6Codec.decodeSchedule(tripCount, blob)
                var patMinArr = Int.MAX_VALUE
                var patMaxDep = Int.MIN_VALUE
                for (profId in sched.profileIds) {
                    if (profId in profiles.indices && profiles[profId] != null) {
                        if (profileMinArr[profId] < patMinArr) patMinArr = profileMinArr[profId]
                        if (profileMaxDep[profId] > patMaxDep) patMaxDep = profileMaxDep[profId]
                    }
                }
                if (patMinArr == Int.MAX_VALUE) patMinArr = 0
                if (patMaxDep == Int.MIN_VALUE) patMaxDep = 0

                patterns[pId] = PatternData(
                    patternId = pId,
                    routeIdx = rIdx,
                    stopIndices = stopArr,
                    stopFlags = flagsArr,
                    tripCount = tripCount,
                    startSecs = sched.startSecs,
                    serviceIndices = sched.serviceIndices,
                    profileIds = sched.profileIds,
                    headsignIndices = sched.headsignIndices,
                    minArrOffsetSec = patMinArr,
                    maxDepOffsetSec = patMaxDep
                )
            }
        }

        val stopHasAnyPickup = BooleanArray(stopCount)
        val stopHasAnyDropOff = BooleanArray(stopCount)
        for (p in patterns) {
            if (p == null) continue
            val stopsArr = p.stopIndices
            val flagsArr = p.stopFlags
            for (seq in stopsArr.indices) {
                val sIdx = stopsArr[seq]
                val fl = flagsArr[seq].toInt()
                if ((fl and 1) != 0) stopHasAnyPickup[sIdx] = true
                if ((fl and 2) != 0) stopHasAnyDropOff[sIdx] = true
            }
        }

        val patternsByStop = Array(stopCount) { idx ->
            stopToPatternLists[idx].toIntArray()
        }

        fillMissingCitiesForRailStops(
            stopCityNorms = stopCityNorms,
            stopNames = stopNames,
            stopLats = stopLats,
            stopLons = stopLons,
            patternsByStop = patternsByStop,
            patterns = patterns,
            routeIsRail = routeIsRail
        )

        val cityBuckets = HashMap<String, MutableList<Int>>()
        for (idx in 0 until stopCount) {
            if (patternsByStop[idx].isEmpty()) continue
            val cityNorm = stopCityNorms[idx]
            if (cityNorm.isNotEmpty()) {
                cityBuckets.getOrPut(cityNorm) { mutableListOf() }.add(idx)
            }
        }
        val cityNormToStopIndices = HashMap<String, IntArray>(cityBuckets.size * 2)
        for ((k, list) in cityBuckets) {
            cityNormToStopIndices[k] = list.toIntArray()
        }

        return TransitNetwork(
            stopCount = stopCount,
            stopIds = stopIds,
            stopCodes = stopCodes,
            stopNames = stopNames,
            stopLats = stopLats,
            stopLons = stopLons,
            stopCityNorms = stopCityNorms,
            stopHasAnyPickup = stopHasAnyPickup,
            stopHasAnyDropOff = stopHasAnyDropOff,
            stopIdToIdx = stopIdToIdx,
            parentToChildIndices = parentToChildIndices,
            cityNormToStopIndices = cityNormToStopIndices,
            stopsGrid = stopsGrid,
            routeIds = routeIds,
            routeLineNumbers = routeLineNumbers,
            routeLineNames = routeLineNames,
            routeAgencyNames = routeAgencyNames,
            routeIsRail = routeIsRail,
            routeIsHeavyRail = routeIsHeavyRail,
            headsigns = headsigns,
            patterns = patterns,
            patternsByStop = patternsByStop,
            profiles = profiles,
            calendars = calendars,
            calendarExceptionsByDate = exceptionsImmutable,
            minDateInt = minDateInt,
            maxDateInt = maxDateInt
        )
    }

    private fun queryMaxInt(db: SQLiteDatabase, sql: String): Int {
        return db.rawQuery(sql, null).use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getInt(0) else -1
        }
    }

    private fun spatialCellKey(lat: Double, lon: Double): Long {
        val latIdx = (lat * 200).toInt()
        val lonIdx = (lon * 200).toInt()
        return (latIdx.toLong() shl 32) or (lonIdx.toLong() and 0xFFFFFFFFL)
    }

    private fun lowerBoundStartIndex(arr: IntArray, endExclusive: Int, target: Int): Int {
        var lo = 0
        var hi = endExclusive.coerceIn(0, arr.size)
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (arr[mid] < target) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun upperBoundStartIndex(arr: IntArray, startInclusive: Int, target: Int): Int {
        var lo = startInclusive.coerceIn(0, arr.size)
        var hi = arr.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (arr[mid] <= target) lo = mid + 1 else hi = mid
        }
        return lo - 1
    }

    private fun computeGeoTargetBound(
        network: TransitNetwork,
        stopIndices: Collection<Int>
    ): GeoTargetBound? {
        if (stopIndices.isEmpty()) return null
        var sumLat = 0.0
        var sumLon = 0.0
        var count = 0
        for (idx in stopIndices) {
            val lat = network.stopLats[idx]
            val lon = network.stopLons[idx]
            if (lat.isFinite() && lon.isFinite()) {
                sumLat += lat
                sumLon += lon
                count++
            }
        }
        if (count == 0) return null
        val cLat = sumLat / count
        val cLon = sumLon / count
        var maxR = 0.0
        for (idx in stopIndices) {
            val lat = network.stopLats[idx]
            val lon = network.stopLons[idx]
            if (lat.isFinite() && lon.isFinite()) {
                val d = calculateDistanceMeters(cLat, cLon, lat, lon) ?: continue
                if (d > maxR) maxR = d
            }
        }
        // עבור ערים גדולות במיוחד (רדיוס > 12 ק"מ) אין צורך בחסם עיגול
        if (maxR > 12_000.0) return null
        return GeoTargetBound(cLat, cLon, maxR)
    }

    private fun minTravelSecondsToTarget(
        network: TransitNetwork,
        stopIdx: Int,
        bound: GeoTargetBound?
    ): Int {
        if (bound == null) return 0
        val lat = network.stopLats[stopIdx]
        val lon = network.stopLons[stopIdx]
        if (!lat.isFinite() || !lon.isFinite()) return 0
        val d = calculateDistanceMeters(lat, lon, bound.centerLat, bound.centerLon) ?: return 0
        val minAir = (d - bound.maxRadiusMeters).coerceAtLeast(0.0)
        return (minAir / MAX_TRANSIT_AIR_SPEED_MPS).toInt()
    }

    private fun findStopsNearCoordinate(
        network: TransitNetwork,
        latitude: Double,
        longitude: Double,
        maxDistanceMeters: Double,
        maxCount: Int,
        requirePickup: Boolean = false,
        requireDropOff: Boolean = false,
        coverRoutes: Boolean = false
    ): List<NearbyStop> {
        val latIdx = (latitude * 200).toInt()
        val lonIdx = (longitude * 200).toInt()
        val cellRadius = ceil(maxDistanceMeters / 450.0).toInt().coerceIn(1, 7)

        val candidates = mutableListOf<NearbyStop>()
        for (dLat in -cellRadius..cellRadius) {
            for (dLon in -cellRadius..cellRadius) {
                val key = ((latIdx + dLat).toLong() shl 32) or ((lonIdx + dLon).toLong() and 0xFFFFFFFFL)
                val cell = network.stopsGrid[key] ?: continue

                for (stopIdx in cell) {
                    if (network.patternsByStop[stopIdx].isEmpty()) continue
                    if (requirePickup && !network.stopHasAnyPickup[stopIdx]) continue
                    if (requireDropOff && !network.stopHasAnyDropOff[stopIdx]) continue
                    val sLat = network.stopLats[stopIdx]
                    val sLon = network.stopLons[stopIdx]
                    val dist = calculateDistanceMeters(latitude, longitude, sLat, sLon) ?: continue
                    if (dist <= maxDistanceMeters) {
                        candidates.add(
                            NearbyStop(
                                stopIdx = stopIdx,
                                stopId = network.stopIds[stopIdx],
                                stopCode = network.stopCodes[stopIdx],
                                stopName = network.stopNames[stopIdx],
                                lat = sLat,
                                lon = sLon,
                                distanceMeters = dist,
                                walkMinutes = estimateWalkingMinutes(dist * WALK_URBAN_DETOUR_FACTOR)
                            )
                        )
                    }
                }
            }
        }

        val sortedCandidates = candidates.sortedBy { it.distanceMeters }
        if (!coverRoutes) return sortedCandidates.take(maxCount)
        return selectNearbyStopsByRouteCoverage(network, sortedCandidates, maxCount)
    }

    /**
     * בוחר תחנות קרובות כך שכל קו שעובר בטווח מיוצג בתחנה הקרובה ביותר שלו,
     * במקום לקחת את N התחנות הקרובות ביותר (שעלולות לשרת בדיוק את אותם קווים).
     */
    private fun selectNearbyStopsByRouteCoverage(
        network: TransitNetwork,
        sortedByDistance: List<NearbyStop>,
        maxCount: Int
    ): List<NearbyStop> {
        val coveredRoutes = HashSet<Int>()
        val picked = ArrayList<NearbyStop>()
        val skipped = ArrayList<NearbyStop>()
        for (stop in sortedByDistance) {
            var addsRoute = false
            for (pId in network.patternsByStop[stop.stopIdx]) {
                val rIdx = network.patterns[pId]?.routeIdx ?: continue
                if (coveredRoutes.add(rIdx)) addsRoute = true
            }
            if (addsRoute && picked.size < maxCount) {
                picked.add(stop)
            } else {
                skipped.add(stop)
            }
        }
        var i = 0
        while (picked.size < MIN_ENDPOINT_CANDIDATES && i < skipped.size) {
            picked.add(skipped[i])
            i++
        }
        if (picked.size > 1) picked.sortBy { it.distanceMeters }
        return picked
    }

    private fun resolveStopIndices(
        network: TransitNetwork,
        stopIds: List<String>
    ): List<Int> {
        val result = ArrayList<Int>(stopIds.size * 2)
        val seen = HashSet<Int>()
        for (sId in stopIds) {
            if (sId.isBlank()) continue
            val directIdx = network.stopIdToIdx[sId]
            if (directIdx != null && network.patternsByStop[directIdx].isNotEmpty() && seen.add(directIdx)) {
                result.add(directIdx)
            }
            val childIndices = network.parentToChildIndices[sId]
            if (childIndices != null) {
                for (cIdx in childIndices) {
                    if (network.patternsByStop[cIdx].isNotEmpty() && seen.add(cIdx)) {
                        result.add(cIdx)
                    }
                }
            }
        }
        return result
    }

    private fun resolveEndpointCityNorm(
        network: TransitNetwork,
        endpoint: RouteEndpoint
    ): String {
        return when (endpoint) {
            is RouteEndpoint.City -> network.resolveCanonicalCityNorm(endpoint.cityName)
            is RouteEndpoint.Stop -> {
                val indices = resolveStopIndices(network, listOf(endpoint.stopId))
                indices.firstNotNullOfOrNull { idx ->
                    network.stopCityNorms[idx].ifEmpty { null }
                }?.let { network.resolveCanonicalCityNorm(it) }.orEmpty()
            }
            is RouteEndpoint.StopGroup -> {
                val indices = resolveStopIndices(network, endpoint.stopIds)
                indices.firstNotNullOfOrNull { idx ->
                    network.stopCityNorms[idx].ifEmpty { null }
                }?.let { network.resolveCanonicalCityNorm(it) }.orEmpty()
            }
            is RouteEndpoint.Location -> {
                val nearby = findStopsNearCoordinate(
                    network,
                    endpoint.latitude,
                    endpoint.longitude,
                    endpoint.maxWalkMeters,
                    4
                ).ifEmpty {
                    findStopsNearCoordinate(
                        network,
                        endpoint.latitude,
                        endpoint.longitude,
                        EXTENDED_ENDPOINT_WALK_METERS,
                        4
                    )
                }
                nearby.firstNotNullOfOrNull { stop ->
                    network.stopCityNorms[stop.stopIdx].ifEmpty { null }
                }?.let { network.resolveCanonicalCityNorm(it) }.orEmpty()
            }
        }
    }

    private fun resolveEndpointCoordinates(
        network: TransitNetwork,
        endpoint: RouteEndpoint
    ): Pair<Double, Double>? {
        return when (endpoint) {
            is RouteEndpoint.Location -> endpoint.latitude to endpoint.longitude
            is RouteEndpoint.Stop -> {
                val idx = resolveStopIndices(network, listOf(endpoint.stopId)).firstOrNull()
                    ?: network.stopIdToIdx[endpoint.stopId]
                    ?: return null
                val lat = network.stopLats[idx]
                val lon = network.stopLons[idx]
                if (lat.isFinite() && lon.isFinite()) lat to lon else null
            }
            is RouteEndpoint.StopGroup -> {
                val idx = resolveStopIndices(network, endpoint.stopIds).firstOrNull()
                    ?: endpoint.stopIds.firstNotNullOfOrNull { network.stopIdToIdx[it] }
                    ?: return null
                val lat = network.stopLats[idx]
                val lon = network.stopLons[idx]
                if (lat.isFinite() && lon.isFinite()) lat to lon else null
            }
            is RouteEndpoint.City -> null
        }
    }

    private fun resolveEndpointDisplayInfo(
        network: TransitNetwork,
        endpoint: RouteEndpoint
    ): Triple<String, String, String> {
        return when (endpoint) {
            is RouteEndpoint.Location -> Triple("coord:${endpoint.latitude},${endpoint.longitude}", endpoint.name, "")
            is RouteEndpoint.Stop -> {
                val idx = network.stopIdToIdx[endpoint.stopId]
                val label = endpoint.name.ifBlank { if (idx != null) network.stopNames[idx] else endpoint.stopId }
                val code = if (idx != null) network.stopCodes[idx] else ""
                Triple(endpoint.stopId, label, code)
            }
            is RouteEndpoint.StopGroup -> {
                val firstId = endpoint.stopIds.firstOrNull().orEmpty()
                val idx = network.stopIdToIdx[firstId]
                val label = endpoint.name.ifBlank { if (idx != null) network.stopNames[idx] else firstId }
                val code = if (idx != null) network.stopCodes[idx] else ""
                Triple(firstId, label, code)
            }
            is RouteEndpoint.City -> Triple("city:${endpoint.cityName}", endpoint.cityName, "")
        }
    }

    private fun buildWalkOnlyJourneyIfClose(
        network: TransitNetwork,
        origin: RouteEndpoint,
        destination: RouteEndpoint,
        targetTime: LocalDateTime,
        isArriveBy: Boolean,
        directAirDist: Double?
    ): Journey? {
        if (directAirDist == null || directAirDist < 20.0 || directAirDist > MAX_WALK_ONLY_AIR_METERS) {
            return null
        }
        val oCoord = resolveEndpointCoordinates(network, origin) ?: return null
        val dCoord = resolveEndpointCoordinates(network, destination) ?: return null

        val estimatedDist = directAirDist * WALK_URBAN_DETOUR_FACTOR
        val estimatedMins = estimateWalkingMinutes(estimatedDist)
        if (estimatedMins > MAX_WALK_ONLY_MINUTES) return null

        val (_, originName, _) = resolveEndpointDisplayInfo(network, origin)
        val (destId, destName, destCode) = resolveEndpointDisplayInfo(network, destination)

        val depAt = if (isArriveBy) targetTime.minusMinutes(estimatedMins) else targetTime
        val arrAt = depAt.plusMinutes(estimatedMins)

        return Journey(
            legs = emptyList(),
            departureAt = depAt,
            arrivalAt = arrAt,
            durationMinutes = estimatedMins,
            transfers = 0,
            initialWalk = InitialWalk(
                fromName = originName,
                fromLat = oCoord.first,
                fromLon = oCoord.second,
                toStopId = destId,
                toStopName = destName,
                toLat = dCoord.first,
                toLon = dCoord.second,
                distanceMeters = estimatedDist,
                walkMinutes = estimatedMins,
                toStopCode = destCode
            )
        )
    }

    fun findJourneys(
        originStopId: String,
        destinationStopId: String,
        departureTime: LocalDateTime = nowIsrael(),
        maxTransfers: Int = 3,
        minimumTransferMinutes: Long = DEFAULT_MINIMUM_TRANSFER_MINUTES,
        allowWalkingTransfers: Boolean = true,
        maxResults: Int = 5,
        transitModePreference: TransitModePreference = TransitModePreference.ALL,
        isArriveBy: Boolean = false,
        maxTransferWaitMinutes: Long? = null,
        routeSortPreference: RouteSortPreference = RouteSortPreference.DEFAULT,
        isCancelled: () -> Boolean = { false }
    ): SearchResult {
        if (originStopId.isBlank() || destinationStopId.isBlank()) {
            return SearchResult(emptyList(), appContext.getString(R.string.route_error_select_origin_dest))
        }

        return findJourneys(
            origin = RouteEndpoint.Stop(originStopId),
            destination = RouteEndpoint.Stop(destinationStopId),
            departureTime = departureTime,
            maxTransfers = maxTransfers,
            minimumTransferMinutes = minimumTransferMinutes,
            allowWalkingTransfers = allowWalkingTransfers,
            maxResults = maxResults,
            transitModePreference = transitModePreference,
            isArriveBy = isArriveBy,
            maxTransferWaitMinutes = maxTransferWaitMinutes,
            routeSortPreference = routeSortPreference,
            isCancelled = isCancelled
        )
    }

    fun findJourneys(
        origin: RouteEndpoint,
        destination: RouteEndpoint,
        departureTime: LocalDateTime = nowIsrael(),
        maxTransfers: Int = 3,
        minimumTransferMinutes: Long = DEFAULT_MINIMUM_TRANSFER_MINUTES,
        allowWalkingTransfers: Boolean = true,
        maxResults: Int = 5,
        transitModePreference: TransitModePreference = TransitModePreference.ALL,
        isArriveBy: Boolean = false,
        maxTransferWaitMinutes: Long? = null,
        routeSortPreference: RouteSortPreference = RouteSortPreference.DEFAULT,
        isCancelled: () -> Boolean = { false }
    ): SearchResult {

        if (origin is RouteEndpoint.Stop && destination is RouteEndpoint.Stop) {
            if (origin.stopId.isBlank() || destination.stopId.isBlank()) {
                return SearchResult(emptyList(), appContext.getString(R.string.route_error_select_origin_dest))
            }
            if (origin.stopId == destination.stopId) {
                return SearchResult(emptyList(), appContext.getString(R.string.route_error_same_stop))
            }
        }

        if (origin is RouteEndpoint.Location && destination is RouteEndpoint.Location) {
            val directDist = calculateDistanceMeters(
                origin.latitude, origin.longitude,
                destination.latitude, destination.longitude
            )
            if (directDist != null && directDist < 20.0) {
                return SearchResult(emptyList(), appContext.getString(R.string.route_error_same_address))
            }
        }

        if (maxTransfers !in 0..MAX_ALLOWED_TRANSFERS) {
            return SearchResult(
                emptyList(),
                appContext.getString(R.string.route_error_invalid_max_transfers, MAX_ALLOWED_TRANSFERS)
            )
        }

        if (maxResults !in 1..20) {
            return SearchResult(emptyList(), appContext.getString(R.string.route_error_invalid_max_results))
        }

        if (isCancelled()) return SearchResult(emptyList())

        val effectiveMaxTransfers = maxTransfers.coerceIn(0, MAX_ALLOWED_TRANSFERS)
        val effectiveMinTransferMins = minimumTransferMinutes.coerceAtLeast(1L)
        val effectiveBufferSec = (effectiveMinTransferMins * 60L).toInt()
        val effectiveMaxWaitSec = maxTransferWaitMinutes?.takeIf { it >= minimumTransferMinutes }?.let { (it * 60L).toInt() }

        val network = try {
            getOrLoadNetwork()
        } catch (_: OutOfMemoryError) {
            return SearchResult(emptyList(), appContext.getString(R.string.route_error_oom_loading))
        } catch (e: Exception) {
            return SearchResult(
                emptyList(),
                appContext.getString(
                    R.string.route_error_loading_network,
                    e.message ?: appContext.getString(R.string.common_unknown_error)
                )
            )
        } ?: return SearchResult(emptyList(), appContext.getString(R.string.route_error_no_database))

        if (network.patterns.isEmpty()) {
            return SearchResult(emptyList(), appContext.getString(R.string.route_error_empty_patterns))
        }

        if (isCancelled()) return SearchResult(emptyList())

        return try {
            // 1. Both endpoints are Cities (עיר <-> עיר): direct lines only, up to 10 results
            if (origin is RouteEndpoint.City && destination is RouteEndpoint.City) {
                return searchCityToCity(
                    network = network,
                    originCity = origin.cityName,
                    destinationCity = destination.cityName,
                    targetTime = departureTime,
                    maxResults = maxOf(maxResults, CITY_TO_CITY_MAX_RESULTS),
                    transitModePreference = transitModePreference,
                    isArriveBy = isArriveBy,
                    routeSortPreference = routeSortPreference,
                    isCancelled = isCancelled
                )
            }

            // 2. City on one side only: enforce same-city check & transfer restrictions
            val originIsCity = origin is RouteEndpoint.City
            val destIsCity = destination is RouteEndpoint.City

            var blockedTransferCityNorm = ""
            var allowedTransferCityNorm = ""

            if (originIsCity) {
                val cityA = network.resolveCanonicalCityNorm((origin as RouteEndpoint.City).cityName)
                val destCity = resolveEndpointCityNorm(network, destination)
                if (cityA.isNotEmpty() && cityA == destCity) {
                    return SearchResult(
                        emptyList(),
                        appContext.getString(R.string.route_error_stop_inside_city, bidi(origin.cityName))
                    )
                }
                blockedTransferCityNorm = cityA
                allowedTransferCityNorm = destCity
            } else if (destIsCity) {
                val cityB = network.resolveCanonicalCityNorm((destination as RouteEndpoint.City).cityName)
                val originCity = resolveEndpointCityNorm(network, origin)
                if (cityB.isNotEmpty() && cityB == originCity) {
                    return SearchResult(
                        emptyList(),
                        appContext.getString(R.string.route_error_stop_inside_city, bidi(destination.cityName))
                    )
                }
                blockedTransferCityNorm = cityB
                allowedTransferCityNorm = originCity
            }

            val originStopIndices = when (origin) {
                is RouteEndpoint.Stop -> resolveStopIndices(network, listOf(origin.stopId))
                is RouteEndpoint.StopGroup -> resolveStopIndices(network, origin.stopIds)
                is RouteEndpoint.City -> network.getCityStopIndices(network.resolveCanonicalCityNorm(origin.cityName)).toList()
                is RouteEndpoint.Location -> emptyList()
            }

            if (origin !is RouteEndpoint.Location && originStopIndices.isEmpty()) {
                val msg = appContext.getString(
                    if (originIsCity) R.string.route_error_no_active_stops_origin_city
                    else R.string.route_error_origin_stop_not_in_routes
                )
                return SearchResult(emptyList(), msg)
            }

            val destStopIndices = when (destination) {
                is RouteEndpoint.Stop -> resolveStopIndices(network, listOf(destination.stopId))
                is RouteEndpoint.StopGroup -> resolveStopIndices(network, destination.stopIds)
                is RouteEndpoint.City -> network.getCityStopIndices(network.resolveCanonicalCityNorm(destination.cityName)).toList()
                is RouteEndpoint.Location -> emptyList()
            }

            if (destination !is RouteEndpoint.Location && destStopIndices.isEmpty()) {
                val msg = appContext.getString(
                    if (destIsCity) R.string.route_error_no_active_stops_dest_city
                    else R.string.route_error_dest_stop_not_in_routes
                )
                return SearchResult(emptyList(), msg)
            }

            if (origin !is RouteEndpoint.Location && destination !is RouteEndpoint.Location) {
                val originSet = originStopIndices.toHashSet()
                if (destStopIndices.any { it in originSet }) {
                    return SearchResult(emptyList(), appContext.getString(R.string.route_error_same_stop))
                }
            }

            val directEndpointsAirDist = if (!originIsCity && !destIsCity) {
                val oCoord = resolveEndpointCoordinates(network, origin)
                val dCoord = resolveEndpointCoordinates(network, destination)
                if (oCoord != null && dCoord != null) {
                    calculateDistanceMeters(oCoord.first, oCoord.second, dCoord.first, dCoord.second)
                } else null
            } else null

            val walkOnlyCandidate = buildWalkOnlyJourneyIfClose(
                network = network,
                origin = origin,
                destination = destination,
                targetTime = departureTime,
                isArriveBy = isArriveBy,
                directAirDist = directEndpointsAirDist
            )

            // שלב מקדים מהיר: שימוש באומדן הליכה מהיר (ללא קריאות GraphHopper לפני RAPTOR)
            val initialWalks = HashMap<Int, InitialWalk?>()
            if (origin is RouteEndpoint.Location) {
                var nearbyOrigin = findStopsNearCoordinate(
                    network,
                    origin.latitude,
                    origin.longitude,
                    origin.maxWalkMeters,
                    MAX_COVERAGE_ENDPOINT_CANDIDATES,
                    requirePickup = true,
                    coverRoutes = true
                )
                if (nearbyOrigin.size < 3) {
                    nearbyOrigin = findStopsNearCoordinate(
                        network,
                        origin.latitude,
                        origin.longitude,
                        maxOf(origin.maxWalkMeters, FALLBACK_ENDPOINT_WALK_METERS),
                        MAX_COVERAGE_ENDPOINT_CANDIDATES,
                        requirePickup = true,
                        coverRoutes = true
                    )
                }
                if (nearbyOrigin.isEmpty()) {
                    nearbyOrigin = findStopsNearCoordinate(
                        network,
                        origin.latitude,
                        origin.longitude,
                        EXTENDED_ENDPOINT_WALK_METERS,
                        6,
                        requirePickup = true
                    )
                }
                if (nearbyOrigin.isEmpty()) {
                    if (walkOnlyCandidate != null) {
                        val refinedWalk = refineJourneysWithGraphHopper(
                            journeys = listOf(walkOnlyCandidate),
                            minTransferMinutes = effectiveMinTransferMins,
                            maxTransferWaitSec = null,
                            maxResults = 1,
                            isCancelled = isCancelled
                        )
                        return SearchResult(refinedWalk.ifEmpty { listOf(walkOnlyCandidate) })
                    }
                    return SearchResult(emptyList(), appContext.getString(R.string.route_error_no_stops_near_origin))
                }
                for (stop in nearbyOrigin) {
                    val estDist = stop.distanceMeters * WALK_URBAN_DETOUR_FACTOR
                    val estMins = estimateWalkingMinutes(estDist)
                    initialWalks[stop.stopIdx] = InitialWalk(
                        fromName = origin.name,
                        fromLat = origin.latitude,
                        fromLon = origin.longitude,
                        toStopId = stop.stopId,
                        toStopName = stop.stopName,
                        toLat = stop.lat,
                        toLon = stop.lon,
                        distanceMeters = estDist,
                        walkMinutes = estMins,
                        toStopCode = stop.stopCode
                    )
                }
            } else {
                for (idx in originStopIndices) {
                    initialWalks[idx] = null
                }

                // כמו ביעד: מתחנת מוצא אפשר גם ללכת לתחנה סמוכה שיש בה קו מתאים יותר
                if (allowWalkingTransfers && !originIsCity && originStopIndices.isNotEmpty()) {
                    for (originIdx in originStopIndices) {
                        val oLat = network.stopLats[originIdx]
                        val oLon = network.stopLons[originIdx]
                        if (!oLat.isFinite() || !oLon.isFinite()) continue
                        for (neighbor in network.getTransferNeighbors(originIdx)) {
                            if (!network.stopHasAnyPickup[neighbor.stopIdx]) continue
                            if (neighbor.stopIdx in initialWalks) continue
                            if (blockedTransferCityNorm.isNotEmpty() &&
                                network.stopCityNorms[neighbor.stopIdx] == blockedTransferCityNorm
                            ) {
                                continue
                            }
                            val nLat = network.stopLats[neighbor.stopIdx]
                            val nLon = network.stopLons[neighbor.stopIdx]
                            initialWalks[neighbor.stopIdx] = InitialWalk(
                                fromName = network.stopNames[originIdx],
                                fromLat = oLat,
                                fromLon = oLon,
                                toStopId = network.stopIds[neighbor.stopIdx],
                                toStopName = network.stopNames[neighbor.stopIdx],
                                toLat = if (nLat.isFinite()) nLat else null,
                                toLon = if (nLon.isFinite()) nLon else null,
                                distanceMeters = neighbor.distanceMeters,
                                walkMinutes = neighbor.walkMinutes,
                                toStopCode = network.stopCodes[neighbor.stopIdx]
                            )
                        }
                    }
                }
            }

            val destinationTargets = HashMap<Int, FinalWalk?>()
            if (destination is RouteEndpoint.Location) {
                var nearbyDest = findStopsNearCoordinate(
                    network,
                    destination.latitude,
                    destination.longitude,
                    destination.maxWalkMeters,
                    MAX_COVERAGE_ENDPOINT_CANDIDATES,
                    requireDropOff = true,
                    coverRoutes = true
                )
                if (nearbyDest.size < 3) {
                    nearbyDest = findStopsNearCoordinate(
                        network,
                        destination.latitude,
                        destination.longitude,
                        maxOf(destination.maxWalkMeters, FALLBACK_ENDPOINT_WALK_METERS),
                        MAX_COVERAGE_ENDPOINT_CANDIDATES,
                        requireDropOff = true,
                        coverRoutes = true
                    )
                }
                if (nearbyDest.isEmpty()) {
                    nearbyDest = findStopsNearCoordinate(
                        network,
                        destination.latitude,
                        destination.longitude,
                        EXTENDED_ENDPOINT_WALK_METERS,
                        6,
                        requireDropOff = true
                    )
                }
                if (nearbyDest.isEmpty()) {
                    if (walkOnlyCandidate != null) {
                        val refinedWalk = refineJourneysWithGraphHopper(
                            journeys = listOf(walkOnlyCandidate),
                            minTransferMinutes = effectiveMinTransferMins,
                            maxTransferWaitSec = null,
                            maxResults = 1,
                            isCancelled = isCancelled
                        )
                        return SearchResult(refinedWalk.ifEmpty { listOf(walkOnlyCandidate) })
                    }
                    return SearchResult(emptyList(), appContext.getString(R.string.route_error_no_stops_near_dest))
                }
                for (stop in nearbyDest) {
                    val estDist = stop.distanceMeters * WALK_URBAN_DETOUR_FACTOR
                    val estMins = estimateWalkingMinutes(estDist)
                    destinationTargets[stop.stopIdx] = FinalWalk(
                        fromStopId = stop.stopId,
                        fromStopName = stop.stopName,
                        fromLat = stop.lat,
                        fromLon = stop.lon,
                        toStopId = "coord:${destination.latitude},${destination.longitude}",
                        toStopName = destination.name,
                        toLat = destination.latitude,
                        toLon = destination.longitude,
                        distanceMeters = estDist,
                        walkMinutes = estMins,
                        fromStopCode = stop.stopCode,
                        toStopCode = ""
                    )
                }
            } else {
                for (idx in destStopIndices) {
                    destinationTargets[idx] = null
                }

                if (allowWalkingTransfers && !destIsCity && destStopIndices.isNotEmpty()) {
                    for (targetIdx in destStopIndices) {
                        val destLat = network.stopLats[targetIdx]
                        val destLon = network.stopLons[targetIdx]
                        for (neighbor in network.getTransferNeighbors(targetIdx)) {
                            if (!network.stopHasAnyDropOff[neighbor.stopIdx]) continue
                            if (neighbor.stopIdx !in destinationTargets) {
                                if (blockedTransferCityNorm.isNotEmpty() &&
                                    network.stopCityNorms[neighbor.stopIdx] == blockedTransferCityNorm
                                ) {
                                    continue
                                }
                                val fromLat = network.stopLats[neighbor.stopIdx]
                                val fromLon = network.stopLons[neighbor.stopIdx]
                                destinationTargets[neighbor.stopIdx] = FinalWalk(
                                    fromStopId = network.stopIds[neighbor.stopIdx],
                                    fromStopName = network.stopNames[neighbor.stopIdx],
                                    fromLat = if (fromLat.isFinite()) fromLat else null,
                                    fromLon = if (fromLon.isFinite()) fromLon else null,
                                    toStopId = network.stopIds[targetIdx],
                                    toStopName = network.stopNames[targetIdx],
                                    toLat = if (destLat.isFinite()) destLat else null,
                                    toLon = if (destLon.isFinite()) destLon else null,
                                    distanceMeters = neighbor.distanceMeters,
                                    walkMinutes = neighbor.walkMinutes,
                                    fromStopCode = network.stopCodes[neighbor.stopIdx],
                                    toStopCode = network.stopCodes[targetIdx]
                                )
                            }
                        }
                    }
                }
            }

            if (isArriveBy) {
                searchArriveBy(
                    network = network,
                    targetArrivalTime = departureTime,
                    initialWalks = initialWalks,
                    destinationTargets = destinationTargets,
                    maxTransfers = effectiveMaxTransfers,
                    minTransferMinutes = effectiveMinTransferMins,
                    transferBufferSec = effectiveBufferSec,
                    maxTransferWaitSec = effectiveMaxWaitSec,
                    allowWalkingTransfers = allowWalkingTransfers,
                    maxResults = maxResults,
                    transitModePreference = transitModePreference,
                    routeSortPreference = routeSortPreference,
                    blockedTransferCityNorm = blockedTransferCityNorm,
                    allowedTransferCityNorm = allowedTransferCityNorm,
                    dedupeByTrip = originIsCity || destIsCity,
                    directEndpointsAirDist = directEndpointsAirDist,
                    walkOnlyCandidate = walkOnlyCandidate,
                    isCancelled = isCancelled
                )
            } else {
                val baseDate = departureTime.toLocalDate()
                val baseDepSec = departureTime.toLocalTime().toSecondOfDay()
                val initialSeeds = HashMap<Int, Pair<Int, InitialWalk?>>(initialWalks.size * 2)
                for ((stopIdx, walk) in initialWalks) {
                    val readySec = baseDepSec + ((walk?.walkMinutes ?: 0L) * 60L).toInt()
                    initialSeeds[stopIdx] = readySec to walk
                }

                runMultiWaveRaptor(
                    network = network,
                    baseDate = baseDate,
                    baseDepSec = baseDepSec,
                    requestedDepartureTime = departureTime,
                    initialSeeds = initialSeeds,
                    destinationTargets = destinationTargets,
                    maxTransfers = effectiveMaxTransfers,
                    minTransferMinutes = effectiveMinTransferMins,
                    transferBufferSec = effectiveBufferSec,
                    maxTransferWaitSec = effectiveMaxWaitSec,
                    allowWalkingTransfers = allowWalkingTransfers,
                    maxResults = maxResults,
                    transitModePreference = transitModePreference,
                    routeSortPreference = routeSortPreference,
                    blockedTransferCityNorm = blockedTransferCityNorm,
                    allowedTransferCityNorm = allowedTransferCityNorm,
                    dedupeByTrip = originIsCity || destIsCity,
                    directEndpointsAirDist = directEndpointsAirDist,
                    walkOnlyCandidate = walkOnlyCandidate,
                    isCancelled = isCancelled
                )
            }
        } catch (_: OutOfMemoryError) {
            SearchResult(emptyList(), appContext.getString(R.string.route_error_oom_routing))
        } catch (e: Exception) {
            SearchResult(
                emptyList(),
                appContext.getString(
                    R.string.route_error_routing_exception,
                    e.message ?: appContext.getString(R.string.common_unknown_error)
                )
            )
        }
    }

    private fun searchCityToCity(
        network: TransitNetwork,
        originCity: String,
        destinationCity: String,
        targetTime: LocalDateTime,
        maxResults: Int,
        transitModePreference: TransitModePreference,
        isArriveBy: Boolean,
        routeSortPreference: RouteSortPreference,
        isCancelled: () -> Boolean = { false }
    ): SearchResult {
        val normA = network.resolveCanonicalCityNorm(originCity)
        val normB = network.resolveCanonicalCityNorm(destinationCity)
        if (normA.isEmpty() || normB.isEmpty()) {
            return SearchResult(emptyList(), appContext.getString(R.string.route_error_city_not_recognized))
        }
        if (normA == normB) {
            return SearchResult(emptyList(), appContext.getString(R.string.route_error_same_city))
        }

        val stopsA = network.getCityStopIndices(normA)
        val stopsB = network.getCityStopIndices(normB)
        if (stopsA.isEmpty() || stopsB.isEmpty()) {
            return SearchResult(emptyList(), appContext.getString(R.string.route_error_no_stops_in_cities))
        }

        val isStopInA = BooleanArray(network.stopCount)
        for (s in stopsA) isStopInA[s] = true
        val isStopInB = BooleanArray(network.stopCount)
        for (s in stopsB) isStopInB[s] = true

        val candidatePatternIds = HashSet<Int>()
        for (s in stopsA) {
            for (pId in network.patternsByStop[s]) {
                candidatePatternIds.add(pId)
            }
        }

        data class CityPatternSpan(
            val pattern: PatternData,
            val boardSeq: Int,
            val alightSeq: Int
        )

        val busOnly = transitModePreference == TransitModePreference.BUS_ONLY
        val preferTrain = transitModePreference == TransitModePreference.PREFER_TRAIN
        val matchingPatterns = ArrayList<CityPatternSpan>()

        for (pId in candidatePatternIds) {
            if (isCancelled()) return SearchResult(emptyList())
            val pattern = network.patterns[pId] ?: continue
            if (busOnly && network.routeIsRail[pattern.routeIdx]) continue
            val stopsInPat = pattern.stopIndices
            val flagsInPat = pattern.stopFlags
            var firstA = -1
            var firstBAfterA = -1
            for (seq in stopsInPat.indices) {
                val sIdx = stopsInPat[seq]
                val flags = flagsInPat[seq].toInt()
                if (firstA < 0) {
                    if (isStopInA[sIdx] && (flags and 1) != 0) {
                        firstA = seq
                    }
                } else if (isStopInB[sIdx] && (flags and 2) != 0) {
                    firstBAfterA = seq
                    break
                }
            }
            if (firstA >= 0 && firstBAfterA > firstA) {
                matchingPatterns.add(CityPatternSpan(pattern, firstA, firstBAfterA))
            }
        }

        if (matchingPatterns.isEmpty()) {
            val msg = appContext.getString(
                if (busOnly) R.string.route_error_no_direct_bus_city_to_city
                else R.string.route_error_no_direct_lines_city_to_city,
                bidi(originCity),
                bidi(destinationCity)
            )
            return SearchResult(emptyList(), msg)
        }

        fun collectDirectCityTrips(
            anchorTime: LocalDateTime,
            arriveByMode: Boolean
        ): List<Journey> {
            val baseDate = anchorTime.toLocalDate()
            val anchorSec = anchorTime.toLocalTime().toSecondOfDay()
            val minWindowSec = if (arriveByMode) anchorSec - (MAX_JOURNEY_MINUTES * 60L).toInt() else anchorSec
            val maxWindowSec = if (arriveByMode) anchorSec else anchorSec + (MAX_JOURNEY_MINUTES * 60L).toInt()
            val nowFloor = if (arriveByMode) nowIsrael().withSecond(0).withNano(0) else null

            val dayOffsets = if (arriveByMode) {
                intArrayOf(-1, 0, 1)
            } else if (anchorSec < 5 * 3600) {
                intArrayOf(-1, 0, 1)
            } else {
                intArrayOf(0, 1)
            }
            val activeByOffset = Array(dayOffsets.size) { i ->
                network.getActiveServicesFor(baseDate.plusDays(dayOffsets[i].toLong()))
            }

            val baseMidnight = baseDate.atStartOfDay()
            val candidates = ArrayList<Pair<Int, Journey>>()

            for (span in matchingPatterns) {
                if (isCancelled()) return emptyList()
                val pattern = span.pattern
                val bStopIdx = pattern.stopIndices[span.boardSeq]
                val aStopIdx = pattern.stopIndices[span.alightSeq]
                val rIdx = pattern.routeIdx

                val bLat = network.stopLats[bStopIdx]
                val bLon = network.stopLons[bStopIdx]
                val aLat = network.stopLats[aStopIdx]
                val aLon = network.stopLons[aStopIdx]

                for (dIdx in dayOffsets.indices) {
                    val dayOffsetSec = dayOffsets[dIdx] * 86400
                    val activeServices = activeByOffset[dIdx]

                    val startTrip = lowerBoundStartIndex(
                        pattern.startSecs,
                        pattern.tripCount,
                        minWindowSec - dayOffsetSec - pattern.maxDepOffsetSec
                    )
                    for (tripIdx in startTrip until pattern.tripCount) {
                        val sIdx = pattern.serviceIndices[tripIdx]
                        if (sIdx !in activeServices.indices || !activeServices[sIdx]) continue

                        val profile = network.profiles[pattern.profileIds[tripIdx]] ?: continue
                        if (span.boardSeq >= profile.depOffsets.size || span.alightSeq >= profile.arrOffsets.size) continue

                        val startWithDay = dayOffsetSec + pattern.startSecs[tripIdx]
                        val depSec = startWithDay + profile.depOffsets[span.boardSeq]
                        val arrSec = startWithDay + profile.arrOffsets[span.alightSeq]
                        if (arrSec < depSec) continue

                        if (arriveByMode) {
                            if (arrSec > maxWindowSec || arrSec < minWindowSec) continue
                        } else {
                            if (depSec < minWindowSec || depSec > maxWindowSec) continue
                        }

                        val depAt = baseMidnight.plusSeconds(depSec.toLong())
                        if (nowFloor != null && anchorTime.isAfter(nowFloor) && depAt.isBefore(nowFloor)) {
                            continue
                        }
                        val arrAt = baseMidnight.plusSeconds(arrSec.toLong())
                        val duration = Duration.between(depAt, arrAt).toMinutes()
                        if (duration < 0L || duration > MAX_JOURNEY_MINUTES) continue

                        val hIdx = pattern.headsignIndices[tripIdx]
                        val headsign = if (hIdx in network.headsigns.indices) network.headsigns[hIdx] else ""

                        val leg = RouteLeg(
                            tripId = "${pattern.patternId}:$tripIdx",
                            routeId = network.routeIds[rIdx],
                            lineNumber = network.routeLineNumbers[rIdx],
                            lineName = network.routeLineNames[rIdx],
                            agencyName = network.routeAgencyNames[rIdx],
                            headsign = headsign,
                            fromStopId = network.stopIds[bStopIdx],
                            fromStopName = network.stopNames[bStopIdx],
                            fromLat = if (bLat.isFinite()) bLat else null,
                            fromLon = if (bLon.isFinite()) bLon else null,
                            toStopId = network.stopIds[aStopIdx],
                            toStopName = network.stopNames[aStopIdx],
                            toLat = if (aLat.isFinite()) aLat else null,
                            toLon = if (aLon.isFinite()) aLon else null,
                            departureAt = depAt,
                            arrivalAt = arrAt,
                            isRail = network.routeIsRail[rIdx],
                            isHeavyRail = network.routeIsHeavyRail[rIdx],
                            fromStopCode = network.stopCodes[bStopIdx],
                            toStopCode = network.stopCodes[aStopIdx]
                        )

                        candidates.add(
                            rIdx to Journey(
                                legs = listOf(leg),
                                departureAt = depAt,
                                arrivalAt = arrAt,
                                durationMinutes = duration,
                                transfers = 0
                            )
                        )
                    }
                }
            }

            if (candidates.isEmpty() || isCancelled()) return emptyList()

            val ordered = if (arriveByMode) {
                candidates.sortedWith(
                    compareByDescending<Pair<Int, Journey>> { (rIdx, j) ->
                        if (preferTrain && network.routeIsRail[rIdx]) j.arrivalAt.plusMinutes(5) else j.arrivalAt
                    }.thenByDescending { it.second.arrivalAt }
                        .thenByDescending { it.second.departureAt }
                )
            } else {
                candidates.sortedWith(
                    compareBy<Pair<Int, Journey>>(
                        { (rIdx, j) ->
                            if (preferTrain && network.routeIsRail[rIdx]) j.departureAt.minusMinutes(10) else j.departureAt
                        },
                        { it.second.departureAt },
                        { it.second.arrivalAt }
                    )
                )
            }

            val selected = ArrayList<Journey>(maxResults * 2)
            val usedTripKeys = HashSet<String>()
            val usedRoutes = HashSet<Int>()

            for ((rIdx, journey) in ordered) {
                if (selected.size >= maxResults * 2) break
                val tripKey = journey.legs.first().tripId + "@" + journey.departureAt
                if (usedRoutes.add(rIdx) && usedTripKeys.add(tripKey)) {
                    selected.add(journey)
                }
            }

            if (selected.size < maxResults * 2) {
                for ((_, journey) in ordered) {
                    if (selected.size >= maxResults * 2) break
                    val tripKey = journey.legs.first().tripId + "@" + journey.departureAt
                    if (usedTripKeys.add(tripKey)) {
                        selected.add(journey)
                    }
                }
            }

            return rankJourneysByPreference(
                journeys = selected,
                preference = routeSortPreference,
                preferTrain = preferTrain,
                isArriveBy = arriveByMode,
                maxResults = maxResults
            )
        }

        if (!isArriveBy) {
            val found = collectDirectCityTrips(targetTime, arriveByMode = false)
            if (isCancelled()) return SearchResult(emptyList())
            return if (found.isEmpty()) {
                SearchResult(
                    emptyList(),
                    appContext.getString(
                        R.string.route_error_no_direct_trips_city_at_time,
                        bidi(originCity),
                        bidi(destinationCity)
                    )
                )
            } else {
                SearchResult(found)
            }
        } else {
            val found = collectDirectCityTrips(targetTime, arriveByMode = true)
            if (isCancelled()) return SearchResult(emptyList())
            if (found.isNotEmpty()) {
                return SearchResult(found)
            }
            val now = nowIsrael()
            val fallbackAnchor = maxOf(now, targetTime.minusHours(3))
            val fallback = collectDirectCityTrips(fallbackAnchor, arriveByMode = false)
            if (isCancelled()) return SearchResult(emptyList())
            return if (fallback.isEmpty()) {
                SearchResult(
                    emptyList(),
                    appContext.getString(
                        R.string.route_error_no_direct_trips_city,
                        bidi(originCity),
                        bidi(destinationCity)
                    )
                )
            } else {
                SearchResult(
                    journeys = fallback.take(1),
                    arrivalDeadlineMissed = true
                )
            }
        }
    }

    private fun runMultiWaveRaptor(
        network: TransitNetwork,
        baseDate: LocalDate,
        baseDepSec: Int,
        requestedDepartureTime: LocalDateTime,
        initialSeeds: Map<Int, Pair<Int, InitialWalk?>>,
        destinationTargets: Map<Int, FinalWalk?>,
        maxTransfers: Int,
        minTransferMinutes: Long,
        transferBufferSec: Int,
        maxTransferWaitSec: Int?,
        allowWalkingTransfers: Boolean,
        maxResults: Int,
        transitModePreference: TransitModePreference,
        routeSortPreference: RouteSortPreference,
        blockedTransferCityNorm: String = "",
        allowedTransferCityNorm: String = "",
        dedupeByTrip: Boolean = false,
        directEndpointsAirDist: Double? = null,
        walkOnlyCandidate: Journey? = null,
        isCancelled: () -> Boolean = { false }
    ): SearchResult {
        val busOnly = transitModePreference == TransitModePreference.BUS_ONLY
        val preferTrain = transitModePreference == TransitModePreference.PREFER_TRAIN

        val dayOffsets = if (baseDepSec < 5 * 3600) {
            intArrayOf(-1, 0, 1)
        } else {
            intArrayOf(0, 1)
        }
        val activeServicesByOffset = Array(dayOffsets.size) { i ->
            network.getActiveServicesFor(baseDate.plusDays(dayOffsets[i].toLong()))
        }
        val destGeoBound = computeGeoTargetBound(network, destinationTargets.keys)

        val rawCandidates = ArrayList<Journey>(maxResults * 4)
        val seenKeys = HashSet<String>()
        val excludedFirstLegRoutes = HashSet<String>()
        val baseMidnight = baseDate.atStartOfDay()

        fun addWaveResults(journeys: List<Journey>): Int {
            var earliestDepSec = Int.MAX_VALUE
            for (journey in journeys) {
                val depSec = Duration.between(baseMidnight, journey.departureAt).seconds.toInt()
                if (depSec < earliestDepSec) earliestDepSec = depSec
                val key = if (dedupeByTrip) {
                    journey.legs.joinToString("|") { "${it.tripId}@${it.departureAt}" }
                } else {
                    journeyKey(journey)
                }
                if (seenKeys.add(key)) {
                    rawCandidates.add(journey)
                }
            }
            return earliestDepSec
        }

        // גל 0 ראשי מזמן הבסיס
        val round1WindowSec = baseDepSec + (4 * 3600)
        var wave0 = runSingleRaptorWave(
            network = network,
            baseDate = baseDate,
            baseDepSec = baseDepSec,
            waveShiftSec = 0,
            dayOffsets = dayOffsets,
            activeServicesByOffset = activeServicesByOffset,
            initialSeeds = initialSeeds,
            destinationTargets = destinationTargets,
            destGeoBound = destGeoBound,
            maxTransfers = maxTransfers,
            transferBufferSec = transferBufferSec,
            maxTransferWaitSec = maxTransferWaitSec,
            allowWalkingTransfers = allowWalkingTransfers,
            busOnly = busOnly,
            preferTrain = preferTrain,
            blockedTransferCityNorm = blockedTransferCityNorm,
            allowedTransferCityNorm = allowedTransferCityNorm,
            round1MaxBoardSec = round1WindowSec,
            isCancelled = isCancelled
        )
        if (isCancelled()) return SearchResult(emptyList())

        var wave0EarliestArrSec = wave0.minOfOrNull {
            Duration.between(baseMidnight, it.arrivalAt).seconds.toInt()
        } ?: INF_SEC

        if (wave0.isEmpty() || wave0EarliestArrSec + 2700 > round1WindowSec) {
            wave0 = runSingleRaptorWave(
                network = network,
                baseDate = baseDate,
                baseDepSec = baseDepSec,
                waveShiftSec = 0,
                dayOffsets = dayOffsets,
                activeServicesByOffset = activeServicesByOffset,
                initialSeeds = initialSeeds,
                destinationTargets = destinationTargets,
                destGeoBound = destGeoBound,
                maxTransfers = maxTransfers,
                transferBufferSec = transferBufferSec,
                maxTransferWaitSec = maxTransferWaitSec,
                allowWalkingTransfers = allowWalkingTransfers,
                busOnly = busOnly,
                preferTrain = preferTrain,
                blockedTransferCityNorm = blockedTransferCityNorm,
                allowedTransferCityNorm = allowedTransferCityNorm,
                isCancelled = isCancelled
            )
            if (isCancelled()) return SearchResult(emptyList())
            wave0EarliestArrSec = wave0.minOfOrNull {
                Duration.between(baseMidnight, it.arrivalAt).seconds.toInt()
            } ?: INF_SEC
        }

        var earliestJourneyDepSec = addWaveResults(wave0)

        val divMaxEndSec = if (wave0EarliestArrSec < INF_SEC) {
            val dur = (wave0EarliestArrSec - baseDepSec).coerceAtLeast(1800)
            wave0EarliestArrSec + maxOf(3600, dur / 2)
        } else null

        val hasDirectInWave0 = wave0.any { it.transfers == 0 }

        // אם כבר יש קווים ישירים בגל 0 - סריקה מהירה מאוד (Round 1 בלבד) לאיתור כל הקווים הישירים הנוספים
        if (hasDirectInWave0) {
            val directDiversityLimit = minOf(maxResults + 2, 10)
            for (directDiv in 0 until directDiversityLimit) {
                if (isCancelled()) return SearchResult(emptyList())
                val directRoutes = rawCandidates
                    .filter { it.transfers == 0 }
                    .mapNotNull { it.legs.firstOrNull()?.routeId }
                if (directRoutes.isEmpty()) break
                if (!excludedFirstLegRoutes.addAll(directRoutes)) break

                val directWave = runSingleRaptorWave(
                    network = network,
                    baseDate = baseDate,
                    baseDepSec = baseDepSec,
                    waveShiftSec = 0,
                    dayOffsets = dayOffsets,
                    activeServicesByOffset = activeServicesByOffset,
                    initialSeeds = initialSeeds,
                    destinationTargets = destinationTargets,
                    destGeoBound = destGeoBound,
                    maxTransfers = 0,
                    transferBufferSec = transferBufferSec,
                    maxTransferWaitSec = maxTransferWaitSec,
                    allowWalkingTransfers = allowWalkingTransfers,
                    busOnly = busOnly,
                    preferTrain = preferTrain,
                    blockedTransferCityNorm = blockedTransferCityNorm,
                    allowedTransferCityNorm = allowedTransferCityNorm,
                    excludedFirstLegRouteIds = excludedFirstLegRoutes,
                    round1MaxBoardSec = if (divMaxEndSec != null) minOf(round1WindowSec, divMaxEndSec) else round1WindowSec,
                    externalMaxEndSec = divMaxEndSec,
                    isCancelled = isCancelled
                )
                if (isCancelled()) return SearchResult(emptyList())
                if (directWave.isEmpty()) break
                val divEarliest = addWaveResults(directWave)
                if (divEarliest < earliestJourneyDepSec) earliestJourneyDepSec = divEarliest

                val directCount = filterAndPruneJourneys(
                    candidates = rawCandidates.filter { it.transfers == 0 },
                    directEndpointsAirDist = directEndpointsAirDist,
                    isArriveBy = false,
                    preferTrain = preferTrain
                ).size
                if (directCount >= maxResults) break
            }
        }

        // גלי גיוון כלליים (רק אם עדיין אין מספיק קווים ישירים או שאין ישירים כלל)
        val currentDirectCount = rawCandidates.count { it.transfers == 0 }
        if (currentDirectCount < maxResults) {
            val divLimit = if (hasDirectInWave0) 1 else 2
            for (divRound in 0 until divLimit) {
                if (isCancelled()) return SearchResult(emptyList())
                val firstRoutes = rawCandidates.mapNotNull { it.legs.firstOrNull()?.routeId }
                if (firstRoutes.isEmpty()) break
                if (!excludedFirstLegRoutes.addAll(firstRoutes)) break

                val divWave = runSingleRaptorWave(
                    network = network,
                    baseDate = baseDate,
                    baseDepSec = baseDepSec,
                    waveShiftSec = 0,
                    dayOffsets = dayOffsets,
                    activeServicesByOffset = activeServicesByOffset,
                    initialSeeds = initialSeeds,
                    destinationTargets = destinationTargets,
                    destGeoBound = destGeoBound,
                    maxTransfers = maxTransfers,
                    transferBufferSec = transferBufferSec,
                    maxTransferWaitSec = maxTransferWaitSec,
                    allowWalkingTransfers = allowWalkingTransfers,
                    busOnly = busOnly,
                    preferTrain = preferTrain,
                    blockedTransferCityNorm = blockedTransferCityNorm,
                    allowedTransferCityNorm = allowedTransferCityNorm,
                    excludedFirstLegRouteIds = excludedFirstLegRoutes,
                    round1MaxBoardSec = if (divMaxEndSec != null) minOf(round1WindowSec, divMaxEndSec) else null,
                    externalMaxEndSec = divMaxEndSec,
                    isCancelled = isCancelled
                )
                if (isCancelled()) return SearchResult(emptyList())
                if (divWave.isEmpty()) break
                val divEarliest = addWaveResults(divWave)
                if (divEarliest < earliestJourneyDepSec) earliestJourneyDepSec = divEarliest
            }
        }

        var waveShiftSec = if (earliestJourneyDepSec < Int.MAX_VALUE) {
            (earliestJourneyDepSec - baseDepSec + 60).coerceAtLeast(60)
        } else 0

        val maxEndAbsoluteSec = baseDepSec + (MAX_JOURNEY_MINUTES * 60L).toInt()
        val maxTimeWaves = if (maxResults > 1) minOf(maxResults + 2, 10) else 0
        for (wave in 0 until maxTimeWaves) {
            if (isCancelled()) return SearchResult(emptyList())
            if (waveShiftSec <= 0) break
            val quickPruned = filterAndPruneJourneys(
                candidates = rawCandidates,
                directEndpointsAirDist = directEndpointsAirDist,
                isArriveBy = false,
                preferTrain = preferTrain,
                walkOnlyCandidate = walkOnlyCandidate,
                maxResults = maxResults
            )
            if (quickPruned.size >= maxResults + 1) break

            val waveBoardWindowSec = baseDepSec + waveShiftSec + (4 * 3600)
            var waveJourneys = runSingleRaptorWave(
                network = network,
                baseDate = baseDate,
                baseDepSec = baseDepSec,
                waveShiftSec = waveShiftSec,
                dayOffsets = dayOffsets,
                activeServicesByOffset = activeServicesByOffset,
                initialSeeds = initialSeeds,
                destinationTargets = destinationTargets,
                destGeoBound = destGeoBound,
                maxTransfers = maxTransfers,
                transferBufferSec = transferBufferSec,
                maxTransferWaitSec = maxTransferWaitSec,
                allowWalkingTransfers = allowWalkingTransfers,
                busOnly = busOnly,
                preferTrain = preferTrain,
                blockedTransferCityNorm = blockedTransferCityNorm,
                allowedTransferCityNorm = allowedTransferCityNorm,
                round1MaxBoardSec = waveBoardWindowSec,
                isCancelled = isCancelled
            )
            if (isCancelled()) return SearchResult(emptyList())

            if (waveJourneys.isEmpty() && waveBoardWindowSec < maxEndAbsoluteSec) {
                waveJourneys = runSingleRaptorWave(
                    network = network,
                    baseDate = baseDate,
                    baseDepSec = baseDepSec,
                    waveShiftSec = waveShiftSec,
                    dayOffsets = dayOffsets,
                    activeServicesByOffset = activeServicesByOffset,
                    initialSeeds = initialSeeds,
                    destinationTargets = destinationTargets,
                    destGeoBound = destGeoBound,
                    maxTransfers = maxTransfers,
                    transferBufferSec = transferBufferSec,
                    maxTransferWaitSec = maxTransferWaitSec,
                    allowWalkingTransfers = allowWalkingTransfers,
                    busOnly = busOnly,
                    preferTrain = preferTrain,
                    blockedTransferCityNorm = blockedTransferCityNorm,
                    allowedTransferCityNorm = allowedTransferCityNorm,
                    isCancelled = isCancelled
                )
                if (isCancelled()) return SearchResult(emptyList())
            }

            if (waveJourneys.isEmpty()) break
            val minDepInWave = addWaveResults(waveJourneys)
            if (minDepInWave == Int.MAX_VALUE) break

            val nextShift = (minDepInWave - baseDepSec) + 60
            if (nextShift <= waveShiftSec) break
            waveShiftSec = nextShift
        }

        if (isCancelled()) return SearchResult(emptyList())

        val prunedTransit = filterAndPruneJourneys(
            candidates = rawCandidates,
            directEndpointsAirDist = directEndpointsAirDist,
            isArriveBy = false,
            preferTrain = preferTrain,
            walkOnlyCandidate = walkOnlyCandidate,
            maxResults = maxResults
        )

        val candidatesWithWalkOnly = if (walkOnlyCandidate != null) {
            prunedTransit + walkOnlyCandidate
        } else {
            prunedTransit
        }

        val refinedCandidates = refineJourneysWithGraphHopper(
            journeys = candidatesWithWalkOnly,
            minTransferMinutes = minTransferMinutes,
            maxTransferWaitSec = maxTransferWaitSec,
            maxResults = maxResults,
            routeSortPreference = routeSortPreference,
            preferTrain = preferTrain,
            isArriveBy = false,
            minDepartureTime = requestedDepartureTime.withSecond(0).withNano(0),
            maxArrivalTime = null,
            isCancelled = isCancelled
        )
        if (isCancelled()) return SearchResult(emptyList())

        val finalRanked = rankJourneysByPreference(
            journeys = refinedCandidates,
            preference = routeSortPreference,
            preferTrain = preferTrain,
            isArriveBy = false,
            maxResults = maxResults
        )

        return if (finalRanked.isEmpty()) {
            val message = when {
                busOnly -> appContext.getString(R.string.route_error_no_bus_only_route)
                maxTransferWaitSec != null -> appContext.getString(R.string.route_error_max_transfer_wait_exceeded)
                maxTransfers == 0 -> appContext.getString(R.string.route_error_no_direct_routes)
                !allowWalkingTransfers -> appContext.resources.getQuantityString(
                    R.plurals.route_error_no_route_no_walking_transfers,
                    maxTransfers,
                    maxTransfers
                )
                else -> appContext.resources.getQuantityString(
                    R.plurals.route_error_no_route_at_time,
                    maxTransfers,
                    maxTransfers
                )
            }
            SearchResult(emptyList(), message)
        } else {
            SearchResult(finalRanked)
        }
    }

    private fun searchArriveBy(
        network: TransitNetwork,
        targetArrivalTime: LocalDateTime,
        initialWalks: Map<Int, InitialWalk?>,
        destinationTargets: Map<Int, FinalWalk?>,
        maxTransfers: Int,
        minTransferMinutes: Long,
        transferBufferSec: Int,
        maxTransferWaitSec: Int?,
        allowWalkingTransfers: Boolean,
        maxResults: Int,
        transitModePreference: TransitModePreference,
        routeSortPreference: RouteSortPreference,
        blockedTransferCityNorm: String = "",
        allowedTransferCityNorm: String = "",
        dedupeByTrip: Boolean = false,
        directEndpointsAirDist: Double? = null,
        walkOnlyCandidate: Journey? = null,
        isCancelled: () -> Boolean = { false }
    ): SearchResult {
        val busOnly = transitModePreference == TransitModePreference.BUS_ONLY
        val preferTrain = transitModePreference == TransitModePreference.PREFER_TRAIN

        val baseDate = targetArrivalTime.toLocalDate()
        val baseMidnight = baseDate.atStartOfDay()
        val targetArrSec = targetArrivalTime.toLocalTime().toSecondOfDay()
        val now = nowIsrael().withSecond(0).withNano(0)
        val minAllowedDepSec = if (targetArrivalTime.isAfter(now)) {
            Duration.between(baseMidnight, now).seconds.toInt()
        } else null

        val dayOffsets = intArrayOf(-1, 0, 1)
        val activeServicesByOffset = Array(dayOffsets.size) { i ->
            network.getActiveServicesFor(baseDate.plusDays(dayOffsets[i].toLong()))
        }
        val origGeoBound = computeGeoTargetBound(network, initialWalks.keys)

        val rawCandidates = ArrayList<Journey>(maxResults * 3)
        val seenKeys = HashSet<String>()
        val excludedLastLegRoutes = HashSet<String>()

        fun addArriveByWaveResults(journeys: List<Journey>): Pair<Int, Int> {
            var latestArrSec = Int.MIN_VALUE
            var added = 0
            for (journey in journeys) {
                if (minAllowedDepSec != null) {
                    val depSec = Duration.between(baseMidnight, journey.departureAt).seconds.toInt()
                    if (depSec < minAllowedDepSec) continue
                }
                val arrSec = Duration.between(baseMidnight, journey.arrivalAt).seconds.toInt()
                if (arrSec > latestArrSec) latestArrSec = arrSec
                val key = if (dedupeByTrip) {
                    journey.legs.joinToString("|") { "${it.tripId}@${it.departureAt}" }
                } else {
                    journeyKey(journey)
                }
                if (seenKeys.add(key)) {
                    rawCandidates.add(journey)
                    added++
                }
            }
            return latestArrSec to added
        }

        // גל 0 ב-ARRIVE_BY
        val wave0WindowFloor = targetArrSec - (4 * 3600)
        var wave0 = runSingleArriveByWave(
            network = network,
            baseDate = baseDate,
            targetArrSec = targetArrSec,
            waveShiftSec = 0,
            minAllowedDepSec = minAllowedDepSec,
            dayOffsets = dayOffsets,
            activeServicesByOffset = activeServicesByOffset,
            initialWalks = initialWalks,
            destinationTargets = destinationTargets,
            origGeoBound = origGeoBound,
            maxTransfers = maxTransfers,
            transferBufferSec = transferBufferSec,
            maxTransferWaitSec = maxTransferWaitSec,
            allowWalkingTransfers = allowWalkingTransfers,
            busOnly = busOnly,
            preferTrain = preferTrain,
            blockedTransferCityNorm = blockedTransferCityNorm,
            allowedTransferCityNorm = allowedTransferCityNorm,
            round1MinAlightSec = wave0WindowFloor,
            isCancelled = isCancelled
        )
        if (isCancelled()) return SearchResult(emptyList())

        val latestWave0DepSec = wave0.maxOfOrNull {
            Duration.between(baseMidnight, it.departureAt).seconds.toInt()
        } ?: NEG_INF_SEC
        if (wave0.isEmpty() || latestWave0DepSec - 2700 < wave0WindowFloor) {
            wave0 = runSingleArriveByWave(
                network = network,
                baseDate = baseDate,
                targetArrSec = targetArrSec,
                waveShiftSec = 0,
                minAllowedDepSec = minAllowedDepSec,
                dayOffsets = dayOffsets,
                activeServicesByOffset = activeServicesByOffset,
                initialWalks = initialWalks,
                destinationTargets = destinationTargets,
                origGeoBound = origGeoBound,
                maxTransfers = maxTransfers,
                transferBufferSec = transferBufferSec,
                maxTransferWaitSec = maxTransferWaitSec,
                allowWalkingTransfers = allowWalkingTransfers,
                busOnly = busOnly,
                preferTrain = preferTrain,
                blockedTransferCityNorm = blockedTransferCityNorm,
                allowedTransferCityNorm = allowedTransferCityNorm,
                isCancelled = isCancelled
            )
            if (isCancelled()) return SearchResult(emptyList())
        }

        val (wave0LatestArr, _) = addArriveByWaveResults(wave0)

        // גלי גיוון גם ב-ARRIVE_BY כדי שקו תדיר יחיד לא יחסום חלופות אחרות
        if (maxResults > 1 && wave0.isNotEmpty()) {
            val hasDirect0 = wave0.any { it.transfers == 0 }
            val divCountLimit = if (hasDirect0) minOf(maxResults, 5) else 2
            for (divIdx in 0 until divCountLimit) {
                if (isCancelled()) return SearchResult(emptyList())
                val lastRoutes = rawCandidates.mapNotNull { it.legs.lastOrNull()?.routeId }
                if (lastRoutes.isEmpty() || !excludedLastLegRoutes.addAll(lastRoutes)) break

                val divWave = runSingleArriveByWave(
                    network = network,
                    baseDate = baseDate,
                    targetArrSec = targetArrSec,
                    waveShiftSec = 0,
                    minAllowedDepSec = minAllowedDepSec,
                    dayOffsets = dayOffsets,
                    activeServicesByOffset = activeServicesByOffset,
                    initialWalks = initialWalks,
                    destinationTargets = destinationTargets,
                    origGeoBound = origGeoBound,
                    maxTransfers = if (hasDirect0 && divIdx < 3) 0 else maxTransfers,
                    transferBufferSec = transferBufferSec,
                    maxTransferWaitSec = maxTransferWaitSec,
                    allowWalkingTransfers = allowWalkingTransfers,
                    busOnly = busOnly,
                    preferTrain = preferTrain,
                    blockedTransferCityNorm = blockedTransferCityNorm,
                    allowedTransferCityNorm = allowedTransferCityNorm,
                    excludedLastLegRouteIds = excludedLastLegRoutes,
                    round1MinAlightSec = wave0WindowFloor,
                    isCancelled = isCancelled
                )
                if (isCancelled()) return SearchResult(emptyList())
                if (divWave.isEmpty()) break
                addArriveByWaveResults(divWave)
            }
        }

        var waveShiftSec = if (wave0LatestArr > Int.MIN_VALUE) {
            (targetArrSec - wave0LatestArr + 60).coerceAtLeast(60)
        } else 0
        val maxWaves = if (maxResults > 1) minOf(maxResults + 2, 10) else 0

        for (wave in 1 until maxWaves) {
            if (isCancelled()) return SearchResult(emptyList())
            if (waveShiftSec <= 0) break
            val quickPruned = filterAndPruneJourneys(
                candidates = rawCandidates,
                directEndpointsAirDist = directEndpointsAirDist,
                isArriveBy = true,
                preferTrain = preferTrain,
                walkOnlyCandidate = walkOnlyCandidate,
                maxResults = maxResults
            )
            if (quickPruned.size >= maxResults + 1) break

            val effectiveTarget = targetArrSec - waveShiftSec
            if (minAllowedDepSec != null && effectiveTarget < minAllowedDepSec) break

            val round1WindowFloor = effectiveTarget - (4 * 3600)
            var waveJourneys = runSingleArriveByWave(
                network = network,
                baseDate = baseDate,
                targetArrSec = targetArrSec,
                waveShiftSec = waveShiftSec,
                minAllowedDepSec = minAllowedDepSec,
                dayOffsets = dayOffsets,
                activeServicesByOffset = activeServicesByOffset,
                initialWalks = initialWalks,
                destinationTargets = destinationTargets,
                origGeoBound = origGeoBound,
                maxTransfers = maxTransfers,
                transferBufferSec = transferBufferSec,
                maxTransferWaitSec = maxTransferWaitSec,
                allowWalkingTransfers = allowWalkingTransfers,
                busOnly = busOnly,
                preferTrain = preferTrain,
                blockedTransferCityNorm = blockedTransferCityNorm,
                allowedTransferCityNorm = allowedTransferCityNorm,
                round1MinAlightSec = round1WindowFloor,
                isCancelled = isCancelled
            )
            if (isCancelled()) return SearchResult(emptyList())

            if (waveJourneys.isEmpty() && round1WindowFloor > effectiveTarget - (MAX_JOURNEY_MINUTES * 60L).toInt()) {
                waveJourneys = runSingleArriveByWave(
                    network = network,
                    baseDate = baseDate,
                    targetArrSec = targetArrSec,
                    waveShiftSec = waveShiftSec,
                    minAllowedDepSec = minAllowedDepSec,
                    dayOffsets = dayOffsets,
                    activeServicesByOffset = activeServicesByOffset,
                    initialWalks = initialWalks,
                    destinationTargets = destinationTargets,
                    origGeoBound = origGeoBound,
                    maxTransfers = maxTransfers,
                    transferBufferSec = transferBufferSec,
                    maxTransferWaitSec = maxTransferWaitSec,
                    allowWalkingTransfers = allowWalkingTransfers,
                    busOnly = busOnly,
                    preferTrain = preferTrain,
                    blockedTransferCityNorm = blockedTransferCityNorm,
                    allowedTransferCityNorm = allowedTransferCityNorm,
                    isCancelled = isCancelled
                )
                if (isCancelled()) return SearchResult(emptyList())
            }

            if (waveJourneys.isEmpty()) break

            val (latestLastLegArrSec, addedThisWave) = addArriveByWaveResults(waveJourneys)
            if (latestLastLegArrSec == Int.MIN_VALUE) break
            val nextShift = (targetArrSec - latestLastLegArrSec) + 60
            if (nextShift <= waveShiftSec || addedThisWave == 0) break
            waveShiftSec = nextShift
        }

        if (isCancelled()) return SearchResult(emptyList())

        val prunedTransit = filterAndPruneJourneys(
            candidates = rawCandidates,
            directEndpointsAirDist = directEndpointsAirDist,
            isArriveBy = true,
            preferTrain = preferTrain,
            walkOnlyCandidate = walkOnlyCandidate,
            maxResults = maxResults
        )

        val candidatesWithWalkOnly = if (walkOnlyCandidate != null) {
            prunedTransit + walkOnlyCandidate
        } else {
            prunedTransit
        }

        if (candidatesWithWalkOnly.isNotEmpty()) {
            val refined = refineJourneysWithGraphHopper(
                journeys = candidatesWithWalkOnly,
                minTransferMinutes = minTransferMinutes,
                maxTransferWaitSec = maxTransferWaitSec,
                maxResults = maxResults,
                routeSortPreference = routeSortPreference,
                preferTrain = preferTrain,
                isArriveBy = true,
                minDepartureTime = if (minAllowedDepSec != null) now else null,
                maxArrivalTime = targetArrivalTime.withSecond(0).withNano(0),
                isCancelled = isCancelled
            )
            if (isCancelled()) return SearchResult(emptyList())
            if (refined.isNotEmpty()) {
                val ranked = rankJourneysByPreference(
                    journeys = refined,
                    preference = routeSortPreference,
                    preferTrain = preferTrain,
                    isArriveBy = true,
                    maxResults = maxResults
                )
                return SearchResult(ranked)
            }
        }

        val fallbackStart = maxOf(nowIsrael(), targetArrivalTime.minusHours(3))
        val fallbackDate = fallbackStart.toLocalDate()
        val fallbackDepSec = fallbackStart.toLocalTime().toSecondOfDay()
        val fallbackSeeds = HashMap<Int, Pair<Int, InitialWalk?>>(initialWalks.size * 2)
        for ((stopIdx, walk) in initialWalks) {
            val readySec = fallbackDepSec + ((walk?.walkMinutes ?: 0L) * 60L).toInt()
            fallbackSeeds[stopIdx] = readySec to walk
        }

        val fallbackResult = runMultiWaveRaptor(
            network = network,
            baseDate = fallbackDate,
            baseDepSec = fallbackDepSec,
            requestedDepartureTime = fallbackStart,
            initialSeeds = fallbackSeeds,
            destinationTargets = destinationTargets,
            maxTransfers = maxTransfers,
            minTransferMinutes = minTransferMinutes,
            transferBufferSec = transferBufferSec,
            maxTransferWaitSec = maxTransferWaitSec,
            allowWalkingTransfers = allowWalkingTransfers,
            maxResults = 1,
            transitModePreference = transitModePreference,
            routeSortPreference = RouteSortPreference.EARLIEST_ARRIVAL,
            blockedTransferCityNorm = blockedTransferCityNorm,
            allowedTransferCityNorm = allowedTransferCityNorm,
            dedupeByTrip = dedupeByTrip,
            directEndpointsAirDist = directEndpointsAirDist,
            walkOnlyCandidate = null,
            isCancelled = isCancelled
        )

        return if (fallbackResult.journeys.isNotEmpty()) {
            SearchResult(
                journeys = fallbackResult.journeys.take(1),
                arrivalDeadlineMissed = true
            )
        } else {
            fallbackResult
        }
    }

    /**
     * עידון מסלולי ההליכה בעזרת GraphHopper רק על המועמדים המובילים, תוך שמירה על אילוצי הזמן.
     */
    private fun refineJourneysWithGraphHopper(
        journeys: List<Journey>,
        minTransferMinutes: Long,
        maxTransferWaitSec: Int?,
        maxResults: Int = journeys.size,
        routeSortPreference: RouteSortPreference = RouteSortPreference.DEFAULT,
        preferTrain: Boolean = false,
        isArriveBy: Boolean = false,
        minDepartureTime: LocalDateTime? = null,
        maxArrivalTime: LocalDateTime? = null,
        isCancelled: () -> Boolean = { false }
    ): List<Journey> {
        val router = walkingRouter ?: return journeys
        if (!router.isAvailable() || journeys.isEmpty()) return journeys

        val ordered = if (journeys.size > maxResults + 2) {
            rankJourneysByPreference(
                journeys = journeys,
                preference = routeSortPreference,
                preferTrain = preferTrain,
                isArriveBy = isArriveBy,
                maxResults = journeys.size
            )
        } else {
            journeys
        }

        val stopRefineGoal = maxResults + 2
        val walkCache = HashMap<String, Pair<Double, Long>?>()
        val result = ArrayList<Journey>(minOf(ordered.size, stopRefineGoal))
        val rejectedTimeShiftFallbacks = ArrayList<Journey>(2)

        fun lookupRealWalk(
            cacheKey: String,
            fLat: Double?,
            fLon: Double?,
            tLat: Double?,
            tLon: Double?,
            estimatedMeters: Double
        ): Pair<Double, Long>? {
            if (fLat == null || fLon == null || tLat == null || tLon == null) return null
            if (estimatedMeters in 0.0..MIN_GH_REFINE_DISTANCE_METERS) return null
            return walkCache.getOrPut(cacheKey) {
                val res = router.findRoute(fLat, fLon, tLat, tLon)
                if (res is WalkingRouteResult.Success) {
                    val mins = ceil(res.route.estimatedSeconds / 60.0).toLong().coerceAtLeast(1L)
                    res.route.distanceMeters to mins
                } else null
            }
        }

        for (idx in ordered.indices) {
            if (isCancelled()) return emptyList()
            if (result.size >= stopRefineGoal) break

            val journey = ordered[idx]
            var updatedInitial = journey.initialWalk
            var updatedFinal = journey.finalWalk
            val updatedTransfers = LinkedHashMap<Int, TransferWalk>(journey.transferWalks.size)
            var valid = true

            if (updatedInitial != null) {
                val realInit = lookupRealWalk(
                    "init:${updatedInitial.fromLat},${updatedInitial.fromLon}>${updatedInitial.toStopId}",
                    updatedInitial.fromLat,
                    updatedInitial.fromLon,
                    updatedInitial.toLat,
                    updatedInitial.toLon,
                    updatedInitial.distanceMeters
                )
                if (realInit != null) {
                    updatedInitial = updatedInitial.copy(
                        distanceMeters = realInit.first,
                        walkMinutes = realInit.second
                    )
                }
            }

            for ((trIdx, tw) in journey.transferWalks) {
                val real = lookupRealWalk(
                    "tr:${tw.fromStopId}>${tw.toStopId}",
                    tw.fromLat,
                    tw.fromLon,
                    tw.toLat,
                    tw.toLon,
                    tw.distanceMeters
                )
                val finalDist = real?.first ?: tw.distanceMeters
                val finalMins = real?.second ?: tw.walkMinutes

                if (trIdx < journey.legs.lastIndex) {
                    val legA = journey.legs[trIdx]
                    val legB = journey.legs[trIdx + 1]
                    val gapMinutes = Duration.between(legA.arrivalAt, legB.departureAt).toMinutes()
                    if (finalMins + minTransferMinutes > gapMinutes) {
                        valid = false
                        break
                    }
                    val waitAfterWalkSec = (gapMinutes - finalMins).coerceAtLeast(0L) * 60L
                    if (maxTransferWaitSec != null && waitAfterWalkSec > maxTransferWaitSec) {
                        valid = false
                        break
                    }
                }
                updatedTransfers[trIdx] = tw.copy(distanceMeters = finalDist, walkMinutes = finalMins)
            }

            if (!valid) continue

            if (updatedFinal != null) {
                val realFinal = lookupRealWalk(
                    "fin:${updatedFinal.fromStopId}>${updatedFinal.toLat},${updatedFinal.toLon}",
                    updatedFinal.fromLat,
                    updatedFinal.fromLon,
                    updatedFinal.toLat,
                    updatedFinal.toLon,
                    updatedFinal.distanceMeters
                )
                if (realFinal != null) {
                    updatedFinal = updatedFinal.copy(
                        distanceMeters = realFinal.first,
                        walkMinutes = realFinal.second
                    )
                }
            }

            val refinedJourney = if (journey.legs.isEmpty()) {
                val walkMins = updatedInitial?.walkMinutes ?: journey.durationMinutes
                val newDep = if (isArriveBy && maxArrivalTime != null) {
                    maxArrivalTime.minusMinutes(walkMins)
                } else {
                    journey.departureAt
                }
                val newArr = newDep.plusMinutes(walkMins)
                journey.copy(
                    departureAt = newDep,
                    arrivalAt = newArr,
                    durationMinutes = walkMins,
                    initialWalk = updatedInitial
                )
            } else {
                val firstLeg = journey.legs.first()
                val lastLeg = journey.legs.last()
                val newDep = if (updatedInitial != null) {
                    firstLeg.departureAt.minusMinutes(updatedInitial.walkMinutes)
                } else {
                    firstLeg.departureAt
                }
                val newArr = if (updatedFinal != null) {
                    lastLeg.arrivalAt.plusMinutes(updatedFinal.walkMinutes)
                } else {
                    lastLeg.arrivalAt
                }
                val newDuration = Duration.between(newDep, newArr).toMinutes().coerceAtLeast(1L)
                journey.copy(
                    departureAt = newDep,
                    arrivalAt = newArr,
                    durationMinutes = newDuration,
                    initialWalk = updatedInitial,
                    finalWalk = updatedFinal,
                    transferWalks = if (updatedTransfers.isEmpty()) journey.transferWalks else updatedTransfers
                )
            }

            val depFloor = minDepartureTime
            val arrCeil = maxArrivalTime
            val violatesMinDep = depFloor != null &&
                refinedJourney.departureAt.withSecond(0).withNano(0).isBefore(depFloor)
            val violatesMaxArr = arrCeil != null &&
                refinedJourney.arrivalAt.withSecond(0).withNano(0).isAfter(arrCeil)

            if (violatesMinDep || violatesMaxArr) {
                if (rejectedTimeShiftFallbacks.size < 2 && !violatesMinDep) {
                    rejectedTimeShiftFallbacks.add(refinedJourney)
                }
                continue
            }

            result.add(refinedJourney)
        }

        return if (result.isEmpty() && rejectedTimeShiftFallbacks.isNotEmpty() && !isArriveBy) {
            rejectedTimeShiftFallbacks
        } else {
            result
        }
    }

    /**
     * שכבת סינון ובקרת איכות:
     * 1. מניעת חזרה לאותו קו/אזור ומניעת ירידה מוקדמת + הליכה באותה נסיעה.
     * 2. כשהליכה ישירה קצרה זמינה - דיכוי מסלולים מורכבים או קווים עם הליכה ארוכה מההליכה הישירה.
     * 3. שמירה על העדפת רכבת (`preferTrain`) והסרת מסלולים נשלטים ברמת הדקה.
     * 4. כשיש קווים ישירים רבים - מניעת הידחקות ע"י מסלולים מורכבים מיותרים.
     */
    private fun filterAndPruneJourneys(
        candidates: List<Journey>,
        directEndpointsAirDist: Double?,
        isArriveBy: Boolean,
        preferTrain: Boolean = false,
        walkOnlyCandidate: Journey? = null,
        maxResults: Int = 5
    ): List<Journey> {
        if (candidates.isEmpty()) return emptyList()

        val saneJourneys = candidates.filter { journey ->
            if (journey.legs.size <= 1) return@filter true
            val routeIds = journey.legs.map { it.routeId }
            if (routeIds.distinct().size < routeIds.size) return@filter false

            val nonBlankLineKeys = journey.legs
                .filter { it.lineNumber.isNotBlank() }
                .map { "${it.lineNumber}|${it.agencyName}" }
            if (nonBlankLineKeys.distinct().size < nonBlankLineKeys.size) return@filter false

            val originLat = journey.legs.first().fromLat
            val originLon = journey.legs.first().fromLon
            for (i in 1 until journey.legs.size) {
                val distBackFrom = calculateDistanceMeters(
                    originLat, originLon,
                    journey.legs[i].fromLat, journey.legs[i].fromLon
                )
                if (distBackFrom != null && distBackFrom < 80.0) return@filter false

                val distBackTo = calculateDistanceMeters(
                    originLat, originLon,
                    journey.legs[i].toLat, journey.legs[i].toLon
                )
                if (distBackTo != null && distBackTo < 80.0) return@filter false
            }
            true
        }

        val working = saneJourneys.ifEmpty { candidates }

        // ביטול ירידה מוקדמת + הליכה באותה נסיעה
        val groupedByTripSeq = working.groupBy { j ->
            j.legs.joinToString("|") { "${it.tripId}@${it.departureAt}" }
        }
        val withoutEarlyWalkDuplicates = ArrayList<Journey>(working.size)
        for ((_, group) in groupedByTripSeq) {
            if (group.size == 1) {
                withoutEarlyWalkDuplicates.add(group.first())
            } else {
                val bestOfTrip = group.minWith(
                    compareBy<Journey>(
                        { if (it.finalWalk == null) 0 else 1 },
                        { it.durationMinutes },
                        { it.finalWalk?.distanceMeters ?: 0.0 },
                        { if (it.initialWalk == null) 0 else 1 },
                        { it.initialWalk?.distanceMeters ?: 0.0 }
                    )
                )
                withoutEarlyWalkDuplicates.add(bestOfTrip)
            }
        }

        val directRouteTuples = withoutEarlyWalkDuplicates
            .filter { it.legs.isNotEmpty() && it.finalWalk == null }
            .groupBy { j -> j.legs.joinToString("|") { "${it.routeId}@${it.legsDepKey()}" } }

        val withoutSameLineEarlyAlight = withoutEarlyWalkDuplicates.filter { j ->
            if (j.legs.isEmpty() || j.finalWalk == null) return@filter true
            val tupleKey = j.legs.joinToString("|") { "${it.routeId}@${it.legsDepKey()}" }
            val directMatches = directRouteTuples[tupleKey] ?: return@filter true
            directMatches.none { direct ->
                !direct.arrivalAt.isAfter(j.arrivalAt.plusMinutes(4))
            }
        }

        val pool = withoutSameLineEarlyAlight.ifEmpty { withoutEarlyWalkDuplicates }
        val minDuration = pool.minOf { it.durationMinutes }
        val directWalkMinutes = walkOnlyCandidate?.durationMinutes
            ?: directEndpointsAirDist
                ?.takeIf { it <= 3500.0 }
                ?.let { estimateWalkingMinutes(it * WALK_URBAN_DETOUR_FACTOR) }

        val directPool = pool.filter { it.legs.isNotEmpty() && it.transfers == 0 }
        val bestDirectArr = directPool.minOfOrNull { it.arrivalAt }
        val bestDirectDep = directPool.maxOfOrNull { it.departureAt }

        val filtered = pool.filter { j ->
            if (j.legs.isEmpty()) return@filter true

            // כשקיימת הליכה ישירה קצרה (<= 15 דק'): חסום מסלולים עם החלפות ומסלולים עם יותר הליכה מההליכה הישירה
            if (walkOnlyCandidate != null) {
                if (j.transfers >= 1) return@filter false
                val jWalk = totalWalkMinutesOf(j)
                if (jWalk >= walkOnlyCandidate.durationMinutes) return@filter false
            }

            val maxAllowedForMulti = maxOf(minDuration * 2 + 14, minDuration + 35)
            val maxAllowedForDirect = maxOf(minDuration * 3 + 20, minDuration + 50)

            val hasMuchBetterAlternative = pool.any { other ->
                other !== j && other.legs.isNotEmpty() && other.transfers <= j.transfers && other.durationMinutes <= minDuration + 10
            }

            if (j.transfers >= 1 && j.durationMinutes > maxAllowedForMulti && hasMuchBetterAlternative) {
                return@filter false
            }
            if (j.transfers == 0 && j.durationMinutes > maxAllowedForDirect && hasMuchBetterAlternative) {
                return@filter false
            }

            if (directWalkMinutes != null && pool.size > 1) {
                if (j.transfers >= 1 && j.durationMinutes > directWalkMinutes + 8) {
                    return@filter false
                }
                if (j.transfers == 0 && j.durationMinutes > directWalkMinutes * 1.8 + 10 &&
                    pool.any { it !== j && it.durationMinutes < j.durationMinutes - 10 }
                ) {
                    return@filter false
                }
            }

            if (j.transfers >= 1 && directEndpointsAirDist != null && directEndpointsAirDist > 500.0) {
                val legDistSum = j.legs.sumOf { leg ->
                    calculateDistanceMeters(leg.fromLat, leg.fromLon, leg.toLat, leg.toLon) ?: 0.0
                }
                if (legDistSum > directEndpointsAirDist * 3.2 + 2500.0 &&
                    pool.any { it.transfers < j.transfers || it.durationMinutes < j.durationMinutes }
                ) {
                    return@filter false
                }
            }

            // אם יש כבר קווים ישירים טובים בכמות מספקת - מונע הצגה של מסלולים מורכבים אלא אם הם מקדימים משמעותית (>= 10 דק')
            if (j.transfers >= 1 && directPool.size >= minOf(maxResults, 4)) {
                val savesSignificantTime = if (isArriveBy) {
                    bestDirectDep != null && j.departureAt.isAfter(bestDirectDep.plusMinutes(10))
                } else {
                    bestDirectArr != null && j.arrivalAt.isBefore(bestDirectArr.minusMinutes(10))
                }
                if (!savesSignificantTime) {
                    return@filter false
                }
            }

            val jDepMin = j.departureAt.withSecond(0).withNano(0)
            val jArrMin = j.arrivalAt.withSecond(0).withNano(0)
            val jWalkMins = totalWalkMinutesOf(j)
            val jUsesRail = j.legs.any { it.isRail }

            val strictlyDominated = pool.any { better ->
                if (better === j || better.legs.isEmpty()) return@any false
                if (better.transfers > j.transfers) return@any false

                val betterUsesRail = better.legs.any { it.isRail }
                if (preferTrain && jUsesRail && !betterUsesRail) {
                    val timeAdvantage = if (isArriveBy) {
                        Duration.between(jDepMin, better.departureAt.withSecond(0).withNano(0)).toMinutes()
                    } else {
                        Duration.between(better.arrivalAt.withSecond(0).withNano(0), jArrMin).toMinutes()
                    }
                    if (timeAdvantage < 15L) return@any false
                }

                val bDepMin = better.departureAt.withSecond(0).withNano(0)
                val bArrMin = better.arrivalAt.withSecond(0).withNano(0)
                val bWalkMins = totalWalkMinutesOf(better)

                !bDepMin.isBefore(jDepMin) &&
                    !bArrMin.isAfter(jArrMin) &&
                    bWalkMins <= jWalkMins + 1L &&
                    (bArrMin.isBefore(jArrMin) ||
                        bDepMin.isAfter(jDepMin) ||
                        better.transfers < j.transfers ||
                        bWalkMins < jWalkMins)
            }
            if (strictlyDominated) {
                return@filter false
            }

            true
        }

        return filtered.ifEmpty {
            if (isArriveBy) pool.sortedByDescending { it.departureAt }.take(1)
            else pool.sortedBy { it.arrivalAt }.take(1)
        }
    }

    private fun RouteLeg.legsDepKey(): String = "${fromStopId}@${departureAt}"

    private fun totalWalkMinutesOf(journey: Journey): Long {
        val initW = journey.initialWalk?.walkMinutes ?: 0L
        val finW = journey.finalWalk?.walkMinutes ?: 0L
        val trW = journey.transferWalks.values.sumOf { it.walkMinutes }
        return initW + finW + trW
    }

    private fun rankJourneysByPreference(
        journeys: List<Journey>,
        preference: RouteSortPreference,
        preferTrain: Boolean,
        isArriveBy: Boolean,
        maxResults: Int
    ): List<Journey> {
        if (journeys.size <= 1) return journeys.take(maxResults)

        val minDuration = journeys.minOf { it.durationMinutes }
        val maxWindowDelayMins = minOf(45L, maxOf(22L, (minDuration * 45L) / 100L))

        val earliestArrival = journeys.minOf { it.arrivalAt }
        val earliestDeparture = journeys.minOf { it.departureAt }
        val latestDeparture = journeys.maxOf { it.departureAt }
        val latestArrival = journeys.maxOf { it.arrivalAt }

        fun isInRelevanceWindow(j: Journey): Boolean {
            return if (isArriveBy) {
                Duration.between(j.departureAt, latestDeparture).toMinutes() <= maxWindowDelayMins
            } else {
                Duration.between(earliestArrival, j.arrivalAt).toMinutes() <= maxWindowDelayMins
            }
        }

        fun sortKey(j: Journey): Double {
            val walkMins = totalWalkMinutesOf(j)
            val excessWalk = if (j.legs.isEmpty()) 0L else (walkMins - 6L).coerceAtLeast(0L)
            val usesRail = j.legs.any { it.isRail }
            val railBonus = if (preferTrain && usesRail) 10.0 else 0.0
            val walkOnlyPenalty = if (j.legs.isEmpty() && j.durationMinutes > 12L) 4.0 else 0.0

            return when (preference) {
                RouteSortPreference.EARLIEST_ARRIVAL -> {
                    if (isArriveBy) {
                        val depGap = Duration.between(j.departureAt, latestDeparture).toMinutes().toDouble()
                        depGap + (j.transfers * 1.5) - (if (preferTrain && usesRail) 5.0 else 0.0) + walkOnlyPenalty
                    } else {
                        val arrGap = Duration.between(earliestArrival, j.arrivalAt).toMinutes().toDouble()
                        arrGap + (j.transfers * 1.5) - (if (preferTrain && usesRail) 6.0 else 0.0) + walkOnlyPenalty
                    }
                }
                RouteSortPreference.FASTEST -> {
                    val waitPenalty = if (isArriveBy) {
                        Duration.between(j.arrivalAt, latestArrival).toMinutes().coerceAtLeast(0L) * 0.35
                    } else {
                        Duration.between(earliestDeparture, j.departureAt).toMinutes().coerceAtLeast(0L) * 0.35
                    }
                    j.durationMinutes.toDouble() +
                        waitPenalty +
                        (j.transfers * 6.0) +
                        (excessWalk * 0.7) -
                        railBonus +
                        walkOnlyPenalty
                }
                RouteSortPreference.DIRECT -> {
                    val timeGap = if (isArriveBy) {
                        Duration.between(j.departureAt, latestDeparture).toMinutes().toDouble()
                    } else {
                        Duration.between(earliestArrival, j.arrivalAt).toMinutes().toDouble()
                    }
                    (j.transfers * 40.0) + timeGap + (walkMins * 0.8) - (railBonus * 0.5) + walkOnlyPenalty
                }
                RouteSortPreference.DEFAULT -> {
                    val timeGap = if (isArriveBy) {
                        Duration.between(j.departureAt, latestDeparture).toMinutes().toDouble()
                    } else {
                        Duration.between(earliestArrival, j.arrivalAt).toMinutes().toDouble()
                    }
                    val zeroWalkBonus = if (j.legs.isNotEmpty() && walkMins == 0L) 2.5 else 0.0
                    timeGap + (j.transfers * 12.0) + (walkMins * 0.6) - zeroWalkBonus - railBonus + walkOnlyPenalty
                }
            }
        }

        val sortedAll = journeys.sortedWith(
            compareBy<Journey>(
                { if (isInRelevanceWindow(it)) 0 else 1 },
                { sortKey(it) },
                { if (isArriveBy) -Duration.between(earliestDeparture, it.departureAt).toMinutes() else Duration.between(earliestArrival, it.arrivalAt).toMinutes() },
                { it.transfers },
                { totalWalkMinutesOf(it) },
                { it.durationMinutes }
            )
        )

        return sortedAll.take(maxResults)
    }

    private fun isTransferStopAllowed(
        network: TransitNetwork,
        stopIdx: Int,
        blockedTransferCityNorm: String,
        allowedTransferCityNorm: String
    ): Boolean {
        val stopCity = network.stopCityNorms[stopIdx]
        if (blockedTransferCityNorm.isNotEmpty() && stopCity == blockedTransferCityNorm) {
            return false
        }
        if (allowedTransferCityNorm.isNotEmpty() && stopCity != allowedTransferCityNorm) {
            return false
        }
        return true
    }

    private fun journeyKey(journey: Journey): String {
        if (journey.legs.isEmpty()) {
            return "WALK:${journey.initialWalk?.fromName}>${journey.initialWalk?.toStopId}"
        }
        val initKey = journey.initialWalk?.let { "${it.toStopId}>" } ?: ""
        val walkKey = journey.finalWalk?.let { ">${it.toStopId}" } ?: ""
        return initKey + journey.legs.joinToString("|") {
            "${it.tripId}@${it.departureAt}:${it.fromStopId}>${it.toStopId}"
        } + walkKey
    }

    private fun runSingleRaptorWave(
        network: TransitNetwork,
        baseDate: LocalDate,
        baseDepSec: Int,
        waveShiftSec: Int,
        dayOffsets: IntArray,
        activeServicesByOffset: Array<BooleanArray>,
        initialSeeds: Map<Int, Pair<Int, InitialWalk?>>,
        destinationTargets: Map<Int, FinalWalk?>,
        destGeoBound: GeoTargetBound?,
        maxTransfers: Int,
        transferBufferSec: Int,
        maxTransferWaitSec: Int?,
        allowWalkingTransfers: Boolean,
        busOnly: Boolean,
        preferTrain: Boolean,
        blockedTransferCityNorm: String = "",
        allowedTransferCityNorm: String = "",
        excludedFirstLegRouteIds: Set<String> = emptySet(),
        round1MaxBoardSec: Int? = null,
        externalMaxEndSec: Int? = null,
        isCancelled: () -> Boolean = { false }
    ): List<Journey> {
        val stopCount = network.stopCount
        val maxEndSec = minOf(
            baseDepSec + (MAX_JOURNEY_MINUTES * 60L).toInt(),
            externalMaxEndSec ?: INF_SEC
        )

        val arrBuf0 = IntArray(stopCount) { INF_SEC }
        val arrBuf1 = IntArray(stopCount) { INF_SEC }
        val arrBuf2 = IntArray(stopCount) { INF_SEC }
        val lblBuf0 = arrayOfNulls<RaptorStep>(stopCount)
        val lblBuf1 = arrayOfNulls<RaptorStep>(stopCount)
        val lblBuf2 = arrayOfNulls<RaptorStep>(stopCount)
        val mkBuf0 = BooleanArray(stopCount)
        val mkBuf1 = BooleanArray(stopCount)
        val mkBuf2 = BooleanArray(stopCount)
        val listBuf0 = IntArray(stopCount)
        val listBuf1 = IntArray(stopCount)
        val listBuf2 = IntArray(stopCount)

        var prevArr = arrBuf0
        var prevLabels = lblBuf0
        var markedStops = mkBuf0
        var markedList = listBuf0
        var markedCount = 0

        var curArr = arrBuf1
        var curLabels = lblBuf1
        var nextMarked = mkBuf1
        var nextMarkedList = listBuf1

        var nextRoundArr = arrBuf2
        var nextRoundLabels = lblBuf2
        var nextRoundMarked = mkBuf2
        var nextRoundList = listBuf2

        val bestOverallArr = IntArray(stopCount) { INF_SEC }

        val railArrBuf0 = if (preferTrain) IntArray(stopCount) { INF_SEC } else null
        val railArrBuf1 = if (preferTrain) IntArray(stopCount) { INF_SEC } else null
        val railArrBuf2 = if (preferTrain) IntArray(stopCount) { INF_SEC } else null
        val railLblBuf0 = if (preferTrain) arrayOfNulls<RaptorStep>(stopCount) else null
        val railLblBuf1 = if (preferTrain) arrayOfNulls<RaptorStep>(stopCount) else null
        val railLblBuf2 = if (preferTrain) arrayOfNulls<RaptorStep>(stopCount) else null
        val railMkBuf0 = if (preferTrain) BooleanArray(stopCount) else null
        val railMkBuf1 = if (preferTrain) BooleanArray(stopCount) else null
        val railMkBuf2 = if (preferTrain) BooleanArray(stopCount) else null
        val railListBuf0 = if (preferTrain) IntArray(stopCount) else null
        val railListBuf1 = if (preferTrain) IntArray(stopCount) else null
        val railListBuf2 = if (preferTrain) IntArray(stopCount) else null

        var prevRailArr = railArrBuf0
        var prevRailLabels = railLblBuf0
        var markedRailStops = railMkBuf0
        var markedRailList = railListBuf0
        var markedRailCount = 0

        var curRailArr = railArrBuf1
        var curRailLabels = railLblBuf1
        var nextMarkedRail = railMkBuf1
        var nextMarkedRailList = railListBuf1

        var nextRoundRailArr = railArrBuf2
        var nextRoundRailLabels = railLblBuf2
        var nextRoundRailMarked = railMkBuf2
        var nextRoundRailList = railListBuf2

        val bestRailArr = if (preferTrain) IntArray(stopCount) { INF_SEC } else null

        val initialWalksByStop = HashMap<Int, InitialWalk>()
        var minSeedReady = INF_SEC

        for ((stopIdx, seed) in initialSeeds) {
            val (readySec, initWalk) = seed
            val effectiveReady = readySec + waveShiftSec
            if (effectiveReady > maxEndSec) continue
            if (effectiveReady < minSeedReady) minSeedReady = effectiveReady
            prevArr[stopIdx] = effectiveReady
            bestOverallArr[stopIdx] = effectiveReady
            if (!markedStops[stopIdx]) {
                markedStops[stopIdx] = true
                markedList[markedCount++] = stopIdx
            }
            if (initWalk != null) {
                initialWalksByStop[stopIdx] = initWalk
            }
        }
        if (markedCount == 0 || minSeedReady == INF_SEC) return emptyList()

        val destStopList = destinationTargets.keys.toIntArray()
        val destStopSet = HashSet<Int>(destStopList.size * 2).apply {
            for (d in destStopList) add(d)
        }
        var bestDestFinalSec = INF_SEC
        val roundDestSteps = ArrayList<Pair<RaptorStep, FinalWalk?>>()

        val activePatternMark = BooleanArray(network.patterns.size)
        val activePatternsQueue = IntArray(network.patterns.size)

        val dayCount = dayOffsets.size
        val patternCount = network.patterns.size
        val patFirstTrip = IntArray(patternCount * dayCount) { -2 }
        val patLastTrip = IntArray(patternCount * dayCount)

        for (round in 1..(maxTransfers + 1)) {
            if (isCancelled()) return emptyList()

            var nextMarkedCount = 0
            var nextMarkedRailCount = 0

            val globalCutoffSec = minOf(
                maxEndSec,
                if (bestDestFinalSec < INF_SEC) bestDestFinalSec + 2700 else INF_SEC
            )

            var activePatternCount = 0
            for (i in 0 until markedCount) {
                val sIdx = markedList[i]
                if (round > 1 && bestDestFinalSec < INF_SEC && destGeoBound != null) {
                    val minRem = minTravelSecondsToTarget(network, sIdx, destGeoBound)
                    if (prevArr[sIdx] + minRem > globalCutoffSec) continue
                }
                val pats = network.patternsByStop[sIdx]
                for (pId in pats) {
                    if (!activePatternMark[pId]) {
                        activePatternMark[pId] = true
                        activePatternsQueue[activePatternCount++] = pId
                    }
                }
            }
            if (markedRailList != null) {
                for (i in 0 until markedRailCount) {
                    val sIdx = markedRailList[i]
                    if (round > 1 && bestDestFinalSec < INF_SEC && destGeoBound != null) {
                        val minRem = minTravelSecondsToTarget(network, sIdx, destGeoBound)
                        if (prevRailArr!![sIdx] + minRem > globalCutoffSec) continue
                    }
                    val pats = network.patternsByStop[sIdx]
                    for (pId in pats) {
                        if (!activePatternMark[pId]) {
                            activePatternMark[pId] = true
                            activePatternsQueue[activePatternCount++] = pId
                        }
                    }
                }
            }

            if (activePatternCount == 0) break

            for (pIdx in 0 until activePatternCount) {
                val patternId = activePatternsQueue[pIdx]
                activePatternMark[patternId] = false
                if ((pIdx and 63) == 0 && isCancelled()) return emptyList()

                val pattern = network.patterns[patternId] ?: continue
                val routeIsRail = network.routeIsRail[pattern.routeIdx]
                if (busOnly && routeIsRail) continue
                if (round == 1 && excludedFirstLegRouteIds.isNotEmpty() &&
                    network.routeIds[pattern.routeIdx] in excludedFirstLegRouteIds
                ) {
                    continue
                }

                val stopsInPat = pattern.stopIndices
                val flagsInPat = pattern.stopFlags
                val patLen = stopsInPat.size
                if (patLen < 2 || pattern.tripCount == 0) continue

                for (dIdx in 0 until dayCount) {
                    val dayOffset = dayOffsets[dIdx]
                    val dayOffsetSec = dayOffset * 86400
                    val activeServices = activeServicesByOffset[dIdx]

                    val slot = patternId * dayCount + dIdx
                    var firstActive = patFirstTrip[slot]
                    if (firstActive == -2) {
                        val minStartForPat = minSeedReady - dayOffsetSec - pattern.maxDepOffsetSec
                        val maxStartForPat = maxEndSec - dayOffsetSec - minOf(0, pattern.minArrOffsetSec)
                        val lo = lowerBoundStartIndex(pattern.startSecs, pattern.tripCount, minStartForPat)
                        val hi = upperBoundStartIndex(pattern.startSecs, lo, maxStartForPat)
                        var foundFirst = -1
                        var foundLast = -1
                        for (t in lo..hi) {
                            val sIdx = pattern.serviceIndices[t]
                            if (sIdx in activeServices.indices && activeServices[sIdx]) {
                                if (foundFirst < 0) foundFirst = t
                                foundLast = t
                            }
                        }
                        patFirstTrip[slot] = foundFirst
                        patLastTrip[slot] = foundLast
                        firstActive = foundFirst
                    }
                    if (firstActive < 0) continue
                    val lastActive = patLastTrip[slot]
                    val maxPossibleBoardAtPat = dayOffsetSec + pattern.startSecs[lastActive] + pattern.maxDepOffsetSec

                    var activeTripIdx = -1
                    var activeBoardStopIdx = -1
                    var activeBoardSec = 0
                    var activePrevStep: RaptorStep? = null
                    var activeStartWithDay = 0
                    var activeProfile: TransitV6Codec.DecodedProfile? = null

                    var activeRailTripIdx = -1
                    var activeRailBoardStopIdx = -1
                    var activeRailBoardSec = 0
                    var activeRailPrevStep: RaptorStep? = null
                    var activeRailStartWithDay = 0
                    var activeRailProfile: TransitV6Codec.DecodedProfile? = null

                    for (seq in 0 until patLen) {
                        val stopIdx = stopsInPat[seq]
                        val stopFlag = flagsInPat[seq].toInt()
                        val pickupOk = (stopFlag and 1) != 0
                        val dropOffOk = (stopFlag and 2) != 0

                        if (dropOffOk) {
                            if (activeTripIdx >= 0 && activeProfile != null && seq < activeProfile.arrOffsets.size) {
                                val arrSec = activeStartWithDay + activeProfile.arrOffsets[seq]
                                if (arrSec in activeBoardSec..globalCutoffSec) {
                                    val existingCutoff = minOf(bestOverallArr[stopIdx], curArr[stopIdx])
                                    val usesRail = routeIsRail || (activePrevStep?.usesRail == true)
                                    if (arrSec < existingCutoff) {
                                        curArr[stopIdx] = arrSec
                                        bestOverallArr[stopIdx] = arrSec
                                        if (!nextMarked[stopIdx]) {
                                            nextMarked[stopIdx] = true
                                            nextMarkedList[nextMarkedCount++] = stopIdx
                                        }
                                        val step = RaptorStep(
                                            stopIdx = stopIdx,
                                            arrivalSec = arrSec,
                                            previous = activePrevStep,
                                            patternId = patternId,
                                            tripIndex = activeTripIdx,
                                            serviceDayOffset = dayOffset,
                                            boardStopIdx = activeBoardStopIdx,
                                            boardSec = activeBoardSec,
                                            alightSec = arrSec,
                                            isWalkTransfer = false,
                                            usesRail = usesRail
                                        )
                                        curLabels[stopIdx] = step
                                        if (stopIdx in destStopSet) {
                                            val fWalk = destinationTargets[stopIdx]
                                            val finalArrival = arrSec + ((fWalk?.walkMinutes ?: 0L) * 60L).toInt()
                                            if (finalArrival <= maxEndSec) {
                                                roundDestSteps.add(step to fWalk)
                                                if (finalArrival < bestDestFinalSec) {
                                                    bestDestFinalSec = finalArrival
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            if (preferTrain && activeRailTripIdx >= 0 && activeRailProfile != null &&
                                seq < activeRailProfile.arrOffsets.size
                            ) {
                                val arrSec = activeRailStartWithDay + activeRailProfile.arrOffsets[seq]
                                val usesRail = routeIsRail || (activeRailPrevStep?.usesRail == true)
                                if (usesRail && arrSec in activeRailBoardSec..globalCutoffSec) {
                                    val existingRailCutoff = minOf(bestRailArr!![stopIdx], curRailArr!![stopIdx])
                                    if (arrSec < existingRailCutoff) {
                                        curRailArr[stopIdx] = arrSec
                                        bestRailArr[stopIdx] = arrSec
                                        if (!nextMarkedRail!![stopIdx]) {
                                            nextMarkedRail[stopIdx] = true
                                            nextMarkedRailList!![nextMarkedRailCount++] = stopIdx
                                        }
                                        val step = RaptorStep(
                                            stopIdx = stopIdx,
                                            arrivalSec = arrSec,
                                            previous = activeRailPrevStep,
                                            patternId = patternId,
                                            tripIndex = activeRailTripIdx,
                                            serviceDayOffset = dayOffset,
                                            boardStopIdx = activeRailBoardStopIdx,
                                            boardSec = activeRailBoardSec,
                                            alightSec = arrSec,
                                            isWalkTransfer = false,
                                            usesRail = true
                                        )
                                        curRailLabels!![stopIdx] = step
                                        if (stopIdx in destStopSet) {
                                            val fWalk = destinationTargets[stopIdx]
                                            val finalArrival = arrSec + ((fWalk?.walkMinutes ?: 0L) * 60L).toInt()
                                            if (finalArrival <= maxEndSec) {
                                                roundDestSteps.add(step to fWalk)
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        if (seq >= patLen - 1 || !pickupOk) continue

                        if (markedStops[stopIdx]) {
                            val prevReady = prevArr[stopIdx]
                            if (prevReady < globalCutoffSec) {
                                val prevStep = prevLabels[stopIdx]
                                val minBoardSec = if (round == 1) prevReady else prevReady + transferBufferSec
                                val rawMaxBoard = if (round > 1 && maxTransferWaitSec != null) {
                                    minOf(globalCutoffSec, prevReady + maxTransferWaitSec)
                                } else {
                                    globalCutoffSec
                                }
                                val maxBoardSec = if (round == 1 && round1MaxBoardSec != null) {
                                    minOf(rawMaxBoard, round1MaxBoardSec)
                                } else {
                                    rawMaxBoard
                                }

                                if (minBoardSec <= maxBoardSec && minBoardSec <= maxPossibleBoardAtPat) {
                                    val canUpgradeSameTrip = activeTripIdx >= 0 &&
                                        activePrevStep?.isWalkTransfer == true &&
                                        prevStep?.isWalkTransfer != true
                                    val limitTrip = minOf(
                                        if (activeTripIdx >= 0) {
                                            if (canUpgradeSameTrip) activeTripIdx + 1 else activeTripIdx
                                        } else pattern.tripCount,
                                        lastActive + 1
                                    )
                                    val startTrip = maxOf(
                                        firstActive,
                                        lowerBoundStartIndex(
                                            pattern.startSecs,
                                            limitTrip,
                                            minBoardSec - dayOffsetSec - pattern.maxDepOffsetSec
                                        )
                                    )
                                    for (tripIdx in startTrip until limitTrip) {
                                        val startWithDay = dayOffsetSec + pattern.startSecs[tripIdx]
                                        if (startWithDay > maxBoardSec) break

                                        val sIdx = pattern.serviceIndices[tripIdx]
                                        if (sIdx !in activeServices.indices || !activeServices[sIdx]) continue

                                        val profile = network.profiles[pattern.profileIds[tripIdx]] ?: continue
                                        if (seq >= profile.depOffsets.size) continue

                                        val boardDepSec = startWithDay + profile.depOffsets[seq]
                                        if (boardDepSec < minBoardSec || boardDepSec > maxBoardSec) continue

                                        if (prevStep != null &&
                                            prevStep.patternId == patternId &&
                                            prevStep.tripIndex == tripIdx &&
                                            prevStep.serviceDayOffset == dayOffset
                                        ) {
                                            continue
                                        }

                                        activeTripIdx = tripIdx
                                        activeBoardStopIdx = stopIdx
                                        activeBoardSec = boardDepSec
                                        activePrevStep = prevStep
                                        activeStartWithDay = startWithDay
                                        activeProfile = profile
                                        break
                                    }
                                }
                            }
                        }

                        if (preferTrain) {
                            val canBoardRailTrack = (markedRailStops!![stopIdx] && prevRailArr!![stopIdx] < globalCutoffSec) ||
                                (routeIsRail && markedStops[stopIdx] && prevArr[stopIdx] < globalCutoffSec)

                            if (canBoardRailTrack) {
                                val useRailPrev = markedRailStops[stopIdx] &&
                                    (!markedStops[stopIdx] || prevRailArr!![stopIdx] <= prevArr[stopIdx] || !routeIsRail)
                                val prevReady = if (useRailPrev) prevRailArr!![stopIdx] else prevArr[stopIdx]
                                val prevStep = if (useRailPrev) prevRailLabels!![stopIdx] else prevLabels[stopIdx]

                                val minBoardSec = if (round == 1) prevReady else prevReady + transferBufferSec
                                val rawMaxBoard = if (round > 1 && maxTransferWaitSec != null) {
                                    minOf(globalCutoffSec, prevReady + maxTransferWaitSec)
                                } else {
                                    globalCutoffSec
                                }
                                val maxBoardSec = if (round == 1 && round1MaxBoardSec != null) {
                                    minOf(rawMaxBoard, round1MaxBoardSec)
                                } else {
                                    rawMaxBoard
                                }

                                if (minBoardSec <= maxBoardSec && minBoardSec <= maxPossibleBoardAtPat) {
                                    val canUpgradeSameRailTrip = activeRailTripIdx >= 0 &&
                                        activeRailPrevStep?.isWalkTransfer == true &&
                                        prevStep?.isWalkTransfer != true
                                    val limitTrip = minOf(
                                        if (activeRailTripIdx >= 0) {
                                            if (canUpgradeSameRailTrip) activeRailTripIdx + 1 else activeRailTripIdx
                                        } else pattern.tripCount,
                                        lastActive + 1
                                    )
                                    val startTrip = maxOf(
                                        firstActive,
                                        lowerBoundStartIndex(
                                            pattern.startSecs,
                                            limitTrip,
                                            minBoardSec - dayOffsetSec - pattern.maxDepOffsetSec
                                        )
                                    )
                                    for (tripIdx in startTrip until limitTrip) {
                                        val startWithDay = dayOffsetSec + pattern.startSecs[tripIdx]
                                        if (startWithDay > maxBoardSec) break

                                        val sIdx = pattern.serviceIndices[tripIdx]
                                        if (sIdx !in activeServices.indices || !activeServices[sIdx]) continue

                                        val profile = network.profiles[pattern.profileIds[tripIdx]] ?: continue
                                        if (seq >= profile.depOffsets.size) continue

                                        val boardDepSec = startWithDay + profile.depOffsets[seq]
                                        if (boardDepSec < minBoardSec || boardDepSec > maxBoardSec) continue

                                        if (prevStep != null &&
                                            prevStep.patternId == patternId &&
                                            prevStep.tripIndex == tripIdx &&
                                            prevStep.serviceDayOffset == dayOffset
                                        ) {
                                            continue
                                        }

                                        activeRailTripIdx = tripIdx
                                        activeRailBoardStopIdx = stopIdx
                                        activeRailBoardSec = boardDepSec
                                        activeRailPrevStep = prevStep
                                        activeRailStartWithDay = startWithDay
                                        activeRailProfile = profile
                                        break
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (isCancelled()) return emptyList()
            if (nextMarkedCount == 0 && nextMarkedRailCount == 0) break
            if (round == maxTransfers + 1) break

            val hasCityRestriction = blockedTransferCityNorm.isNotEmpty() || allowedTransferCityNorm.isNotEmpty()
            var nextRoundCount = 0
            var nextRoundRailCount = 0

            for (i in 0 until nextMarkedCount) {
                val sIdx = nextMarkedList[i]
                if (!hasCityRestriction || isTransferStopAllowed(network, sIdx, blockedTransferCityNorm, allowedTransferCityNorm)) {
                    nextRoundArr[sIdx] = curArr[sIdx]
                    nextRoundLabels[sIdx] = curLabels[sIdx]
                    if (!nextRoundMarked[sIdx]) {
                        nextRoundMarked[sIdx] = true
                        nextRoundList[nextRoundCount++] = sIdx
                    }
                }
            }
            if (preferTrain) {
                for (i in 0 until nextMarkedRailCount) {
                    val sIdx = nextMarkedRailList!![i]
                    if (!hasCityRestriction || isTransferStopAllowed(network, sIdx, blockedTransferCityNorm, allowedTransferCityNorm)) {
                        nextRoundRailArr!![sIdx] = curRailArr!![sIdx]
                        nextRoundRailLabels!![sIdx] = curRailLabels!![sIdx]
                        if (!nextRoundRailMarked!![sIdx]) {
                            nextRoundRailMarked[sIdx] = true
                            nextRoundRailList!![nextRoundRailCount++] = sIdx
                        }
                    }
                }
            }

            if (allowWalkingTransfers) {
                for (i in 0 until nextMarkedCount) {
                    val sIdx = nextMarkedList[i]
                    if (!nextRoundMarked[sIdx]) continue
                    val arrAtS = curArr[sIdx]
                    val stepAtS = curLabels[sIdx]
                    if (stepAtS != null && arrAtS < globalCutoffSec) {
                        if (bestDestFinalSec < INF_SEC && destGeoBound != null &&
                            arrAtS + minTravelSecondsToTarget(network, sIdx, destGeoBound) > globalCutoffSec
                        ) {
                            continue
                        }
                        for (neighbor in network.getTransferNeighbors(sIdx)) {
                            if (!network.stopHasAnyPickup[neighbor.stopIdx]) continue
                            if (hasCityRestriction && !isTransferStopAllowed(network, neighbor.stopIdx, blockedTransferCityNorm, allowedTransferCityNorm)) {
                                continue
                            }
                            val walkArr = arrAtS + (neighbor.walkMinutes * 60L).toInt()
                            // אל תדרוס תחנה שכבר הושגה ישירות באוטובוס באותו פרק זמן
                            val directAlreadyAtNeighbor = nextRoundMarked[neighbor.stopIdx] &&
                                nextRoundLabels[neighbor.stopIdx]?.isWalkTransfer == false &&
                                walkArr + 120 >= nextRoundArr[neighbor.stopIdx]
                            if (directAlreadyAtNeighbor) continue

                            if (walkArr < maxEndSec && walkArr < nextRoundArr[neighbor.stopIdx] && walkArr < bestOverallArr[neighbor.stopIdx]) {
                                nextRoundArr[neighbor.stopIdx] = walkArr
                                bestOverallArr[neighbor.stopIdx] = walkArr
                                if (!nextRoundMarked[neighbor.stopIdx]) {
                                    nextRoundMarked[neighbor.stopIdx] = true
                                    nextRoundList[nextRoundCount++] = neighbor.stopIdx
                                }
                                nextRoundLabels[neighbor.stopIdx] = RaptorStep(
                                    stopIdx = neighbor.stopIdx,
                                    arrivalSec = walkArr,
                                    previous = stepAtS,
                                    patternId = 0,
                                    tripIndex = -1,
                                    serviceDayOffset = 0,
                                    boardStopIdx = sIdx,
                                    boardSec = arrAtS,
                                    alightSec = walkArr,
                                    isWalkTransfer = true,
                                    walkDistanceMeters = neighbor.distanceMeters,
                                    usesRail = stepAtS.usesRail
                                )
                            }
                        }
                    }
                }

                if (preferTrain) {
                    for (i in 0 until nextMarkedRailCount) {
                        val sIdx = nextMarkedRailList!![i]
                        if (!nextRoundRailMarked!![sIdx]) continue
                        val arrAtS = curRailArr!![sIdx]
                        val stepAtS = curRailLabels!![sIdx]
                        if (stepAtS != null && arrAtS < globalCutoffSec) {
                            for (neighbor in network.getTransferNeighbors(sIdx)) {
                                if (!network.stopHasAnyPickup[neighbor.stopIdx]) continue
                                if (hasCityRestriction && !isTransferStopAllowed(network, neighbor.stopIdx, blockedTransferCityNorm, allowedTransferCityNorm)) {
                                    continue
                                }
                                val walkArr = arrAtS + (neighbor.walkMinutes * 60L).toInt()
                                val directAlreadyAtNeighbor = nextRoundRailMarked[neighbor.stopIdx] &&
                                    nextRoundRailLabels!![neighbor.stopIdx]?.isWalkTransfer == false &&
                                    walkArr + 120 >= nextRoundRailArr!![neighbor.stopIdx]
                                if (directAlreadyAtNeighbor) continue

                                if (walkArr < maxEndSec && walkArr < nextRoundRailArr!![neighbor.stopIdx] && walkArr < bestRailArr!![neighbor.stopIdx]) {
                                    nextRoundRailArr[neighbor.stopIdx] = walkArr
                                    bestRailArr[neighbor.stopIdx] = walkArr
                                    if (!nextRoundRailMarked[neighbor.stopIdx]) {
                                        nextRoundRailMarked[neighbor.stopIdx] = true
                                        nextRoundRailList!![nextRoundRailCount++] = neighbor.stopIdx
                                    }
                                    nextRoundRailLabels!![neighbor.stopIdx] = RaptorStep(
                                        stopIdx = neighbor.stopIdx,
                                        arrivalSec = walkArr,
                                        previous = stepAtS,
                                        patternId = 0,
                                        tripIndex = -1,
                                        serviceDayOffset = 0,
                                        boardStopIdx = sIdx,
                                        boardSec = arrAtS,
                                        alightSec = walkArr,
                                        isWalkTransfer = true,
                                        walkDistanceMeters = neighbor.distanceMeters,
                                        usesRail = true
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (nextRoundCount == 0 && nextRoundRailCount == 0) break

            for (k in 0 until markedCount) {
                val s = markedList[k]
                prevArr[s] = INF_SEC
                prevLabels[s] = null
                markedStops[s] = false
            }
            for (k in 0 until nextMarkedCount) {
                val s = nextMarkedList[k]
                curArr[s] = INF_SEC
                curLabels[s] = null
                nextMarked[s] = false
            }

            val oldPrevArr = prevArr
            val oldPrevLbl = prevLabels
            val oldPrevMk = markedStops
            val oldPrevList = markedList

            val oldCurArr = curArr
            val oldCurLbl = curLabels
            val oldCurMk = nextMarked
            val oldCurList = nextMarkedList

            prevArr = nextRoundArr
            prevLabels = nextRoundLabels
            markedStops = nextRoundMarked
            markedList = nextRoundList
            markedCount = nextRoundCount

            curArr = oldPrevArr
            curLabels = oldPrevLbl
            nextMarked = oldPrevMk
            nextMarkedList = oldPrevList

            nextRoundArr = oldCurArr
            nextRoundLabels = oldCurLbl
            nextRoundMarked = oldCurMk
            nextRoundList = oldCurList

            if (preferTrain) {
                for (k in 0 until markedRailCount) {
                    val s = markedRailList!![k]
                    prevRailArr!![s] = INF_SEC
                    prevRailLabels!![s] = null
                    markedRailStops!![s] = false
                }
                for (k in 0 until nextMarkedRailCount) {
                    val s = nextMarkedRailList!![k]
                    curRailArr!![s] = INF_SEC
                    curRailLabels!![s] = null
                    nextMarkedRail!![s] = false
                }

                val oldPrevRArr = prevRailArr
                val oldPrevRLbl = prevRailLabels
                val oldPrevRMk = markedRailStops
                val oldPrevRList = markedRailList

                val oldCurRArr = curRailArr
                val oldCurRLbl = curRailLabels
                val oldCurRMk = nextMarkedRail
                val oldCurRList = nextMarkedRailList

                prevRailArr = nextRoundRailArr
                prevRailLabels = nextRoundRailLabels
                markedRailStops = nextRoundRailMarked
                markedRailList = nextRoundRailList
                markedRailCount = nextRoundRailCount

                curRailArr = oldPrevRArr
                curRailLabels = oldPrevRLbl
                nextMarkedRail = oldPrevRMk
                nextMarkedRailList = oldPrevRList

                nextRoundRailArr = oldCurRArr
                nextRoundRailLabels = oldCurRLbl
                nextRoundRailMarked = oldCurRMk
                nextRoundRailList = oldCurRList
            }
        }

        if (roundDestSteps.isEmpty() || isCancelled()) return emptyList()

        val initialWalkMap = HashMap<Int, InitialWalk?>(initialSeeds.size * 2)
        for ((seedStopIdx, seed) in initialSeeds) {
            initialWalkMap[seedStopIdx] = seed.second
        }

        return roundDestSteps.mapNotNull { (step, finalWalk) ->
            reconstructJourney(
                network = network,
                baseDate = baseDate,
                destStep = step,
                initialWalksByStop = initialWalksByStop,
                finalWalk = finalWalk,
                transferBufferSec = transferBufferSec,
                maxTransferWaitSec = maxTransferWaitSec,
                initialWalks = initialWalkMap,
                destinationTargets = destinationTargets
            )
        }
    }

    private fun runSingleArriveByWave(
        network: TransitNetwork,
        baseDate: LocalDate,
        targetArrSec: Int,
        waveShiftSec: Int,
        minAllowedDepSec: Int?,
        dayOffsets: IntArray,
        activeServicesByOffset: Array<BooleanArray>,
        initialWalks: Map<Int, InitialWalk?>,
        destinationTargets: Map<Int, FinalWalk?>,
        origGeoBound: GeoTargetBound?,
        maxTransfers: Int,
        transferBufferSec: Int,
        maxTransferWaitSec: Int?,
        allowWalkingTransfers: Boolean,
        busOnly: Boolean,
        preferTrain: Boolean,
        blockedTransferCityNorm: String = "",
        allowedTransferCityNorm: String = "",
        excludedLastLegRouteIds: Set<String> = emptySet(),
        round1MinAlightSec: Int? = null,
        isCancelled: () -> Boolean = { false }
    ): List<Journey> {
        val stopCount = network.stopCount
        val effectiveTargetSec = targetArrSec - waveShiftSec
        val minStartSec = maxOf(
            effectiveTargetSec - (MAX_JOURNEY_MINUTES * 60L).toInt(),
            minAllowedDepSec ?: NEG_INF_SEC
        )
        if (effectiveTargetSec < minStartSec) return emptyList()

        val depBuf0 = IntArray(stopCount) { NEG_INF_SEC }
        val depBuf1 = IntArray(stopCount) { NEG_INF_SEC }
        val depBuf2 = IntArray(stopCount) { NEG_INF_SEC }
        val lblBuf0 = arrayOfNulls<ReverseStep>(stopCount)
        val lblBuf1 = arrayOfNulls<ReverseStep>(stopCount)
        val lblBuf2 = arrayOfNulls<ReverseStep>(stopCount)
        val mkBuf0 = BooleanArray(stopCount)
        val mkBuf1 = BooleanArray(stopCount)
        val mkBuf2 = BooleanArray(stopCount)
        val listBuf0 = IntArray(stopCount)
        val listBuf1 = IntArray(stopCount)
        val listBuf2 = IntArray(stopCount)

        var prevMaxArr = depBuf0
        var prevLabels = lblBuf0
        var markedStops = mkBuf0
        var markedList = listBuf0
        var markedCount = 0

        var curMaxDep = depBuf1
        var curLabels = lblBuf1
        var nextMarked = mkBuf1
        var nextMarkedList = listBuf1

        var nextRoundMaxDep = depBuf2
        var nextRoundLabels = lblBuf2
        var nextRoundMarked = mkBuf2
        var nextRoundList = listBuf2

        val bestOverallDep = IntArray(stopCount) { NEG_INF_SEC }

        val railDepBuf0 = if (preferTrain) IntArray(stopCount) { NEG_INF_SEC } else null
        val railDepBuf1 = if (preferTrain) IntArray(stopCount) { NEG_INF_SEC } else null
        val railDepBuf2 = if (preferTrain) IntArray(stopCount) { NEG_INF_SEC } else null
        val railLblBuf0 = if (preferTrain) arrayOfNulls<ReverseStep>(stopCount) else null
        val railLblBuf1 = if (preferTrain) arrayOfNulls<ReverseStep>(stopCount) else null
        val railLblBuf2 = if (preferTrain) arrayOfNulls<ReverseStep>(stopCount) else null
        val railMkBuf0 = if (preferTrain) BooleanArray(stopCount) else null
        val railMkBuf1 = if (preferTrain) BooleanArray(stopCount) else null
        val railMkBuf2 = if (preferTrain) BooleanArray(stopCount) else null
        val railListBuf0 = if (preferTrain) IntArray(stopCount) else null
        val railListBuf1 = if (preferTrain) IntArray(stopCount) else null
        val railListBuf2 = if (preferTrain) IntArray(stopCount) else null

        var prevRailMaxArr = railDepBuf0
        var prevRailLabels = railLblBuf0
        var markedRailStops = railMkBuf0
        var markedRailList = railListBuf0
        var markedRailCount = 0

        var curRailMaxDep = railDepBuf1
        var curRailLabels = railLblBuf1
        var nextMarkedRail = railMkBuf1
        var nextMarkedRailList = railListBuf1

        var nextRoundRailMaxDep = railDepBuf2
        var nextRoundRailLabels = railLblBuf2
        var nextRoundRailMarked = railMkBuf2
        var nextRoundRailList = railListBuf2

        val bestRailDep = if (preferTrain) IntArray(stopCount) { NEG_INF_SEC } else null

        var maxSeedTarget = NEG_INF_SEC
        for ((stopIdx, finalWalk) in destinationTargets) {
            val latestArrAtStop = effectiveTargetSec - ((finalWalk?.walkMinutes ?: 0L) * 60L).toInt()
            if (latestArrAtStop < minStartSec) continue
            if (latestArrAtStop > maxSeedTarget) maxSeedTarget = latestArrAtStop
            prevMaxArr[stopIdx] = latestArrAtStop
            bestOverallDep[stopIdx] = latestArrAtStop
            if (!markedStops[stopIdx]) {
                markedStops[stopIdx] = true
                markedList[markedCount++] = stopIdx
            }
        }
        if (markedCount == 0 || maxSeedTarget == NEG_INF_SEC) return emptyList()

        val originStopList = initialWalks.keys.toIntArray()
        val originStopSet = HashSet<Int>(originStopList.size * 2).apply {
            for (o in originStopList) add(o)
        }
        var bestOriginDepSec = NEG_INF_SEC
        val roundOriginSteps = ArrayList<Pair<ReverseStep, InitialWalk?>>()

        val activePatternMark = BooleanArray(network.patterns.size)
        val activePatternsQueue = IntArray(network.patterns.size)

        val dayCount = dayOffsets.size
        val patternCount = network.patterns.size
        val patFirstTrip = IntArray(patternCount * dayCount) { -2 }
        val patLastTrip = IntArray(patternCount * dayCount)

        for (round in 1..(maxTransfers + 1)) {
            if (isCancelled()) return emptyList()

            var nextMarkedCount = 0
            var nextMarkedRailCount = 0

            val globalFloorSec = maxOf(
                minStartSec,
                if (bestOriginDepSec > NEG_INF_SEC) bestOriginDepSec - 2700 else NEG_INF_SEC
            )

            var activePatternCount = 0
            for (i in 0 until markedCount) {
                val sIdx = markedList[i]
                if (round > 1 && bestOriginDepSec > NEG_INF_SEC && origGeoBound != null) {
                    val minRem = minTravelSecondsToTarget(network, sIdx, origGeoBound)
                    if (prevMaxArr[sIdx] - minRem < globalFloorSec) continue
                }
                val pats = network.patternsByStop[sIdx]
                for (pId in pats) {
                    if (!activePatternMark[pId]) {
                        activePatternMark[pId] = true
                        activePatternsQueue[activePatternCount++] = pId
                    }
                }
            }
            if (markedRailList != null) {
                for (i in 0 until markedRailCount) {
                    val sIdx = markedRailList[i]
                    if (round > 1 && bestOriginDepSec > NEG_INF_SEC && origGeoBound != null) {
                        val minRem = minTravelSecondsToTarget(network, sIdx, origGeoBound)
                        if (prevRailMaxArr!![sIdx] - minRem < globalFloorSec) continue
                    }
                    val pats = network.patternsByStop[sIdx]
                    for (pId in pats) {
                        if (!activePatternMark[pId]) {
                            activePatternMark[pId] = true
                            activePatternsQueue[activePatternCount++] = pId
                        }
                    }
                }
            }

            if (activePatternCount == 0) break

            for (pIdx in 0 until activePatternCount) {
                val patternId = activePatternsQueue[pIdx]
                activePatternMark[patternId] = false
                if ((pIdx and 63) == 0 && isCancelled()) return emptyList()

                val pattern = network.patterns[patternId] ?: continue
                val routeIsRail = network.routeIsRail[pattern.routeIdx]
                if (busOnly && routeIsRail) continue
                if (round == 1 && excludedLastLegRouteIds.isNotEmpty() &&
                    network.routeIds[pattern.routeIdx] in excludedLastLegRouteIds
                ) {
                    continue
                }

                val stopsInPat = pattern.stopIndices
                val flagsInPat = pattern.stopFlags
                val patLen = stopsInPat.size
                if (patLen < 2 || pattern.tripCount == 0) continue

                for (dIdx in 0 until dayCount) {
                    val dayOffset = dayOffsets[dIdx]
                    val dayOffsetSec = dayOffset * 86400
                    val activeServices = activeServicesByOffset[dIdx]

                    val slot = patternId * dayCount + dIdx
                    var firstActive = patFirstTrip[slot]
                    if (firstActive == -2) {
                        val minStartForPat = minStartSec - dayOffsetSec - pattern.maxDepOffsetSec
                        val maxStartForPat = maxSeedTarget - dayOffsetSec - minOf(0, pattern.minArrOffsetSec)
                        val lo = lowerBoundStartIndex(pattern.startSecs, pattern.tripCount, minStartForPat)
                        val hi = upperBoundStartIndex(pattern.startSecs, lo, maxStartForPat)
                        var foundFirst = -1
                        var foundLast = -1
                        for (t in lo..hi) {
                            val sIdx = pattern.serviceIndices[t]
                            if (sIdx in activeServices.indices && activeServices[sIdx]) {
                                if (foundFirst < 0) foundFirst = t
                                foundLast = t
                            }
                        }
                        patFirstTrip[slot] = foundFirst
                        patLastTrip[slot] = foundLast
                        firstActive = foundFirst
                    }
                    if (firstActive < 0) continue
                    val lastActive = patLastTrip[slot]
                    val minPossibleAlightAtPat = dayOffsetSec + pattern.startSecs[firstActive] + minOf(0, pattern.minArrOffsetSec)

                    var activeTripIdx = -1
                    var activeAlightStopIdx = -1
                    var activeAlightArrSec = 0
                    var activeNextStep: ReverseStep? = null
                    var activeStartWithDay = 0
                    var activeProfile: TransitV6Codec.DecodedProfile? = null

                    var activeRailTripIdx = -1
                    var activeRailAlightStopIdx = -1
                    var activeRailAlightArrSec = 0
                    var activeRailNextStep: ReverseStep? = null
                    var activeRailStartWithDay = 0
                    var activeRailProfile: TransitV6Codec.DecodedProfile? = null

                    for (seq in (patLen - 1) downTo 0) {
                        val stopIdx = stopsInPat[seq]
                        val stopFlag = flagsInPat[seq].toInt()
                        val pickupOk = (stopFlag and 1) != 0
                        val dropOffOk = (stopFlag and 2) != 0

                        if (pickupOk) {
                            if (activeTripIdx >= 0 && activeProfile != null && seq < activeProfile.depOffsets.size) {
                                val depSec = activeStartWithDay + activeProfile.depOffsets[seq]
                                if (depSec in globalFloorSec..activeAlightArrSec) {
                                    val existingFloor = maxOf(bestOverallDep[stopIdx], curMaxDep[stopIdx])
                                    val usesRail = routeIsRail || (activeNextStep?.usesRail == true)
                                    if (depSec > existingFloor) {
                                        curMaxDep[stopIdx] = depSec
                                        bestOverallDep[stopIdx] = depSec
                                        if (!nextMarked[stopIdx]) {
                                            nextMarked[stopIdx] = true
                                            nextMarkedList[nextMarkedCount++] = stopIdx
                                        }
                                        val step = ReverseStep(
                                            boardStopIdx = stopIdx,
                                            boardSec = depSec,
                                            alightStopIdx = activeAlightStopIdx,
                                            alightSec = activeAlightArrSec,
                                            patternId = patternId,
                                            tripIndex = activeTripIdx,
                                            serviceDayOffset = dayOffset,
                                            isWalkTransfer = false,
                                            usesRail = usesRail,
                                            next = activeNextStep
                                        )
                                        curLabels[stopIdx] = step
                                        if (stopIdx in originStopSet) {
                                            val iWalk = initialWalks[stopIdx]
                                            val finalDep = depSec - ((iWalk?.walkMinutes ?: 0L) * 60L).toInt()
                                            if (finalDep >= minStartSec) {
                                                roundOriginSteps.add(step to iWalk)
                                                if (finalDep > bestOriginDepSec) {
                                                    bestOriginDepSec = finalDep
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            if (preferTrain && activeRailTripIdx >= 0 && activeRailProfile != null &&
                                seq < activeRailProfile.depOffsets.size
                            ) {
                                val depSec = activeRailStartWithDay + activeRailProfile.depOffsets[seq]
                                val usesRail = routeIsRail || (activeRailNextStep?.usesRail == true)
                                if (usesRail && depSec in globalFloorSec..activeRailAlightArrSec) {
                                    val existingFloor = maxOf(bestRailDep!![stopIdx], curRailMaxDep!![stopIdx])
                                    if (depSec > existingFloor) {
                                        curRailMaxDep[stopIdx] = depSec
                                        bestRailDep[stopIdx] = depSec
                                        if (!nextMarkedRail!![stopIdx]) {
                                            nextMarkedRail[stopIdx] = true
                                            nextMarkedRailList!![nextMarkedRailCount++] = stopIdx
                                        }
                                        val step = ReverseStep(
                                            boardStopIdx = stopIdx,
                                            boardSec = depSec,
                                            alightStopIdx = activeRailAlightStopIdx,
                                            alightSec = activeRailAlightArrSec,
                                            patternId = patternId,
                                            tripIndex = activeRailTripIdx,
                                            serviceDayOffset = dayOffset,
                                            isWalkTransfer = false,
                                            usesRail = true,
                                            next = activeRailNextStep
                                        )
                                        curRailLabels!![stopIdx] = step
                                        if (stopIdx in originStopSet) {
                                            val iWalk = initialWalks[stopIdx]
                                            val finalDep = depSec - ((iWalk?.walkMinutes ?: 0L) * 60L).toInt()
                                            if (finalDep >= minStartSec) {
                                                roundOriginSteps.add(step to iWalk)
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        if (seq <= 0 || !dropOffOk) continue

                        if (markedStops[stopIdx]) {
                            val prevBound = prevMaxArr[stopIdx]
                            if (prevBound > globalFloorSec) {
                                val nextStep = prevLabels[stopIdx]
                                val maxAlightArrSec = if (round == 1) prevBound else prevBound - transferBufferSec
                                val rawMinAlight = if (round > 1 && maxTransferWaitSec != null) {
                                    maxOf(globalFloorSec, prevBound - maxTransferWaitSec)
                                } else {
                                    globalFloorSec
                                }
                                val minAlightArrSec = if (round == 1 && round1MinAlightSec != null) {
                                    maxOf(rawMinAlight, round1MinAlightSec)
                                } else {
                                    rawMinAlight
                                }

                                if (maxAlightArrSec >= minAlightArrSec && maxAlightArrSec >= minPossibleAlightAtPat) {
                                    val canUpgradeSameTrip = activeTripIdx >= 0 &&
                                        activeNextStep?.isWalkTransfer == true &&
                                        nextStep?.isWalkTransfer != true
                                    val stopAtTrip = maxOf(
                                        firstActive,
                                        if (activeTripIdx >= 0) {
                                            if (canUpgradeSameTrip) activeTripIdx else activeTripIdx + 1
                                        } else 0
                                    )
                                    val endTrip = minOf(
                                        lastActive,
                                        upperBoundStartIndex(
                                            pattern.startSecs,
                                            stopAtTrip,
                                            maxAlightArrSec - dayOffsetSec - pattern.minArrOffsetSec
                                        )
                                    )
                                    for (tripIdx in endTrip downTo stopAtTrip) {
                                        val startWithDay = dayOffsetSec + pattern.startSecs[tripIdx]
                                        if (startWithDay > maxAlightArrSec) continue

                                        val sIdx = pattern.serviceIndices[tripIdx]
                                        if (sIdx !in activeServices.indices || !activeServices[sIdx]) continue

                                        val profile = network.profiles[pattern.profileIds[tripIdx]] ?: continue
                                        if (seq >= profile.arrOffsets.size) continue

                                        val arrSec = startWithDay + profile.arrOffsets[seq]
                                        if (arrSec > maxAlightArrSec || arrSec < minAlightArrSec) continue

                                        if (nextStep != null &&
                                            nextStep.patternId == patternId &&
                                            nextStep.tripIndex == tripIdx &&
                                            nextStep.serviceDayOffset == dayOffset
                                        ) {
                                            continue
                                        }

                                        activeTripIdx = tripIdx
                                        activeAlightStopIdx = stopIdx
                                        activeAlightArrSec = arrSec
                                        activeNextStep = nextStep
                                        activeStartWithDay = startWithDay
                                        activeProfile = profile
                                        break
                                    }
                                }
                            }
                        }

                        if (preferTrain) {
                            val canAlightRailTrack = (markedRailStops!![stopIdx] && prevRailMaxArr!![stopIdx] > globalFloorSec) ||
                                (routeIsRail && markedStops[stopIdx] && prevMaxArr[stopIdx] > globalFloorSec)
                            if (canAlightRailTrack) {
                                val useRailNext = markedRailStops[stopIdx] &&
                                    (!markedStops[stopIdx] || prevRailMaxArr!![stopIdx] >= prevMaxArr[stopIdx] || !routeIsRail)
                                val prevBound = if (useRailNext) prevRailMaxArr!![stopIdx] else prevMaxArr[stopIdx]
                                val nextStep = if (useRailNext) prevRailLabels!![stopIdx] else prevLabels[stopIdx]

                                val maxAlightArrSec = if (round == 1) prevBound else prevBound - transferBufferSec
                                val rawMinAlight = if (round > 1 && maxTransferWaitSec != null) {
                                    maxOf(globalFloorSec, prevBound - maxTransferWaitSec)
                                } else {
                                    globalFloorSec
                                }
                                val minAlightArrSec = if (round == 1 && round1MinAlightSec != null) {
                                    maxOf(rawMinAlight, round1MinAlightSec)
                                } else {
                                    rawMinAlight
                                }

                                if (maxAlightArrSec >= minAlightArrSec && maxAlightArrSec >= minPossibleAlightAtPat) {
                                    val canUpgradeSameRailTrip = activeRailTripIdx >= 0 &&
                                        activeRailNextStep?.isWalkTransfer == true &&
                                        nextStep?.isWalkTransfer != true
                                    val stopAtTrip = maxOf(
                                        firstActive,
                                        if (activeRailTripIdx >= 0) {
                                            if (canUpgradeSameRailTrip) activeRailTripIdx else activeRailTripIdx + 1
                                        } else 0
                                    )
                                    val endTrip = minOf(
                                        lastActive,
                                        upperBoundStartIndex(
                                            pattern.startSecs,
                                            stopAtTrip,
                                            maxAlightArrSec - dayOffsetSec - pattern.minArrOffsetSec
                                        )
                                    )
                                    for (tripIdx in endTrip downTo stopAtTrip) {
                                        val startWithDay = dayOffsetSec + pattern.startSecs[tripIdx]
                                        if (startWithDay > maxAlightArrSec) continue

                                        val sIdx = pattern.serviceIndices[tripIdx]
                                        if (sIdx !in activeServices.indices || !activeServices[sIdx]) continue

                                        val profile = network.profiles[pattern.profileIds[tripIdx]] ?: continue
                                        if (seq >= profile.arrOffsets.size) continue

                                        val arrSec = startWithDay + profile.arrOffsets[seq]
                                        if (arrSec > maxAlightArrSec || arrSec < minAlightArrSec) continue

                                        if (nextStep != null &&
                                            nextStep.patternId == patternId &&
                                            nextStep.tripIndex == tripIdx &&
                                            nextStep.serviceDayOffset == dayOffset
                                        ) {
                                            continue
                                        }

                                        activeRailTripIdx = tripIdx
                                        activeRailAlightStopIdx = stopIdx
                                        activeRailAlightArrSec = arrSec
                                        activeRailNextStep = nextStep
                                        activeRailStartWithDay = startWithDay
                                        activeRailProfile = profile
                                        break
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (isCancelled()) return emptyList()
            if (nextMarkedCount == 0 && nextMarkedRailCount == 0) break
            if (round == maxTransfers + 1) break

            val hasCityRestriction = blockedTransferCityNorm.isNotEmpty() || allowedTransferCityNorm.isNotEmpty()
            var nextRoundCount = 0
            var nextRoundRailCount = 0

            for (i in 0 until nextMarkedCount) {
                val sIdx = nextMarkedList[i]
                if (!hasCityRestriction || isTransferStopAllowed(network, sIdx, blockedTransferCityNorm, allowedTransferCityNorm)) {
                    nextRoundMaxDep[sIdx] = curMaxDep[sIdx]
                    nextRoundLabels[sIdx] = curLabels[sIdx]
                    if (!nextRoundMarked[sIdx]) {
                        nextRoundMarked[sIdx] = true
                        nextRoundList[nextRoundCount++] = sIdx
                    }
                }
            }
            if (preferTrain) {
                for (i in 0 until nextMarkedRailCount) {
                    val sIdx = nextMarkedRailList!![i]
                    if (!hasCityRestriction || isTransferStopAllowed(network, sIdx, blockedTransferCityNorm, allowedTransferCityNorm)) {
                        nextRoundRailMaxDep!![sIdx] = curRailMaxDep!![sIdx]
                        nextRoundRailLabels!![sIdx] = curRailLabels!![sIdx]
                        if (!nextRoundRailMarked!![sIdx]) {
                            nextRoundRailMarked[sIdx] = true
                            nextRoundRailList!![nextRoundRailCount++] = sIdx
                        }
                    }
                }
            }

            if (allowWalkingTransfers) {
                for (i in 0 until nextMarkedCount) {
                    val sIdx = nextMarkedList[i]
                    if (!nextRoundMarked[sIdx]) continue
                    val depAtS = curMaxDep[sIdx]
                    val stepAtS = curLabels[sIdx]
                    if (stepAtS != null && depAtS > globalFloorSec) {
                        if (bestOriginDepSec > NEG_INF_SEC && origGeoBound != null &&
                            depAtS - minTravelSecondsToTarget(network, sIdx, origGeoBound) < globalFloorSec
                        ) {
                            continue
                        }
                        for (neighbor in network.getTransferNeighbors(sIdx)) {
                            if (!network.stopHasAnyDropOff[neighbor.stopIdx]) continue
                            if (hasCityRestriction && !isTransferStopAllowed(network, neighbor.stopIdx, blockedTransferCityNorm, allowedTransferCityNorm)) {
                                continue
                            }
                            val walkDep = depAtS - (neighbor.walkMinutes * 60L).toInt()
                            val directAlreadyAtNeighbor = nextRoundMarked[neighbor.stopIdx] &&
                                nextRoundLabels[neighbor.stopIdx]?.isWalkTransfer == false &&
                                walkDep - 120 <= nextRoundMaxDep[neighbor.stopIdx]
                            if (directAlreadyAtNeighbor) continue

                            if (walkDep > minStartSec && walkDep > nextRoundMaxDep[neighbor.stopIdx] && walkDep > bestOverallDep[neighbor.stopIdx]) {
                                nextRoundMaxDep[neighbor.stopIdx] = walkDep
                                bestOverallDep[neighbor.stopIdx] = walkDep
                                if (!nextRoundMarked[neighbor.stopIdx]) {
                                    nextRoundMarked[neighbor.stopIdx] = true
                                    nextRoundList[nextRoundCount++] = neighbor.stopIdx
                                }
                                nextRoundLabels[neighbor.stopIdx] = ReverseStep(
                                    boardStopIdx = neighbor.stopIdx,
                                    boardSec = walkDep,
                                    alightStopIdx = sIdx,
                                    alightSec = depAtS,
                                    patternId = 0,
                                    tripIndex = -1,
                                    serviceDayOffset = 0,
                                    isWalkTransfer = true,
                                    walkDistanceMeters = neighbor.distanceMeters,
                                    usesRail = stepAtS.usesRail,
                                    next = stepAtS
                                )
                            }
                        }
                    }
                }

                if (preferTrain) {
                    for (i in 0 until nextMarkedRailCount) {
                        val sIdx = nextMarkedRailList!![i]
                        if (!nextRoundRailMarked!![sIdx]) continue
                        val depAtS = curRailMaxDep!![sIdx]
                        val stepAtS = curRailLabels!![sIdx]
                        if (stepAtS != null && depAtS > globalFloorSec) {
                            for (neighbor in network.getTransferNeighbors(sIdx)) {
                                if (!network.stopHasAnyDropOff[neighbor.stopIdx]) continue
                                if (hasCityRestriction && !isTransferStopAllowed(network, neighbor.stopIdx, blockedTransferCityNorm, allowedTransferCityNorm)) {
                                    continue
                                }
                                val walkDep = depAtS - (neighbor.walkMinutes * 60L).toInt()
                                val directAlreadyAtNeighbor = nextRoundRailMarked[neighbor.stopIdx] &&
                                    nextRoundRailLabels!![neighbor.stopIdx]?.isWalkTransfer == false &&
                                    walkDep - 120 <= nextRoundRailMaxDep!![neighbor.stopIdx]
                                if (directAlreadyAtNeighbor) continue

                                if (walkDep > minStartSec && walkDep > nextRoundRailMaxDep!![neighbor.stopIdx] && walkDep > bestRailDep!![neighbor.stopIdx]) {
                                    nextRoundRailMaxDep[neighbor.stopIdx] = walkDep
                                    bestRailDep[neighbor.stopIdx] = walkDep
                                    if (!nextRoundRailMarked[neighbor.stopIdx]) {
                                        nextRoundRailMarked[neighbor.stopIdx] = true
                                        nextRoundRailList!![nextRoundRailCount++] = neighbor.stopIdx
                                    }
                                    nextRoundRailLabels!![neighbor.stopIdx] = ReverseStep(
                                        boardStopIdx = neighbor.stopIdx,
                                        boardSec = walkDep,
                                        alightStopIdx = sIdx,
                                        alightSec = depAtS,
                                        patternId = 0,
                                        tripIndex = -1,
                                        serviceDayOffset = 0,
                                        isWalkTransfer = true,
                                        walkDistanceMeters = neighbor.distanceMeters,
                                        usesRail = true,
                                        next = stepAtS
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (nextRoundCount == 0 && nextRoundRailCount == 0) break

            for (k in 0 until markedCount) {
                val s = markedList[k]
                prevMaxArr[s] = NEG_INF_SEC
                prevLabels[s] = null
                markedStops[s] = false
            }
            for (k in 0 until nextMarkedCount) {
                val s = nextMarkedList[k]
                curMaxDep[s] = NEG_INF_SEC
                curLabels[s] = null
                nextMarked[s] = false
            }

            val oldPrevDep = prevMaxArr
            val oldPrevLbl = prevLabels
            val oldPrevMk = markedStops
            val oldPrevList = markedList

            val oldCurDep = curMaxDep
            val oldCurLbl = curLabels
            val oldCurMk = nextMarked
            val oldCurList = nextMarkedList

            prevMaxArr = nextRoundMaxDep
            prevLabels = nextRoundLabels
            markedStops = nextRoundMarked
            markedList = nextRoundList
            markedCount = nextRoundCount

            curMaxDep = oldPrevDep
            curLabels = oldPrevLbl
            nextMarked = oldPrevMk
            nextMarkedList = oldPrevList

            nextRoundMaxDep = oldCurDep
            nextRoundLabels = oldCurLbl
            nextRoundMarked = oldCurMk
            nextRoundList = oldCurList

            if (preferTrain) {
                for (k in 0 until markedRailCount) {
                    val s = markedRailList!![k]
                    prevRailMaxArr!![s] = NEG_INF_SEC
                    prevRailLabels!![s] = null
                    markedRailStops!![s] = false
                }
                for (k in 0 until nextMarkedRailCount) {
                    val s = nextMarkedRailList!![k]
                    curRailMaxDep!![s] = NEG_INF_SEC
                    curRailLabels!![s] = null
                    nextMarkedRail!![s] = false
                }

                val oldPrevRDep = prevRailMaxArr
                val oldPrevRLbl = prevRailLabels
                val oldPrevRMk = markedRailStops
                val oldPrevRList = markedRailList

                val oldCurRDep = curRailMaxDep
                val oldCurRLbl = curRailLabels
                val oldCurRMk = nextMarkedRail
                val oldCurRList = nextMarkedRailList

                prevRailMaxArr = nextRoundRailMaxDep
                prevRailLabels = nextRoundRailLabels
                markedRailStops = nextRoundRailMarked
                markedRailList = nextRoundRailList
                markedRailCount = nextRoundRailCount

                curRailMaxDep = oldPrevRDep
                curRailLabels = oldPrevRLbl
                nextMarkedRail = oldPrevRMk
                nextMarkedRailList = oldPrevRList

                nextRoundRailMaxDep = oldCurRDep
                nextRoundRailLabels = oldCurRLbl
                nextRoundRailMarked = oldCurRMk
                nextRoundRailList = oldCurRList
            }
        }

        if (roundOriginSteps.isEmpty() || isCancelled()) return emptyList()

        return roundOriginSteps.mapNotNull { (step, initialWalk) ->
            reconstructArriveByJourney(
                network = network,
                baseDate = baseDate,
                originStep = step,
                initialWalk = initialWalk,
                destinationTargets = destinationTargets,
                transferBufferSec = transferBufferSec,
                maxTransferWaitSec = maxTransferWaitSec,
                initialWalks = initialWalks
            )
        }
    }

    private fun buildTransferWalk(
        network: TransitNetwork,
        fromStopIdx: Int,
        toStopIdx: Int,
        distanceMeters: Double,
        walkMinutes: Long
    ): TransferWalk {
        val fLat = network.stopLats[fromStopIdx]
        val fLon = network.stopLons[fromStopIdx]
        val tLat = network.stopLats[toStopIdx]
        val tLon = network.stopLons[toStopIdx]
        return TransferWalk(
            fromStopId = network.stopIds[fromStopIdx],
            fromStopName = network.stopNames[fromStopIdx],
            fromLat = if (fLat.isFinite()) fLat else null,
            fromLon = if (fLon.isFinite()) fLon else null,
            toStopId = network.stopIds[toStopIdx],
            toStopName = network.stopNames[toStopIdx],
            toLat = if (tLat.isFinite()) tLat else null,
            toLon = if (tLon.isFinite()) tLon else null,
            distanceMeters = distanceMeters,
            walkMinutes = walkMinutes,
            fromStopCode = network.stopCodes[fromStopIdx],
            toStopCode = network.stopCodes[toStopIdx]
        )
    }

    private data class MutableLegSpec(
        val patternId: Int,
        val tripIndex: Int,
        val serviceDayOffset: Int,
        var boardSeq: Int,
        var boardStopIdx: Int,
        var boardSec: Int,
        var alightSeq: Int,
        var alightStopIdx: Int,
        var alightSec: Int
    )

    private fun findStopSeqInPattern(
        pattern: PatternData,
        stopIdx: Int,
        fromSeq: Int,
        toSeq: Int
    ): Int {
        val start = fromSeq.coerceIn(0, pattern.stopIndices.lastIndex)
        val end = toSeq.coerceIn(0, pattern.stopIndices.lastIndex)
        for (seq in start..end) {
            if (pattern.stopIndices[seq] == stopIdx) return seq
        }
        for (seq in pattern.stopIndices.indices) {
            if (pattern.stopIndices[seq] == stopIdx) return seq
        }
        return -1
    }

    /**
     * בודק בין כל שני מקטעים סמוכים אם קיימת תחנת החלפה משותפת (0 מ' הליכה)
     * בלי לשנות את זמן העלייה של המקטע הראשון או זמן ההגעה של המקטע האחרון.
     */
    private fun optimizeSharedTransfers(
        network: TransitNetwork,
        specs: MutableList<MutableLegSpec>,
        transferWalks: LinkedHashMap<Int, TransferWalk>,
        transferBufferSec: Int,
        maxTransferWaitSec: Int?
    ) {
        if (specs.size < 2) return

        for (i in 0 until specs.lastIndex) {
            val legA = specs[i]
            val legB = specs[i + 1]
            if (!transferWalks.containsKey(i) && legA.alightStopIdx == legB.boardStopIdx) continue

            val patA = network.patterns[legA.patternId] ?: continue
            val patB = network.patterns[legB.patternId] ?: continue
            val profA = network.profiles[patA.profileIds[legA.tripIndex]] ?: continue
            val profB = network.profiles[patB.profileIds[legB.tripIndex]] ?: continue

            val startDayA = legA.serviceDayOffset * 86400 + patA.startSecs[legA.tripIndex]
            val startDayB = legB.serviceDayOffset * 86400 + patB.startSecs[legB.tripIndex]

            val maxSeqA = minOf(patA.stopIndices.lastIndex, profA.arrOffsets.lastIndex)
            val upperSeqB = minOf(patB.stopIndices.lastIndex, profB.depOffsets.lastIndex)

            val minSeqA = legA.boardSeq + 1
            val maxSeqB = minOf(legB.alightSeq - 1, upperSeqB)
            if (minSeqA > maxSeqA || maxSeqB < 0) continue

            // מיפוי מיקומי התחנות של מקטע ב'
            val bStopToSeq = HashMap<Int, Int>(maxSeqB + 2)
            for (seqB in 0..maxSeqB) {
                val flagsB = patB.stopFlags[seqB].toInt()
                if ((flagsB and 1) == 0) continue
                bStopToSeq.putIfAbsent(patB.stopIndices[seqB], seqB)
            }

            var bestSharedSeqA = -1
            var bestSharedSeqB = -1
            var bestSharedWait = Int.MAX_VALUE

            for (seqA in minSeqA..maxSeqA) {
                val flagsA = patA.stopFlags[seqA].toInt()
                if ((flagsA and 2) == 0) continue
                val sIdx = patA.stopIndices[seqA]
                val seqB = bStopToSeq[sIdx] ?: continue

                val arrASec = startDayA + profA.arrOffsets[seqA]
                val depBSec = startDayB + profB.depOffsets[seqB]
                val waitSec = depBSec - arrASec
                if (waitSec < transferBufferSec) continue
                if (maxTransferWaitSec != null && waitSec > maxTransferWaitSec) continue

                if (bestSharedSeqA == -1 || waitSec < bestSharedWait) {
                    bestSharedSeqA = seqA
                    bestSharedSeqB = seqB
                    bestSharedWait = waitSec
                }
            }

            if (bestSharedSeqA != -1 && bestSharedSeqB != -1) {
                val sharedStopIdx = patA.stopIndices[bestSharedSeqA]
                legA.alightSeq = bestSharedSeqA
                legA.alightStopIdx = sharedStopIdx
                legA.alightSec = startDayA + profA.arrOffsets[bestSharedSeqA]

                legB.boardSeq = bestSharedSeqB
                legB.boardStopIdx = sharedStopIdx
                legB.boardSec = startDayB + profB.depOffsets[bestSharedSeqB]

                transferWalks.remove(i)
            }
        }
    }

    /**
     * מנקה את שני קצוות המסלול בלי לשנות את הנסיעות עצמן.
     * בתחילת הדרך: אם אותה נסיעה עוצרת גם בתחנה אחרת (מבין תחנות ההתחלה האפשריות) שדורשת פחות הליכה,
     * ואפשר לצאת אליה לא מוקדם מבעבר - עולים שם.
     * בסוף הדרך: אם אותה נסיעה עוצרת גם בתחנה אחרת (מבין תחנות היעד האפשריות) שדורשת פחות הליכה
     * ולא מאחרת את ההגעה - יורדים שם.
     */
    private fun optimizeJourneyEnds(
        network: TransitNetwork,
        specs: MutableList<MutableLegSpec>,
        initialWalks: Map<Int, InitialWalk?>,
        destinationTargets: Map<Int, FinalWalk?>
    ) {
        if (specs.isEmpty()) return
        if (initialWalks.isNotEmpty()) {
            tidyFirstBoarding(network, specs.first(), initialWalks)
        }
        if (destinationTargets.isNotEmpty()) {
            tidyLastAlighting(network, specs.last(), destinationTargets)
        }
    }

    private fun tidyFirstBoarding(
        network: TransitNetwork,
        first: MutableLegSpec,
        initialWalks: Map<Int, InitialWalk?>
    ) {
        if (!initialWalks.containsKey(first.boardStopIdx)) return
        val pattern = network.patterns[first.patternId] ?: return
        val profile = network.profiles[pattern.profileIds[first.tripIndex]] ?: return

        val startDay = first.serviceDayOffset * 86400 + pattern.startSecs[first.tripIndex]
        val currentWalkSec = ((initialWalks[first.boardStopIdx]?.walkMinutes ?: 0L) * 60L).toInt()
        val currentDepartureSec = first.boardSec - currentWalkSec

        var bestSeq = -1
        var bestWalkSec = currentWalkSec
        var bestBoardSec = first.boardSec
        val maxSeq = minOf(
            first.alightSeq - 1,
            pattern.stopIndices.lastIndex,
            profile.depOffsets.lastIndex
        )
        for (seq in 0..maxSeq) {
            if (seq == first.boardSeq) continue
            if ((pattern.stopFlags[seq].toInt() and 1) == 0) continue
            val stopIdx = pattern.stopIndices[seq]
            if (!initialWalks.containsKey(stopIdx)) continue
            val walkSec = ((initialWalks[stopIdx]?.walkMinutes ?: 0L) * 60L).toInt()
            val boardSec = startDay + profile.depOffsets[seq]
            if (boardSec - walkSec < currentDepartureSec) continue
            val better = if (bestSeq < 0) {
                walkSec < currentWalkSec
            } else {
                walkSec < bestWalkSec || (walkSec == bestWalkSec && boardSec > bestBoardSec)
            }
            if (better) {
                bestSeq = seq
                bestWalkSec = walkSec
                bestBoardSec = boardSec
            }
        }

        if (bestSeq >= 0) {
            first.boardSeq = bestSeq
            first.boardStopIdx = pattern.stopIndices[bestSeq]
            first.boardSec = bestBoardSec
        }
    }

    private fun tidyLastAlighting(
        network: TransitNetwork,
        last: MutableLegSpec,
        destinationTargets: Map<Int, FinalWalk?>
    ) {
        if (!destinationTargets.containsKey(last.alightStopIdx)) return
        val pattern = network.patterns[last.patternId] ?: return
        val profile = network.profiles[pattern.profileIds[last.tripIndex]] ?: return

        val startDay = last.serviceDayOffset * 86400 + pattern.startSecs[last.tripIndex]
        val currentWalkSec = ((destinationTargets[last.alightStopIdx]?.walkMinutes ?: 0L) * 60L).toInt()
        val currentFinalSec = last.alightSec + currentWalkSec

        var bestSeq = -1
        var bestWalkSec = currentWalkSec
        var bestAlightSec = last.alightSec
        val maxSeq = minOf(pattern.stopIndices.lastIndex, profile.arrOffsets.lastIndex)
        for (seq in (last.boardSeq + 1)..maxSeq) {
            if (seq == last.alightSeq) continue
            if ((pattern.stopFlags[seq].toInt() and 2) == 0) continue
            val stopIdx = pattern.stopIndices[seq]
            if (!destinationTargets.containsKey(stopIdx)) continue
            val walkSec = ((destinationTargets[stopIdx]?.walkMinutes ?: 0L) * 60L).toInt()
            val alightSec = startDay + profile.arrOffsets[seq]
            if (alightSec + walkSec > currentFinalSec) continue
            val better = if (bestSeq < 0) {
                walkSec < currentWalkSec
            } else {
                walkSec < bestWalkSec || (walkSec == bestWalkSec && alightSec < bestAlightSec)
            }
            if (better) {
                bestSeq = seq
                bestWalkSec = walkSec
                bestAlightSec = alightSec
            }
        }

        if (bestSeq >= 0) {
            last.alightSeq = bestSeq
            last.alightStopIdx = pattern.stopIndices[bestSeq]
            last.alightSec = bestAlightSec
        }
    }

    private fun buildLegFromSpec(
        network: TransitNetwork,
        baseMidnight: LocalDateTime,
        spec: MutableLegSpec
    ): RouteLeg? {
        val pattern = network.patterns[spec.patternId] ?: return null
        val rIdx = pattern.routeIdx
        val hIdx = pattern.headsignIndices[spec.tripIndex]
        val headsign = if (hIdx in network.headsigns.indices) network.headsigns[hIdx] else ""
        val fromLat = network.stopLats[spec.boardStopIdx]
        val fromLon = network.stopLons[spec.boardStopIdx]
        val toLat = network.stopLats[spec.alightStopIdx]
        val toLon = network.stopLons[spec.alightStopIdx]

        return RouteLeg(
            tripId = "${spec.patternId}:${spec.tripIndex}",
            routeId = network.routeIds[rIdx],
            lineNumber = network.routeLineNumbers[rIdx],
            lineName = network.routeLineNames[rIdx],
            agencyName = network.routeAgencyNames[rIdx],
            headsign = headsign,
            fromStopId = network.stopIds[spec.boardStopIdx],
            fromStopName = network.stopNames[spec.boardStopIdx],
            fromLat = if (fromLat.isFinite()) fromLat else null,
            fromLon = if (fromLon.isFinite()) fromLon else null,
            toStopId = network.stopIds[spec.alightStopIdx],
            toStopName = network.stopNames[spec.alightStopIdx],
            toLat = if (toLat.isFinite()) toLat else null,
            toLon = if (toLon.isFinite()) toLon else null,
            departureAt = baseMidnight.plusSeconds(spec.boardSec.toLong()),
            arrivalAt = baseMidnight.plusSeconds(spec.alightSec.toLong()),
            isRail = network.routeIsRail[rIdx],
            isHeavyRail = network.routeIsHeavyRail[rIdx],
            fromStopCode = network.stopCodes[spec.boardStopIdx],
            toStopCode = network.stopCodes[spec.alightStopIdx]
        )
    }

    private fun reconstructJourney(
        network: TransitNetwork,
        baseDate: LocalDate,
        destStep: RaptorStep,
        initialWalksByStop: Map<Int, InitialWalk>,
        finalWalk: FinalWalk?,
        transferBufferSec: Int,
        maxTransferWaitSec: Int?,
        initialWalks: Map<Int, InitialWalk?> = emptyMap(),
        destinationTargets: Map<Int, FinalWalk?> = emptyMap()
    ): Journey? {
        val orderedSteps = ArrayList<RaptorStep>(10)
        var cur: RaptorStep? = destStep
        while (cur != null) {
            orderedSteps.add(cur)
            cur = cur.previous
        }
        if (orderedSteps.isEmpty()) return null
        orderedSteps.reverse()

        val baseMidnight = baseDate.atStartOfDay()
        val specs = ArrayList<MutableLegSpec>(6)
        val transferWalks = LinkedHashMap<Int, TransferWalk>()

        for (step in orderedSteps) {
            if (step.isWalkTransfer) {
                if (specs.isNotEmpty()) {
                    val mins = ((step.alightSec - step.boardSec) / 60L).coerceAtLeast(1L)
                    val dist = if (step.walkDistanceMeters > 0.0) step.walkDistanceMeters else (mins * 70.0)
                    transferWalks[specs.lastIndex] = buildTransferWalk(
                        network = network,
                        fromStopIdx = step.boardStopIdx,
                        toStopIdx = step.stopIdx,
                        distanceMeters = dist,
                        walkMinutes = mins
                    )
                }
                continue
            }
            if (step.patternId <= 0) continue

            val pattern = network.patterns[step.patternId] ?: return null
            val bSeq = findStopSeqInPattern(pattern, step.boardStopIdx, 0, pattern.stopIndices.lastIndex)
            val aSeq = if (bSeq >= 0) {
                findStopSeqInPattern(pattern, step.stopIdx, bSeq + 1, pattern.stopIndices.lastIndex)
            } else -1
            if (bSeq < 0 || aSeq <= bSeq) return null

            specs.add(
                MutableLegSpec(
                    patternId = step.patternId,
                    tripIndex = step.tripIndex,
                    serviceDayOffset = step.serviceDayOffset,
                    boardSeq = bSeq,
                    boardStopIdx = step.boardStopIdx,
                    boardSec = step.boardSec,
                    alightSeq = aSeq,
                    alightStopIdx = step.stopIdx,
                    alightSec = step.alightSec
                )
            )
        }

        if (specs.isEmpty()) return null

        optimizeSharedTransfers(
            network = network,
            specs = specs,
            transferWalks = transferWalks,
            transferBufferSec = transferBufferSec,
            maxTransferWaitSec = maxTransferWaitSec
        )

        optimizeJourneyEnds(
            network = network,
            specs = specs,
            initialWalks = initialWalks,
            destinationTargets = destinationTargets
        )

        val legs = ArrayList<RouteLeg>(specs.size)
        for (spec in specs) {
            val leg = buildLegFromSpec(network, baseMidnight, spec) ?: return null
            legs.add(leg)
        }

        val firstBoardIdx = specs.first().boardStopIdx
        val initialWalk = if (initialWalks.containsKey(firstBoardIdx)) {
            initialWalks[firstBoardIdx]
        } else {
            initialWalksByStop[firstBoardIdx]
        }
        val firstLeg = legs.first()
        val lastLeg = legs.last()
        val lastAlightStopIdx = specs.last().alightStopIdx
        val resolvedFinalWalk = if (destinationTargets.containsKey(lastAlightStopIdx)) {
            destinationTargets[lastAlightStopIdx]
        } else {
            finalWalk
        }

        val journeyDepartureAt = if (initialWalk != null) {
            firstLeg.departureAt.minusMinutes(initialWalk.walkMinutes)
        } else {
            firstLeg.departureAt
        }
        val finalArrivalAt = if (resolvedFinalWalk != null) {
            lastLeg.arrivalAt.plusMinutes(resolvedFinalWalk.walkMinutes)
        } else {
            lastLeg.arrivalAt
        }
        val duration = Duration.between(journeyDepartureAt, finalArrivalAt).toMinutes()
        if (duration < 0L || duration > MAX_JOURNEY_MINUTES) return null

        return Journey(
            legs = legs,
            departureAt = journeyDepartureAt,
            arrivalAt = finalArrivalAt,
            durationMinutes = duration,
            transfers = (legs.size - 1).coerceAtLeast(0),
            initialWalk = initialWalk,
            finalWalk = resolvedFinalWalk,
            transferWalks = transferWalks
        )
    }

    private fun reconstructArriveByJourney(
        network: TransitNetwork,
        baseDate: LocalDate,
        originStep: ReverseStep,
        initialWalk: InitialWalk?,
        destinationTargets: Map<Int, FinalWalk?>,
        transferBufferSec: Int,
        maxTransferWaitSec: Int?,
        initialWalks: Map<Int, InitialWalk?> = emptyMap()
    ): Journey? {
        val baseMidnight = baseDate.atStartOfDay()
        val specs = ArrayList<MutableLegSpec>(6)
        val transferWalks = LinkedHashMap<Int, TransferWalk>()

        var cur: ReverseStep? = originStep
        while (cur != null) {
            if (cur.isWalkTransfer) {
                if (specs.isNotEmpty()) {
                    val mins = ((cur.alightSec - cur.boardSec) / 60L).coerceAtLeast(1L)
                    val dist = if (cur.walkDistanceMeters > 0.0) cur.walkDistanceMeters else (mins * 70.0)
                    transferWalks[specs.lastIndex] = buildTransferWalk(
                        network = network,
                        fromStopIdx = cur.boardStopIdx,
                        toStopIdx = cur.alightStopIdx,
                        distanceMeters = dist,
                        walkMinutes = mins
                    )
                }
                cur = cur.next
                continue
            }
            if (cur.patternId > 0) {
                val pattern = network.patterns[cur.patternId] ?: return null
                val bSeq = findStopSeqInPattern(pattern, cur.boardStopIdx, 0, pattern.stopIndices.lastIndex)
                val aSeq = if (bSeq >= 0) {
                    findStopSeqInPattern(pattern, cur.alightStopIdx, bSeq + 1, pattern.stopIndices.lastIndex)
                } else -1
                if (bSeq < 0 || aSeq <= bSeq) return null

                specs.add(
                    MutableLegSpec(
                        patternId = cur.patternId,
                        tripIndex = cur.tripIndex,
                        serviceDayOffset = cur.serviceDayOffset,
                        boardSeq = bSeq,
                        boardStopIdx = cur.boardStopIdx,
                        boardSec = cur.boardSec,
                        alightSeq = aSeq,
                        alightStopIdx = cur.alightStopIdx,
                        alightSec = cur.alightSec
                    )
                )
            }
            cur = cur.next
        }

        if (specs.isEmpty()) return null

        optimizeSharedTransfers(
            network = network,
            specs = specs,
            transferWalks = transferWalks,
            transferBufferSec = transferBufferSec,
            maxTransferWaitSec = maxTransferWaitSec
        )

        optimizeJourneyEnds(
            network = network,
            specs = specs,
            initialWalks = initialWalks,
            destinationTargets = destinationTargets
        )

        val legs = ArrayList<RouteLeg>(specs.size)
        for (spec in specs) {
            val leg = buildLegFromSpec(network, baseMidnight, spec) ?: return null
            legs.add(leg)
        }

        val lastAlightIdx = specs.last().alightStopIdx
        val finalWalk = destinationTargets[lastAlightIdx]
        val firstLeg = legs.first()
        val lastLeg = legs.last()

        val firstBoardIdx = specs.first().boardStopIdx
        val resolvedInitialWalk = if (initialWalks.containsKey(firstBoardIdx)) {
            initialWalks[firstBoardIdx]
        } else {
            initialWalk
        }

        val journeyDepartureAt = if (resolvedInitialWalk != null) {
            firstLeg.departureAt.minusMinutes(resolvedInitialWalk.walkMinutes)
        } else {
            firstLeg.departureAt
        }
        val finalArrivalAt = if (finalWalk != null) {
            lastLeg.arrivalAt.plusMinutes(finalWalk.walkMinutes)
        } else {
            lastLeg.arrivalAt
        }
        val duration = Duration.between(journeyDepartureAt, finalArrivalAt).toMinutes()
        if (duration < 0L || duration > MAX_JOURNEY_MINUTES) return null

        return Journey(
            legs = legs,
            departureAt = journeyDepartureAt,
            arrivalAt = finalArrivalAt,
            durationMinutes = duration,
            transfers = (legs.size - 1).coerceAtLeast(0),
            initialWalk = resolvedInitialWalk,
            finalWalk = finalWalk,
            transferWalks = transferWalks
        )
    }
}
