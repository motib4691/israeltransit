
package il.co.israeltransit.offline.routing

import android.database.sqlite.SQLiteDatabase
import il.co.israeltransit.offline.RouteSortPreference
import il.co.israeltransit.offline.TransitModePreference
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
    companion object {
        const val MAX_ALLOWED_TRANSFERS = 5
        private const val MAX_JOURNEY_MINUTES = 720L
        const val DEFAULT_MINIMUM_TRANSFER_MINUTES = 2L
        const val MAX_WALK_TRANSFER_DISTANCE_METERS = 450.0
        const val MAX_TRANSFER_WALK_MINUTES = 6L
        private const val WALK_URBAN_DETOUR_FACTOR = 1.25
        const val MAX_ENDPOINT_WALK_METERS = 900.0
        const val FALLBACK_ENDPOINT_WALK_METERS = 1500.0
        const val EXTENDED_ENDPOINT_WALK_METERS = 2200.0
        private const val MAX_WALK_ONLY_AIR_METERS = 950.0
        private const val MAX_WALK_ONLY_MINUTES = 15L
        private const val MAX_ENDPOINT_CANDIDATES = 10
        private const val CITY_TO_CITY_MAX_RESULTS = 10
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
        val isHeavyRail: Boolean = false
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
        val walkMinutes: Long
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
        val walkMinutes: Long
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
        val walkMinutes: Long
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

            val sorted = candidates
                .sortedWith(compareBy<TransferNeighbor> { it.walkMinutes }.thenBy { it.distanceMeters })
                .take(8)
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
            SELECT stop_idx, stop_id, COALESCE(stop_name, ''), stop_lat, stop_lon, $parentSql, $descSql
            FROM stops
            """.trimIndent(),
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val idx = cursor.getInt(0)
                if (idx !in 0 until stopCount) continue
                val sId = cursor.getString(1) ?: ""
                val sName = cursor.getString(2) ?: ""
                val lat = if (cursor.isNull(3)) Double.NaN else cursor.getDouble(3)
                val lon = if (cursor.isNull(4)) Double.NaN else cursor.getDouble(4)
                val parent = cursor.getString(5) ?: ""
                val desc = cursor.getString(6) ?: ""

                stopIds[idx] = sId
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

    private fun findStopsNearCoordinate(
        network: TransitNetwork,
        latitude: Double,
        longitude: Double,
        maxDistanceMeters: Double,
        maxCount: Int,
        requirePickup: Boolean = false,
        requireDropOff: Boolean = false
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

        return candidates.sortedBy { it.distanceMeters }.take(maxCount)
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
    ): Pair<String, String> {
        return when (endpoint) {
            is RouteEndpoint.Location -> "coord:${endpoint.latitude},${endpoint.longitude}" to endpoint.name
            is RouteEndpoint.Stop -> {
                val idx = network.stopIdToIdx[endpoint.stopId]
                val label = endpoint.name.ifBlank { if (idx != null) network.stopNames[idx] else endpoint.stopId }
                endpoint.stopId to label
            }
            is RouteEndpoint.StopGroup -> {
                val firstId = endpoint.stopIds.firstOrNull().orEmpty()
                val idx = network.stopIdToIdx[firstId]
                val label = endpoint.name.ifBlank { if (idx != null) network.stopNames[idx] else firstId }
                firstId to label
            }
            is RouteEndpoint.City -> "city:${endpoint.cityName}" to endpoint.cityName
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

        val (_, originName) = resolveEndpointDisplayInfo(network, origin)
        val (destId, destName) = resolveEndpointDisplayInfo(network, destination)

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
                walkMinutes = estimatedMins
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
            return SearchResult(emptyList(), "יש לבחור תחנת מוצא ותחנת יעד.")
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
                return SearchResult(emptyList(), "יש לבחור תחנת מוצא ותחנת יעד.")
            }
            if (origin.stopId == destination.stopId) {
                return SearchResult(emptyList(), "תחנת המוצא ותחנת היעד זהות.")
            }
        }

        if (origin is RouteEndpoint.Location && destination is RouteEndpoint.Location) {
            val directDist = calculateDistanceMeters(
                origin.latitude, origin.longitude,
                destination.latitude, destination.longitude
            )
            if (directDist != null && directDist < 20.0) {
                return SearchResult(emptyList(), "כתובת המוצא וכתובת היעד זהות.")
            }
        }

        if (maxTransfers !in 0..MAX_ALLOWED_TRANSFERS) {
            return SearchResult(emptyList(), "מספר ההחלפות המבוקש אינו תקין (0 עד $MAX_ALLOWED_TRANSFERS).")
        }

        if (maxResults !in 1..20) {
            return SearchResult(emptyList(), "מספר התוצאות המבוקש אינו תקין.")
        }

        if (isCancelled()) return SearchResult(emptyList())

        val effectiveMaxTransfers = maxTransfers.coerceIn(0, MAX_ALLOWED_TRANSFERS)
        val effectiveBufferSec = (minimumTransferMinutes.coerceAtLeast(1L) * 60L).toInt()
        val effectiveMaxWaitSec = maxTransferWaitMinutes?.takeIf { it >= minimumTransferMinutes }?.let { (it * 60L).toInt() }

        val network = try {
            getOrLoadNetwork()
        } catch (_: OutOfMemoryError) {
            return SearchResult(emptyList(), "אין מספיק זיכרון פנוי במכשיר לטעינת נתוני המסלולים. נסה לסגור אפליקציות אחרות ולנסות שוב.")
        } catch (e: Exception) {
            return SearchResult(emptyList(), "אירעה שגיאה בטעינת נתוני המסלולים: " + (e.message ?: "שגיאה לא ידועה"))
        } ?: return SearchResult(emptyList(), "לא נמצא מסד נתונים. יש לייבא תחילה את קובץ הנתונים במסך עדכון נתונים.")

        if (network.patterns.isEmpty()) {
            return SearchResult(emptyList(), "לא נמצאו נתוני מסלולים במאגר. יש לייבא קובץ נתונים תקין.")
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
                        "התחנה שנבחרה נמצאת בתוך ${origin.cityName}. בתכנון לפי עיר יש לבחור תחנה בעיר אחרת."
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
                        "התחנה שנבחרה נמצאת בתוך ${destination.cityName}. בתכנון לפי עיר יש לבחור תחנה בעיר אחרת."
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
                val msg = if (originIsCity) "לא נמצאו תחנות פעילות בעיר המוצא שנבחרה." else "תחנת המוצא אינה מופיעה במסלולי התחבורה."
                return SearchResult(emptyList(), msg)
            }

            val destStopIndices = when (destination) {
                is RouteEndpoint.Stop -> resolveStopIndices(network, listOf(destination.stopId))
                is RouteEndpoint.StopGroup -> resolveStopIndices(network, destination.stopIds)
                is RouteEndpoint.City -> network.getCityStopIndices(network.resolveCanonicalCityNorm(destination.cityName)).toList()
                is RouteEndpoint.Location -> emptyList()
            }

            if (destination !is RouteEndpoint.Location && destStopIndices.isEmpty()) {
                val msg = if (destIsCity) "לא נמצאו תחנות פעילות בעיר היעד שנבחרה." else "תחנת היעד אינה מופיעה במסלולי התחבורה."
                return SearchResult(emptyList(), msg)
            }

            if (origin !is RouteEndpoint.Location && destination !is RouteEndpoint.Location) {
                val originSet = originStopIndices.toHashSet()
                if (destStopIndices.any { it in originSet }) {
                    return SearchResult(emptyList(), "תחנת המוצא ותחנת היעד זהות.")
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
                    MAX_ENDPOINT_CANDIDATES,
                    requirePickup = true
                )
                if (nearbyOrigin.size < 3) {
                    nearbyOrigin = findStopsNearCoordinate(
                        network,
                        origin.latitude,
                        origin.longitude,
                        maxOf(origin.maxWalkMeters, FALLBACK_ENDPOINT_WALK_METERS),
                        MAX_ENDPOINT_CANDIDATES,
                        requirePickup = true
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
                            maxTransferWaitSec = null,
                            maxResults = 1,
                            isCancelled = isCancelled
                        )
                        return SearchResult(refinedWalk.ifEmpty { listOf(walkOnlyCandidate) })
                    }
                    return SearchResult(emptyList(), "לא נמצאו תחנות תחבורה ציבורית בקרבת כתובת המוצא.")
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
                        walkMinutes = estMins
                    )
                }
            } else {
                for (idx in originStopIndices) {
                    initialWalks[idx] = null
                }
            }

            val destinationTargets = HashMap<Int, FinalWalk?>()
            if (destination is RouteEndpoint.Location) {
                var nearbyDest = findStopsNearCoordinate(
                    network,
                    destination.latitude,
                    destination.longitude,
                    destination.maxWalkMeters,
                    MAX_ENDPOINT_CANDIDATES,
                    requireDropOff = true
                )
                if (nearbyDest.size < 3) {
                    nearbyDest = findStopsNearCoordinate(
                        network,
                        destination.latitude,
                        destination.longitude,
                        maxOf(destination.maxWalkMeters, FALLBACK_ENDPOINT_WALK_METERS),
                        MAX_ENDPOINT_CANDIDATES,
                        requireDropOff = true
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
                            maxTransferWaitSec = null,
                            maxResults = 1,
                            isCancelled = isCancelled
                        )
                        return SearchResult(refinedWalk.ifEmpty { listOf(walkOnlyCandidate) })
                    }
                    return SearchResult(emptyList(), "לא נמצאו תחנות תחבורה ציבורית בקרבת כתובת היעד.")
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
                        walkMinutes = estMins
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
                                    walkMinutes = neighbor.walkMinutes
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
                    initialSeeds = initialSeeds,
                    destinationTargets = destinationTargets,
                    maxTransfers = effectiveMaxTransfers,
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
            SearchResult(emptyList(), "אין מספיק זיכרון פנוי במכשיר לחישוב המסלול. נסה לסגור אפליקציות אחרות ולנסות שוב.")
        } catch (e: Exception) {
            SearchResult(emptyList(), "אירעה שגיאה בחישוב המסלול: " + (e.message ?: "שגיאה לא ידועה"))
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
            return SearchResult(emptyList(), "לא ניתן לזהות את העיר שנבחרה.")
        }
        if (normA == normB) {
            return SearchResult(emptyList(), "עיר המוצא ועיר היעד זהות.")
        }

        val stopsA = network.getCityStopIndices(normA)
        val stopsB = network.getCityStopIndices(normB)
        if (stopsA.isEmpty() || stopsB.isEmpty()) {
            return SearchResult(emptyList(), "לא נמצאו תחנות תחבורה ציבורית בערים שנבחרו.")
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
            val msg = if (busOnly) {
                "לא נמצאו קווי אוטובוס ישירים מ$originCity אל $destinationCity."
            } else {
                "לא נמצאו קווים ישירים מ$originCity אל $destinationCity."
            }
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
                            isHeavyRail = network.routeIsHeavyRail[rIdx]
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
                SearchResult(emptyList(), "לא נמצאו נסיעות ישירות מ$originCity אל $destinationCity במועד המבוקש.")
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
                SearchResult(emptyList(), "לא נמצאו נסיעות ישירות מ$originCity אל $destinationCity.")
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
        initialSeeds: Map<Int, Pair<Int, InitialWalk?>>,
        destinationTargets: Map<Int, FinalWalk?>,
        maxTransfers: Int,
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

        // גל 0 ראשי מזמן הבסיס (חלון עלייה ראשוני של 4 שעות עם הרחבה אוטומטית ל-12 שעות בעת הצורך)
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

        // גלי גיוון חסומים לפי זמן ההגעה הטוב ביותר של גל 0
        for (divRound in 0 until 2) {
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

        var waveShiftSec = if (earliestJourneyDepSec < Int.MAX_VALUE) {
            (earliestJourneyDepSec - baseDepSec + 60).coerceAtLeast(60)
        } else 0

        val maxEndAbsoluteSec = baseDepSec + (MAX_JOURNEY_MINUTES * 60L).toInt()
        val maxTimeWaves = if (maxResults > 1) 4 else 0
        for (wave in 0 until maxTimeWaves) {
            if (isCancelled()) return SearchResult(emptyList())
            if (waveShiftSec <= 0) break
            if (rawCandidates.size >= maxResults + 2) {
                val quickPrunedCount = filterAndPruneJourneys(
                    candidates = rawCandidates,
                    directEndpointsAirDist = directEndpointsAirDist,
                    isArriveBy = false
                ).size
                if (quickPrunedCount >= maxResults) break
            }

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
            isArriveBy = false
        )

        val candidatesWithWalkOnly = if (walkOnlyCandidate != null) {
            prunedTransit + walkOnlyCandidate
        } else {
            prunedTransit
        }

        val refinedCandidates = refineJourneysWithGraphHopper(
            journeys = candidatesWithWalkOnly,
            maxTransferWaitSec = maxTransferWaitSec,
            maxResults = maxResults,
            routeSortPreference = routeSortPreference,
            preferTrain = preferTrain,
            isArriveBy = false,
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
                busOnly -> "לא נמצא מסלול מתאים באוטובוסים בלבד במועד המבוקש."
                maxTransferWaitSec != null -> "לא נמצא מסלול מתאים במגבלת זמן ההמתנה המקסימלית בהחלפה. ניתן להרחיב או לכבות אותה במסך ההגדרות."
                maxTransfers == 0 -> "לא נמצאו קווים ישירים מתאימים. אפשר לאפשר החלפות במסך ההגדרות."
                !allowWalkingTransfers -> "לא נמצא מסלול מתאים ללא הליכה בין תחנות (עד $maxTransfers החלפות). באפשרותך לאפשר הליכה בהגדרות."
                else -> "לא נמצא מסלול מתאים במועד המבוקש (עד $maxTransfers החלפות)."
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
        val dayOffsets = intArrayOf(-1, 0, 1)
        val activeServicesByOffset = Array(dayOffsets.size) { i ->
            network.getActiveServicesFor(baseDate.plusDays(dayOffsets[i].toLong()))
        }

        val rawCandidates = ArrayList<Journey>(maxResults * 3)
        val seenKeys = HashSet<String>()

        var waveShiftSec = 0
        val maxWaves = if (maxResults > 1) 4 else 1

        for (wave in 0 until maxWaves) {
            if (isCancelled()) return SearchResult(emptyList())
            val effectiveTarget = targetArrSec - waveShiftSec
            val round1WindowFloor = effectiveTarget - (4 * 3600)
            var waveJourneys = runSingleArriveByWave(
                network = network,
                baseDate = baseDate,
                targetArrSec = targetArrSec,
                waveShiftSec = waveShiftSec,
                dayOffsets = dayOffsets,
                activeServicesByOffset = activeServicesByOffset,
                initialWalks = initialWalks,
                destinationTargets = destinationTargets,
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

            if (wave == 0) {
                val latestDepSec = waveJourneys.maxOfOrNull {
                    Duration.between(baseMidnight, it.departureAt).seconds.toInt()
                } ?: NEG_INF_SEC
                if (waveJourneys.isEmpty() || latestDepSec - 2700 < round1WindowFloor) {
                    waveJourneys = runSingleArriveByWave(
                        network = network,
                        baseDate = baseDate,
                        targetArrSec = targetArrSec,
                        waveShiftSec = waveShiftSec,
                        dayOffsets = dayOffsets,
                        activeServicesByOffset = activeServicesByOffset,
                        initialWalks = initialWalks,
                        destinationTargets = destinationTargets,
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
            } else if (waveJourneys.isEmpty() && round1WindowFloor > effectiveTarget - (MAX_JOURNEY_MINUTES * 60L).toInt()) {
                waveJourneys = runSingleArriveByWave(
                    network = network,
                    baseDate = baseDate,
                    targetArrSec = targetArrSec,
                    waveShiftSec = waveShiftSec,
                    dayOffsets = dayOffsets,
                    activeServicesByOffset = activeServicesByOffset,
                    initialWalks = initialWalks,
                    destinationTargets = destinationTargets,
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

            var latestLastLegArrSec = Int.MIN_VALUE
            var addedThisWave = 0
            for (journey in waveJourneys) {
                val arrSec = Duration.between(baseMidnight, journey.arrivalAt).seconds.toInt()
                if (arrSec > latestLastLegArrSec) {
                    latestLastLegArrSec = arrSec
                }
                val key = if (dedupeByTrip) {
                    journey.legs.joinToString("|") { "${it.tripId}@${it.departureAt}" }
                } else {
                    journeyKey(journey)
                }
                if (seenKeys.add(key)) {
                    rawCandidates.add(journey)
                    addedThisWave++
                }
            }

            if (rawCandidates.size >= maxResults + 2) {
                val quickPrunedCount = filterAndPruneJourneys(
                    candidates = rawCandidates,
                    directEndpointsAirDist = directEndpointsAirDist,
                    isArriveBy = true
                ).size
                if (quickPrunedCount >= maxResults) break
            }
            if (latestLastLegArrSec == Int.MIN_VALUE) break
            val nextShift = (targetArrSec - latestLastLegArrSec) + 60
            if (nextShift <= waveShiftSec || (addedThisWave == 0 && wave > 0)) break
            waveShiftSec = nextShift
        }

        if (isCancelled()) return SearchResult(emptyList())

        val prunedTransit = filterAndPruneJourneys(
            candidates = rawCandidates,
            directEndpointsAirDist = directEndpointsAirDist,
            isArriveBy = true
        )

        val candidatesWithWalkOnly = if (walkOnlyCandidate != null) {
            prunedTransit + walkOnlyCandidate
        } else {
            prunedTransit
        }

        if (candidatesWithWalkOnly.isNotEmpty()) {
            val refined = refineJourneysWithGraphHopper(
                journeys = candidatesWithWalkOnly,
                maxTransferWaitSec = maxTransferWaitSec,
                maxResults = maxResults,
                routeSortPreference = routeSortPreference,
                preferTrain = preferTrain,
                isArriveBy = true,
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

        val now = nowIsrael()
        val fallbackStart = maxOf(now, targetArrivalTime.minusHours(3))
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
            initialSeeds = fallbackSeeds,
            destinationTargets = destinationTargets,
            maxTransfers = maxTransfers,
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
     * עידון מסלולי ההליכה (הליכה למוצא, החלפות והליכה ליעד) בעזרת GraphHopper על המועמדים המובילים.
     */
    private fun refineJourneysWithGraphHopper(
        journeys: List<Journey>,
        maxTransferWaitSec: Int?,
        maxResults: Int = journeys.size,
        routeSortPreference: RouteSortPreference = RouteSortPreference.DEFAULT,
        preferTrain: Boolean = false,
        isArriveBy: Boolean = false,
        isCancelled: () -> Boolean = { false }
    ): List<Journey> {
        val router = walkingRouter ?: return journeys
        if (!router.isAvailable() || journeys.isEmpty()) return journeys

        val ordered = if (journeys.size > maxResults * 2 + 2) {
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

        val minRefineCheck = minOf(ordered.size, maxResults * 2 + 2)
        val stopRefineGoal = maxResults + 3

        val walkCache = HashMap<String, Pair<Double, Long>?>()
        val result = ArrayList<Journey>(minOf(ordered.size, stopRefineGoal + 2))

        fun lookupRealWalk(
            cacheKey: String,
            fLat: Double?,
            fLon: Double?,
            tLat: Double?,
            tLon: Double?
        ): Pair<Double, Long>? {
            if (fLat == null || fLon == null || tLat == null || tLon == null) return null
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
            if (idx >= minRefineCheck && result.size >= stopRefineGoal) break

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
                    updatedInitial.toLon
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
                    tw.toLon
                )
                if (real != null) {
                    val (realDist, realMins) = real
                    if (trIdx < journey.legs.lastIndex) {
                        val legA = journey.legs[trIdx]
                        val legB = journey.legs[trIdx + 1]
                        val gapMinutes = Duration.between(legA.arrivalAt, legB.departureAt).toMinutes()
                        if (realMins > gapMinutes) {
                            valid = false
                            break
                        }
                        if (maxTransferWaitSec != null && gapMinutes * 60L > maxTransferWaitSec) {
                            valid = false
                            break
                        }
                    }
                    updatedTransfers[trIdx] = tw.copy(distanceMeters = realDist, walkMinutes = realMins)
                } else {
                    updatedTransfers[trIdx] = tw
                }
            }

            if (!valid) continue

            if (updatedFinal != null) {
                val realFinal = lookupRealWalk(
                    "fin:${updatedFinal.fromStopId}>${updatedFinal.toLat},${updatedFinal.toLon}",
                    updatedFinal.fromLat,
                    updatedFinal.fromLon,
                    updatedFinal.toLat,
                    updatedFinal.toLon
                )
                if (realFinal != null) {
                    updatedFinal = updatedFinal.copy(
                        distanceMeters = realFinal.first,
                        walkMinutes = realFinal.second
                    )
                }
            }

            if (journey.legs.isEmpty()) {
                val walkMins = updatedInitial?.walkMinutes ?: journey.durationMinutes
                val newArr = journey.departureAt.plusMinutes(walkMins)
                result.add(
                    journey.copy(
                        arrivalAt = newArr,
                        durationMinutes = walkMins,
                        initialWalk = updatedInitial
                    )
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
                result.add(
                    journey.copy(
                        departureAt = newDep,
                        arrivalAt = newArr,
                        durationMinutes = newDuration,
                        initialWalk = updatedInitial,
                        finalWalk = updatedFinal,
                        transferWalks = if (updatedTransfers.isEmpty()) journey.transferWalks else updatedTransfers
                    )
                )
            }
        }
        return result
    }

    /**
     * שכבת סינון ובקרת איכות:
     * 1. מניעת ירידה מוקדמת + הליכה באותה נסיעה/קו.
     * 2. תמיכה בהחלפה בין קווי רכבת שונים גם כשמספר הקו ריק.
     * 3. סינון עיקופים קיצוניים ומסלולים נשלטים.
     */
    private fun filterAndPruneJourneys(
        candidates: List<Journey>,
        directEndpointsAirDist: Double?,
        isArriveBy: Boolean
    ): List<Journey> {
        if (candidates.isEmpty()) return emptyList()

        // 1. מניעת חזרה לאותו קו/תחנה בתוך מסלול בודד (תוך מתן אפשרות להחלפה בין קווי רכבת שונים כשמספר הקו ריק)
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
                val distBack = calculateDistanceMeters(
                    originLat, originLon,
                    journey.legs[i].fromLat, journey.legs[i].fromLon
                )
                if (distBack != null && distBack < 80.0) return@filter false
            }
            true
        }

        val working = saneJourneys.ifEmpty { candidates }

        // 2. ביטול ירידה מוקדמת + הליכה באותה נסיעה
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
            if (j.legs.isEmpty()) return@filter true
            if (j.finalWalk == null) return@filter true
            val tupleKey = j.legs.joinToString("|") { "${it.routeId}@${it.legsDepKey()}" }
            val directMatches = directRouteTuples[tupleKey] ?: return@filter true
            directMatches.none { direct ->
                !direct.arrivalAt.isAfter(j.arrivalAt.plusMinutes(4))
            }
        }

        val pool = withoutSameLineEarlyAlight.ifEmpty { withoutEarlyWalkDuplicates }
        val minDuration = pool.minOf { it.durationMinutes }
        val directWalkMinutes = directEndpointsAirDist
            ?.takeIf { it <= 3500.0 }
            ?.let { estimateWalkingMinutes(it * WALK_URBAN_DETOUR_FACTOR) }

        val filtered = pool.filter { j ->
            if (j.legs.isEmpty()) return@filter true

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
                if (legDistSum > directEndpointsAirDist * 3.2 + 2500.0 && pool.any { it.transfers < j.transfers || it.durationMinutes < j.durationMinutes }) {
                    return@filter false
                }
            }

            val strictlyDominated = pool.any { better ->
                better !== j &&
                    better.legs.isNotEmpty() &&
                    better.transfers <= j.transfers &&
                    !better.departureAt.isBefore(j.departureAt) &&
                    !better.arrivalAt.isAfter(j.arrivalAt) &&
                    totalWalkMinutesOf(better) <= totalWalkMinutesOf(j) + 2L &&
                    (better.arrivalAt.isBefore(j.arrivalAt) ||
                        better.departureAt.isAfter(j.departureAt) ||
                        better.transfers < j.transfers)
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
            val excessWalk = if (j.legs.isEmpty()) 0L else (walkMins - 8L).coerceAtLeast(0L)
            val usesRail = j.legs.any { it.isRail }
            val railBonus = if (preferTrain && usesRail) 7.0 else 0.0
            val walkOnlyPenalty = if (j.legs.isEmpty() && j.durationMinutes > 12L) 4.0 else 0.0

            return when (preference) {
                RouteSortPreference.EARLIEST_ARRIVAL -> {
                    if (isArriveBy) {
                        val depGap = Duration.between(j.departureAt, latestDeparture).toMinutes().toDouble()
                        depGap + (j.transfers * 0.5) - (if (preferTrain && usesRail) 3.0 else 0.0) + walkOnlyPenalty
                    } else {
                        val arrGap = Duration.between(earliestArrival, j.arrivalAt).toMinutes().toDouble()
                        arrGap + (j.transfers * 0.5) - (if (preferTrain && usesRail) 5.0 else 0.0) + walkOnlyPenalty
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
                        (j.transfers * 4.0) +
                        (excessWalk * 0.6) -
                        railBonus +
                        walkOnlyPenalty
                }
                RouteSortPreference.DIRECT -> {
                    val timeGap = if (isArriveBy) {
                        Duration.between(j.departureAt, latestDeparture).toMinutes().toDouble()
                    } else {
                        Duration.between(earliestArrival, j.arrivalAt).toMinutes().toDouble()
                    }
                    (j.transfers * 35.0) + timeGap + (excessWalk * 0.7) - (railBonus * 0.5) + walkOnlyPenalty
                }
                RouteSortPreference.DEFAULT -> {
                    val timeGap = if (isArriveBy) {
                        Duration.between(j.departureAt, latestDeparture).toMinutes().toDouble()
                    } else {
                        Duration.between(earliestArrival, j.arrivalAt).toMinutes().toDouble()
                    }
                    timeGap + (j.transfers * 3.0) + (excessWalk * 0.5) - railBonus + walkOnlyPenalty
                }
            }
        }

        val sortedAll = journeys.sortedWith(
            compareBy<Journey>(
                { if (isInRelevanceWindow(it)) 0 else 1 },
                { sortKey(it) },
                { if (isArriveBy) -Duration.between(earliestDeparture, it.departureAt).toMinutes() else Duration.between(earliestArrival, it.arrivalAt).toMinutes() },
                { it.transfers },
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

            var activePatternCount = 0
            for (i in 0 until markedCount) {
                val sIdx = markedList[i]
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

            val globalCutoffSec = minOf(
                maxEndSec,
                if (bestDestFinalSec < INF_SEC) bestDestFinalSec + 2700 else INF_SEC
            )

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
                                    val limitTrip = minOf(
                                        if (activeTripIdx >= 0) activeTripIdx else pattern.tripCount,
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
                                    val limitTrip = minOf(
                                        if (activeRailTripIdx >= 0) activeRailTripIdx else pattern.tripCount,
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
                    if (stepAtS != null && arrAtS < bestDestFinalSec + 2700) {
                        for (neighbor in network.getTransferNeighbors(sIdx)) {
                            if (!network.stopHasAnyPickup[neighbor.stopIdx]) continue
                            if (hasCityRestriction && !isTransferStopAllowed(network, neighbor.stopIdx, blockedTransferCityNorm, allowedTransferCityNorm)) {
                                continue
                            }
                            val walkArr = arrAtS + (neighbor.walkMinutes * 60L).toInt()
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
                        if (stepAtS != null && arrAtS < bestDestFinalSec + 2700) {
                            for (neighbor in network.getTransferNeighbors(sIdx)) {
                                if (!network.stopHasAnyPickup[neighbor.stopIdx]) continue
                                if (hasCityRestriction && !isTransferStopAllowed(network, neighbor.stopIdx, blockedTransferCityNorm, allowedTransferCityNorm)) {
                                    continue
                                }
                                val walkArr = arrAtS + (neighbor.walkMinutes * 60L).toInt()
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

        return roundDestSteps.mapNotNull { (step, finalWalk) ->
            reconstructJourney(network, baseDate, step, initialWalksByStop, finalWalk)
        }
    }

    private fun runSingleArriveByWave(
        network: TransitNetwork,
        baseDate: LocalDate,
        targetArrSec: Int,
        waveShiftSec: Int,
        dayOffsets: IntArray,
        activeServicesByOffset: Array<BooleanArray>,
        initialWalks: Map<Int, InitialWalk?>,
        destinationTargets: Map<Int, FinalWalk?>,
        maxTransfers: Int,
        transferBufferSec: Int,
        maxTransferWaitSec: Int?,
        allowWalkingTransfers: Boolean,
        busOnly: Boolean,
        preferTrain: Boolean,
        blockedTransferCityNorm: String = "",
        allowedTransferCityNorm: String = "",
        round1MinAlightSec: Int? = null,
        isCancelled: () -> Boolean = { false }
    ): List<Journey> {
        val stopCount = network.stopCount
        val effectiveTargetSec = targetArrSec - waveShiftSec
        val minStartSec = effectiveTargetSec - (MAX_JOURNEY_MINUTES * 60L).toInt()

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

            var activePatternCount = 0
            for (i in 0 until markedCount) {
                val sIdx = markedList[i]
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

            val globalFloorSec = maxOf(
                minStartSec,
                if (bestOriginDepSec > NEG_INF_SEC) bestOriginDepSec - 2700 else NEG_INF_SEC
            )

            for (pIdx in 0 until activePatternCount) {
                val patternId = activePatternsQueue[pIdx]
                activePatternMark[patternId] = false
                if ((pIdx and 63) == 0 && isCancelled()) return emptyList()

                val pattern = network.patterns[patternId] ?: continue
                val routeIsRail = network.routeIsRail[pattern.routeIdx]
                if (busOnly && routeIsRail) continue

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
                                    val stopAtTrip = maxOf(
                                        firstActive,
                                        if (activeTripIdx >= 0) activeTripIdx + 1 else 0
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
                                    val stopAtTrip = maxOf(
                                        firstActive,
                                        if (activeRailTripIdx >= 0) activeRailTripIdx + 1 else 0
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
                    if (stepAtS != null && depAtS > bestOriginDepSec - 2700) {
                        for (neighbor in network.getTransferNeighbors(sIdx)) {
                            if (!network.stopHasAnyDropOff[neighbor.stopIdx]) continue
                            if (hasCityRestriction && !isTransferStopAllowed(network, neighbor.stopIdx, blockedTransferCityNorm, allowedTransferCityNorm)) {
                                continue
                            }
                            val walkDep = depAtS - (neighbor.walkMinutes * 60L).toInt()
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
                        if (stepAtS != null && depAtS > bestOriginDepSec - 2700) {
                            for (neighbor in network.getTransferNeighbors(sIdx)) {
                                if (!network.stopHasAnyDropOff[neighbor.stopIdx]) continue
                                if (hasCityRestriction && !isTransferStopAllowed(network, neighbor.stopIdx, blockedTransferCityNorm, allowedTransferCityNorm)) {
                                    continue
                                }
                                val walkDep = depAtS - (neighbor.walkMinutes * 60L).toInt()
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
            reconstructArriveByJourney(network, baseDate, step, initialWalk, destinationTargets)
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
            walkMinutes = walkMinutes
        )
    }

    private fun reconstructJourney(
        network: TransitNetwork,
        baseDate: LocalDate,
        destStep: RaptorStep,
        initialWalksByStop: Map<Int, InitialWalk>,
        finalWalk: FinalWalk?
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
        val legs = ArrayList<RouteLeg>(orderedSteps.size)
        val transferWalks = LinkedHashMap<Int, TransferWalk>()
        val transitSteps = ArrayList<RaptorStep>(6)

        for (step in orderedSteps) {
            if (step.isWalkTransfer) {
                if (legs.isNotEmpty()) {
                    val mins = ((step.alightSec - step.boardSec) / 60L).coerceAtLeast(1L)
                    val dist = if (step.walkDistanceMeters > 0.0) step.walkDistanceMeters else (mins * 70.0)
                    transferWalks[legs.lastIndex] = buildTransferWalk(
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
            val rIdx = pattern.routeIdx
            val hIdx = pattern.headsignIndices[step.tripIndex]
            val headsign = if (hIdx in network.headsigns.indices) network.headsigns[hIdx] else ""
            val fromLat = network.stopLats[step.boardStopIdx]
            val fromLon = network.stopLons[step.boardStopIdx]
            val toLat = network.stopLats[step.stopIdx]
            val toLon = network.stopLons[step.stopIdx]

            transitSteps.add(step)
            legs.add(
                RouteLeg(
                    tripId = "${step.patternId}:${step.tripIndex}",
                    routeId = network.routeIds[rIdx],
                    lineNumber = network.routeLineNumbers[rIdx],
                    lineName = network.routeLineNames[rIdx],
                    agencyName = network.routeAgencyNames[rIdx],
                    headsign = headsign,
                    fromStopId = network.stopIds[step.boardStopIdx],
                    fromStopName = network.stopNames[step.boardStopIdx],
                    fromLat = if (fromLat.isFinite()) fromLat else null,
                    fromLon = if (fromLon.isFinite()) fromLon else null,
                    toStopId = network.stopIds[step.stopIdx],
                    toStopName = network.stopNames[step.stopIdx],
                    toLat = if (toLat.isFinite()) toLat else null,
                    toLon = if (toLon.isFinite()) toLon else null,
                    departureAt = baseMidnight.plusSeconds(step.boardSec.toLong()),
                    arrivalAt = baseMidnight.plusSeconds(step.alightSec.toLong()),
                    isRail = network.routeIsRail[rIdx],
                    isHeavyRail = network.routeIsHeavyRail[rIdx]
                )
            )
        }

        if (legs.isEmpty()) return null

        val firstBoardIdx = transitSteps.first().boardStopIdx
        val initialWalk = initialWalksByStop[firstBoardIdx]
        val firstLeg = legs.first()
        val lastLeg = legs.last()

        val journeyDepartureAt = if (initialWalk != null) {
            firstLeg.departureAt.minusMinutes(initialWalk.walkMinutes)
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
            initialWalk = initialWalk,
            finalWalk = finalWalk,
            transferWalks = transferWalks
        )
    }

    private fun reconstructArriveByJourney(
        network: TransitNetwork,
        baseDate: LocalDate,
        originStep: ReverseStep,
        initialWalk: InitialWalk?,
        destinationTargets: Map<Int, FinalWalk?>
    ): Journey? {
        val baseMidnight = baseDate.atStartOfDay()
        val legs = ArrayList<RouteLeg>(6)
        val transferWalks = LinkedHashMap<Int, TransferWalk>()
        val transitSteps = ArrayList<ReverseStep>(6)

        var cur: ReverseStep? = originStep
        while (cur != null) {
            if (cur.isWalkTransfer) {
                if (legs.isNotEmpty()) {
                    val mins = ((cur.alightSec - cur.boardSec) / 60L).coerceAtLeast(1L)
                    val dist = if (cur.walkDistanceMeters > 0.0) cur.walkDistanceMeters else (mins * 70.0)
                    transferWalks[legs.lastIndex] = buildTransferWalk(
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
                val rIdx = pattern.routeIdx
                val hIdx = pattern.headsignIndices[cur.tripIndex]
                val headsign = if (hIdx in network.headsigns.indices) network.headsigns[hIdx] else ""
                val fromLat = network.stopLats[cur.boardStopIdx]
                val fromLon = network.stopLons[cur.boardStopIdx]
                val toLat = network.stopLats[cur.alightStopIdx]
                val toLon = network.stopLons[cur.alightStopIdx]

                transitSteps.add(cur)
                legs.add(
                    RouteLeg(
                        tripId = "${cur.patternId}:${cur.tripIndex}",
                        routeId = network.routeIds[rIdx],
                        lineNumber = network.routeLineNumbers[rIdx],
                        lineName = network.routeLineNames[rIdx],
                        agencyName = network.routeAgencyNames[rIdx],
                        headsign = headsign,
                        fromStopId = network.stopIds[cur.boardStopIdx],
                        fromStopName = network.stopNames[cur.boardStopIdx],
                        fromLat = if (fromLat.isFinite()) fromLat else null,
                        fromLon = if (fromLon.isFinite()) fromLon else null,
                        toStopId = network.stopIds[cur.alightStopIdx],
                        toStopName = network.stopNames[cur.alightStopIdx],
                        toLat = if (toLat.isFinite()) toLat else null,
                        toLon = if (toLon.isFinite()) toLon else null,
                        departureAt = baseMidnight.plusSeconds(cur.boardSec.toLong()),
                        arrivalAt = baseMidnight.plusSeconds(cur.alightSec.toLong()),
                        isRail = network.routeIsRail[rIdx],
                        isHeavyRail = network.routeIsHeavyRail[rIdx]
                    )
                )
            }
            cur = cur.next
        }

        if (legs.isEmpty()) return null

        val lastAlightIdx = transitSteps.last().alightStopIdx
        val finalWalk = destinationTargets[lastAlightIdx]
        val firstLeg = legs.first()
        val lastLeg = legs.last()

        val journeyDepartureAt = if (initialWalk != null) {
            firstLeg.departureAt.minusMinutes(initialWalk.walkMinutes)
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
            initialWalk = initialWalk,
            finalWalk = finalWalk,
            transferWalks = transferWalks
        )
    }
}
