package il.co.israeltransit.offline.maps

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import il.co.israeltransit.offline.R
import il.co.israeltransit.offline.database.TransitRepository
import il.co.israeltransit.offline.ui.OperatorTheme
import kotlin.math.cos

class AddressSearchRepository(context: Context) {

    private val appContext = context.applicationContext
    private val mapStorage = OfflineMapStorage(appContext)

    enum class ResultKind {
        CITY,
        PLACE,
        STREET,
        ADDRESS
    }

    data class AddressResult(
        val title: String,
        val subtitle: String,
        val latitude: Double,
        val longitude: Double,
        val kind: ResultKind,
        val placeKind: String = "",
        val cityName: String = ""
    )

    private class IndexedPlace(
        val name: String,
        val kindStr: String,
        val kindPriority: Int,
        val isCity: Boolean,
        val isTransitStation: Boolean,
        val lat: Double,
        val lon: Double,
        val rawNorm: String,
        val expNorm: String,
        val rawWords: Array<String>,
        val expWords: Array<String>,
        val rawFuzzyWords: Array<String>,
        val expFuzzyWords: Array<String>
    )

    private class IndexedStreet(
        val streetId: Long,
        val city: String,
        val cityNormCompact: String,
        val streetName: String,
        val lat: Double,
        val lon: Double,
        val rawNorm: String,
        val expNorm: String,
        val rawWords: Array<String>,
        val expWords: Array<String>,
        val rawFuzzyWords: Array<String>,
        val expFuzzyWords: Array<String>,
        val cityRawWords: Array<String>,
        val cityExpWords: Array<String>,
        val cityRawFuzzyWords: Array<String>,
        val cityExpFuzzyWords: Array<String>
    )

    private class CachedCityNorm(
        val compactNorm: String,
        val rawWords: Array<String>,
        val expWords: Array<String>,
        val rawFuzzyWords: Array<String>,
        val expFuzzyWords: Array<String>
    )

    private class AddressSearchIndex(
        val stamp: String,
        val places: Array<IndexedPlace>,
        val placePrefixIndex: HashMap<String, IntArray>,
        val streets: Array<IndexedStreet>,
        val streetPrefixIndex: HashMap<String, IntArray>,
        val availableCityNames: List<String>,
        val citiesWithCoords: List<AddressResult>
    )

    private data class QueryPrepared(
        val rawClean: String,
        val expClean: String,
        val rawFuzzy: String,
        val expFuzzy: String,
        val rawTokens: List<String>,
        val expTokens: List<String>,
        val rawFuzzyTokens: List<String>,
        val expFuzzyTokens: List<String>
    )

    private class RankedAddressResult(
        val result: AddressResult,
        val rank: Int,
        val prefCityRank: Int,
        val kindPriority: Int
    )

    companion object {
        private val HEBREW_PREFIXES = charArrayOf('ה', 'ב', 'ל', 'מ', 'כ', 'ש', 'ו')
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val indexLock = Any()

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

        @Volatile
        private var cachedIndex: AddressSearchIndex? = null
    }

    private fun placeSubtitle(kindStr: String): String {
        val resId = when (kindStr) {
            "city" -> R.string.place_kind_city
            "town" -> R.string.place_kind_town
            "village" -> R.string.place_kind_village
            "suburb", "quarter", "neighbourhood" -> R.string.place_kind_neighbourhood
            "hospital" -> R.string.place_kind_hospital
            "university" -> R.string.place_kind_university
            "mall" -> R.string.place_kind_mall
            "airport" -> R.string.place_kind_airport
            "train_station" -> R.string.place_kind_train_station
            "bus_station" -> R.string.place_kind_bus_station
            "parking" -> R.string.place_kind_parking
            "park" -> R.string.place_kind_park
            "poi" -> R.string.place_kind_poi
            else -> R.string.place_kind_other
        }
        return appContext.getString(resId)
    }

    private fun openReadOnly(): SQLiteDatabase? {
        val file = mapStorage.getAddressesFile()
        if (!mapStorage.isAddressesAvailable()) return null
        return try {
            SQLiteDatabase.openDatabase(
                file.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun getAddressesStamp(): String {
        if (!mapStorage.isAddressesAvailable()) return ""
        val file = mapStorage.getAddressesFile()
        return "${file.absolutePath}|${file.lastModified()}|${file.length()}"
    }

    fun warmUpIndex() {
        getOrLoadIndex()
    }

    private fun getOrLoadIndex(): AddressSearchIndex? {
        val stamp = getAddressesStamp()
        if (stamp.isEmpty()) return null

        val existing = cachedIndex
        if (existing != null && existing.stamp == stamp) {
            return existing
        }

        synchronized(indexLock) {
            val currentStamp = getAddressesStamp()
            if (currentStamp.isEmpty()) return null
            val again = cachedIndex
            if (again != null && again.stamp == currentStamp) {
                return again
            }

            val db = openReadOnly() ?: return null
            return try {
                val loaded = buildAddressIndex(db, currentStamp)
                cachedIndex = loaded
                loaded
            } catch (_: Throwable) {
                null
            } finally {
                db.close()
            }
        }
    }

    private fun splitWordsToArray(cleanText: String): Array<String> {
        if (cleanText.isEmpty()) return emptyArray()
        val parts = ArrayList<String>(4)
        var start = 0
        val len = cleanText.length
        while (start < len) {
            val spaceIdx = cleanText.indexOf(' ', start)
            if (spaceIdx < 0) {
                if (start < len) parts.add(cleanText.substring(start))
                break
            } else {
                if (spaceIdx > start) parts.add(cleanText.substring(start, spaceIdx))
                start = spaceIdx + 1
            }
        }
        return parts.toTypedArray()
    }

    private fun fuzzyWordsArray(words: Array<String>): Array<String> {
        if (words.isEmpty()) return emptyArray()
        var changed = false
        val out = Array(words.size) { i ->
            val w = words[i]
            val f = TransitRepository.normalizeHebrewWordSpelling(w)
            if (f != w) changed = true
            f
        }
        return if (changed) out else words
    }

    private fun addWordKeysToPrefixBuckets(
        words: Array<String>,
        itemIdx: Int,
        buckets: HashMap<String, MutableList<Int>>,
        seenKeys: HashSet<String>
    ) {
        for (i in words.indices) {
            val w = words[i]
            if (w.length >= 2) {
                val k1 = w.substring(0, 2)
                if (seenKeys.add(k1)) {
                    buckets.getOrPut(k1) { ArrayList() }.add(itemIdx)
                }
            }
            if (w.length >= 3 && w[0] in HEBREW_PREFIXES) {
                val k2 = w.substring(1, 3)
                if (seenKeys.add(k2)) {
                    buckets.getOrPut(k2) { ArrayList() }.add(itemIdx)
                }
            }
        }
    }

    private fun buildAddressIndex(db: SQLiteDatabase, stamp: String): AddressSearchIndex {
        val placesList = ArrayList<IndexedPlace>(4096)
        val placeBuckets = HashMap<String, MutableList<Int>>(4096)
        val seenKeys = HashSet<String>(16)

        val cityNamesSeen = HashSet<String>()
        val availableCityNames = ArrayList<String>(512)
        val citiesCoordsSeen = HashSet<String>()
        val citiesWithCoords = ArrayList<AddressResult>(1024)

        db.rawQuery(
            """
            SELECT name, kind, lat, lon
            FROM places
            WHERE name IS NOT NULL AND TRIM(name) != ''
              AND lat IS NOT NULL AND lon IS NOT NULL
            ORDER BY
                CASE kind
                    WHEN 'city' THEN 0
                    WHEN 'town' THEN 1
                    WHEN 'hospital' THEN 2
                    WHEN 'university' THEN 3
                    WHEN 'airport' THEN 4
                    WHEN 'train_station' THEN 5
                    WHEN 'bus_station' THEN 6
                    WHEN 'mall' THEN 7
                    WHEN 'suburb' THEN 8
                    WHEN 'quarter' THEN 9
                    WHEN 'neighbourhood' THEN 10
                    WHEN 'village' THEN 11
                    ELSE 12
                END,
                name
            """.trimIndent(),
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(0)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val kindStr = cursor.getString(1) ?: ""
                val lat = cursor.getDouble(2)
                val lon = cursor.getDouble(3)
                if (!lat.isFinite() || !lon.isFinite()) continue

                val isCity = kindStr == "city" || kindStr == "town" || kindStr == "village"
                val isTransitStation = kindStr == "train_station" || kindStr == "bus_station"
                val kindPriority = when (kindStr) {
                    "city" -> 0
                    "town" -> 1
                    "hospital" -> 2
                    "university" -> 3
                    "airport" -> 4
                    "train_station" -> 5
                    "bus_station" -> 6
                    "mall" -> 7
                    "suburb" -> 8
                    "quarter" -> 9
                    "neighbourhood" -> 10
                    "village" -> 11
                    else -> 12
                }

                if (isCity) {
                    if (cityNamesSeen.add(name)) {
                        availableCityNames.add(name)
                    }
                    if (!(lat == 0.0 && lon == 0.0)) {
                        val normCityKey = TransitRepository.normalizePunctuationRaw(name)
                        if (citiesCoordsSeen.add(normCityKey)) {
                            citiesWithCoords.add(
                                AddressResult(
                                    title = name,
                                    subtitle = "",
                                    latitude = lat,
                                    longitude = lon,
                                    kind = ResultKind.CITY,
                                    placeKind = kindStr,
                                    cityName = name
                                )
                            )
                        }
                    }
                }

                val rawNorm = TransitRepository.normalizePunctuationRaw(name)
                val expandedText = TransitRepository.expandHebrewAbbreviations(name)
                val expNorm = if (expandedText == name) {
                    rawNorm
                } else {
                    val ne = TransitRepository.normalizePunctuationRaw(expandedText)
                    if (ne == rawNorm) rawNorm else ne
                }
                val rawWords = splitWordsToArray(rawNorm)
                val expWords = if (expNorm === rawNorm) rawWords else splitWordsToArray(expNorm)
                val rawFuzzyWords = fuzzyWordsArray(rawWords)
                val expFuzzyWords = if (expWords === rawWords) rawFuzzyWords else fuzzyWordsArray(expWords)

                val pIdx = placesList.size
                placesList.add(
                    IndexedPlace(
                        name = name,
                        kindStr = kindStr,
                        kindPriority = kindPriority,
                        isCity = isCity,
                        isTransitStation = isTransitStation,
                        lat = lat,
                        lon = lon,
                        rawNorm = rawNorm,
                        expNorm = expNorm,
                        rawWords = rawWords,
                        expWords = expWords,
                        rawFuzzyWords = rawFuzzyWords,
                        expFuzzyWords = expFuzzyWords
                    )
                )

                seenKeys.clear()
                addWordKeysToPrefixBuckets(rawWords, pIdx, placeBuckets, seenKeys)
                if (expWords !== rawWords) addWordKeysToPrefixBuckets(expWords, pIdx, placeBuckets, seenKeys)
                if (rawFuzzyWords !== rawWords) addWordKeysToPrefixBuckets(rawFuzzyWords, pIdx, placeBuckets, seenKeys)
                if (expFuzzyWords !== expWords && expFuzzyWords !== rawFuzzyWords) {
                    addWordKeysToPrefixBuckets(expFuzzyWords, pIdx, placeBuckets, seenKeys)
                }
            }
        }

        val placePrefixIndex = HashMap<String, IntArray>(placeBuckets.size * 2)
        for ((k, list) in placeBuckets) {
            placePrefixIndex[k] = list.toIntArray()
        }

        val streetsList = ArrayList<IndexedStreet>(50_000)
        val streetBuckets = HashMap<String, MutableList<Int>>(16_384)
        val cityNormCache = HashMap<String, CachedCityNorm>(512)

        db.rawQuery(
            """
            SELECT street_id, COALESCE(city, ''), street_name, lat, lon
            FROM streets
            WHERE street_name IS NOT NULL AND TRIM(street_name) != ''
              AND lat IS NOT NULL AND lon IS NOT NULL
            """.trimIndent(),
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val streetId = cursor.getLong(0)
                val city = cursor.getString(1)?.trim() ?: ""
                val streetName = cursor.getString(2)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val lat = cursor.getDouble(3)
                val lon = cursor.getDouble(4)
                if (!lat.isFinite() || !lon.isFinite()) continue

                val rawNorm = TransitRepository.normalizePunctuationRaw(streetName)
                val expandedText = TransitRepository.expandHebrewAbbreviations(streetName)
                val expNorm = if (expandedText == streetName) {
                    rawNorm
                } else {
                    val ne = TransitRepository.normalizePunctuationRaw(expandedText)
                    if (ne == rawNorm) rawNorm else ne
                }
                val rawWords = splitWordsToArray(rawNorm)
                val expWords = if (expNorm === rawNorm) rawWords else splitWordsToArray(expNorm)
                val rawFuzzyWords = fuzzyWordsArray(rawWords)
                val expFuzzyWords = if (expWords === rawWords) rawFuzzyWords else fuzzyWordsArray(expWords)

                val cachedCity = cityNormCache.getOrPut(city) {
                    val cRawNorm = TransitRepository.normalizePunctuationRaw(city)
                    val cExpanded = TransitRepository.expandHebrewAbbreviations(city)
                    val cExpNorm = if (cExpanded == city) {
                        cRawNorm
                    } else {
                        val ce = TransitRepository.normalizePunctuationRaw(cExpanded)
                        if (ce == cRawNorm) cRawNorm else ce
                    }
                    val cRawWords = splitWordsToArray(cRawNorm)
                    val cExpWords = if (cExpNorm === cRawNorm) cRawWords else splitWordsToArray(cExpNorm)
                    val cRawFuzzyWords = fuzzyWordsArray(cRawWords)
                    val cExpFuzzyWords = if (cExpWords === cRawWords) cRawFuzzyWords else fuzzyWordsArray(cExpWords)
                    CachedCityNorm(
                        compactNorm = if (city.isNotEmpty()) OperatorTheme.normalizeHebrew(city) else "",
                        rawWords = cRawWords,
                        expWords = cExpWords,
                        rawFuzzyWords = cRawFuzzyWords,
                        expFuzzyWords = cExpFuzzyWords
                    )
                }

                val sIdx = streetsList.size
                streetsList.add(
                    IndexedStreet(
                        streetId = streetId,
                        city = city,
                        cityNormCompact = cachedCity.compactNorm,
                        streetName = streetName,
                        lat = lat,
                        lon = lon,
                        rawNorm = rawNorm,
                        expNorm = expNorm,
                        rawWords = rawWords,
                        expWords = expWords,
                        rawFuzzyWords = rawFuzzyWords,
                        expFuzzyWords = expFuzzyWords,
                        cityRawWords = cachedCity.rawWords,
                        cityExpWords = cachedCity.expWords,
                        cityRawFuzzyWords = cachedCity.rawFuzzyWords,
                        cityExpFuzzyWords = cachedCity.expFuzzyWords
                    )
                )

                seenKeys.clear()
                addWordKeysToPrefixBuckets(rawWords, sIdx, streetBuckets, seenKeys)
                if (expWords !== rawWords) addWordKeysToPrefixBuckets(expWords, sIdx, streetBuckets, seenKeys)
                if (rawFuzzyWords !== rawWords) addWordKeysToPrefixBuckets(rawFuzzyWords, sIdx, streetBuckets, seenKeys)
                if (expFuzzyWords !== expWords && expFuzzyWords !== rawFuzzyWords) {
                    addWordKeysToPrefixBuckets(expFuzzyWords, sIdx, streetBuckets, seenKeys)
                }
            }
        }

        val streetPrefixIndex = HashMap<String, IntArray>(streetBuckets.size * 2)
        for ((k, list) in streetBuckets) {
            streetPrefixIndex[k] = list.toIntArray()
        }

        return AddressSearchIndex(
            stamp = stamp,
            places = placesList.toTypedArray(),
            placePrefixIndex = placePrefixIndex,
            streets = streetsList.toTypedArray(),
            streetPrefixIndex = streetPrefixIndex,
            availableCityNames = availableCityNames,
            citiesWithCoords = citiesWithCoords
        )
    }

    fun getAvailableCities(limit: Int = 300): List<String> {
        val index = getOrLoadIndex()
        if (index != null) {
            return index.availableCityNames.take(limit.coerceIn(1, 1000))
        }
        val db = openReadOnly() ?: return emptyList()
        return try {
            db.rawQuery(
                """
                SELECT DISTINCT name
                FROM places
                WHERE kind IN ('city', 'town', 'village')
                  AND name IS NOT NULL AND TRIM(name) != ''
                ORDER BY
                    CASE kind WHEN 'city' THEN 0 WHEN 'town' THEN 1 ELSE 2 END,
                    name
                LIMIT ?
                """.trimIndent(),
                arrayOf(limit.coerceIn(1, 1000).toString())
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        cursor.getString(0)?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
                    }
                }
            }
        } catch (_: Exception) {
            emptyList()
        } finally {
            db.close()
        }
    }

    fun getCitiesWithCoordinates(limit: Int = 1500): List<AddressResult> {
        val index = getOrLoadIndex()
        if (index != null) {
            return index.citiesWithCoords
                .take(limit.coerceIn(1, 5000))
                .map { it.copy(subtitle = placeSubtitle(it.placeKind)) }
        }
        val db = openReadOnly() ?: return emptyList()
        return try {
            db.rawQuery(
                """
                SELECT name, kind, lat, lon
                FROM places
                WHERE kind IN ('city', 'town', 'village')
                  AND name IS NOT NULL AND TRIM(name) != ''
                  AND lat IS NOT NULL AND lon IS NOT NULL
                ORDER BY
                    CASE kind WHEN 'city' THEN 0 WHEN 'town' THEN 1 ELSE 2 END,
                    name
                LIMIT ?
                """.trimIndent(),
                arrayOf(limit.coerceIn(1, 5000).toString())
            ).use { cursor ->
                val list = mutableListOf<AddressResult>()
                val seen = HashSet<String>()
                while (cursor.moveToNext()) {
                    val name = cursor.getString(0)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                    val kind = cursor.getString(1) ?: ""
                    val lat = cursor.getDouble(2)
                    val lon = cursor.getDouble(3)
                    if (!lat.isFinite() || !lon.isFinite() || (lat == 0.0 && lon == 0.0)) continue
                    val key = TransitRepository.normalizePunctuationRaw(name)
                    if (!seen.add(key)) continue
                    list.add(
                        AddressResult(
                            title = name,
                            subtitle = placeSubtitle(kind),
                            latitude = lat,
                            longitude = lon,
                            kind = ResultKind.CITY,
                            placeKind = kind,
                            cityName = name
                        )
                    )
                }
                list
            }
        } catch (_: Exception) {
            emptyList()
        } finally {
            db.close()
        }
    }

    private fun prepareQuery(rawQuery: String): QueryPrepared {
        val rawClean = TransitRepository.normalizePunctuationRaw(rawQuery)
        val expClean = TransitRepository.normalizeSearchPunctuation(rawQuery)
        val rawFuzzy = TransitRepository.normalizeHebrewForSearchRaw(rawQuery)
        val expFuzzy = TransitRepository.normalizeHebrewForSearch(rawQuery)
        return QueryPrepared(
            rawClean = rawClean,
            expClean = expClean,
            rawFuzzy = rawFuzzy,
            expFuzzy = expFuzzy,
            rawTokens = rawClean.split(" ").filter { it.isNotEmpty() },
            expTokens = expClean.split(" ").filter { it.isNotEmpty() },
            rawFuzzyTokens = rawFuzzy.split(" ").filter { it.isNotEmpty() },
            expFuzzyTokens = expFuzzy.split(" ").filter { it.isNotEmpty() }
        )
    }

    private fun tokensMatchWordsArray(tokens: List<String>, words: Array<String>): Boolean {
        if (tokens.isEmpty() || words.isEmpty()) return false
        for (tIdx in tokens.indices) {
            val tok = tokens[tIdx]
            var found = false
            for (wIdx in words.indices) {
                if (TransitRepository.wordMatchesToken(words[wIdx], tok)) {
                    found = true
                    break
                }
            }
            if (!found) return false
        }
        return true
    }

    private fun wordsEqual(words: Array<String>, target: String): Boolean {
        if (target.isEmpty()) return words.isEmpty()
        if (words.isEmpty()) return false
        var tIdx = 0
        val tLen = target.length
        for (wIdx in words.indices) {
            if (wIdx > 0) {
                if (tIdx >= tLen || target[tIdx] != ' ') return false
                tIdx++
            }
            val w = words[wIdx]
            for (cIdx in 0 until w.length) {
                if (tIdx >= tLen || target[tIdx] != w[cIdx]) return false
                tIdx++
            }
        }
        return tIdx == tLen
    }

    private fun wordsStartWith(words: Array<String>, target: String): Boolean {
        if (target.isEmpty()) return true
        if (words.isEmpty()) return false
        var tIdx = 0
        val tLen = target.length
        for (wIdx in words.indices) {
            if (wIdx > 0) {
                if (tIdx >= tLen || target[tIdx] != ' ') return false
                tIdx++
                if (tIdx == tLen) return true
            }
            val w = words[wIdx]
            for (cIdx in 0 until w.length) {
                if (tIdx >= tLen || target[tIdx] != w[cIdx]) return false
                tIdx++
                if (tIdx == tLen) return true
            }
        }
        return false
    }

    private fun matchesPreparedWords(
        q: QueryPrepared,
        rawWords: Array<String>,
        expWords: Array<String>,
        rawFuzzyWords: Array<String>,
        expFuzzyWords: Array<String>
    ): Boolean {
        if (q.rawClean.isEmpty() && q.expClean.isEmpty()) return true
        return tokensMatchWordsArray(q.rawTokens, rawWords) ||
            (q.expTokens != q.rawTokens && tokensMatchWordsArray(q.expTokens, expWords)) ||
            tokensMatchWordsArray(q.rawFuzzyTokens, rawFuzzyWords) ||
            (q.expFuzzyTokens != q.rawFuzzyTokens && tokensMatchWordsArray(q.expFuzzyTokens, expFuzzyWords))
    }

    private fun computeRankFromIndexed(
        rawNorm: String,
        expNorm: String,
        rawFuzzyWords: Array<String>,
        expFuzzyWords: Array<String>,
        rankPrep: QueryPrepared
    ): Int {
        return when {
            rawNorm == rankPrep.rawClean || expNorm == rankPrep.expClean -> 0
            wordsEqual(rawFuzzyWords, rankPrep.rawFuzzy) || wordsEqual(expFuzzyWords, rankPrep.expFuzzy) -> 1
            rawNorm.startsWith(rankPrep.rawClean) || expNorm.startsWith(rankPrep.expClean) -> 2
            wordsStartWith(rawFuzzyWords, rankPrep.rawFuzzy) || wordsStartWith(expFuzzyWords, rankPrep.expFuzzy) -> 3
            else -> 4
        }
    }

    private fun computeRankFromTitle(
        candidateTitle: String,
        rankPrep: QueryPrepared
    ): Int {
        val candRaw = TransitRepository.normalizePunctuationRaw(candidateTitle)
        val candExp = TransitRepository.normalizeSearchPunctuation(candidateTitle)
        val candRawFuzzy = TransitRepository.normalizeHebrewForSearchRaw(candidateTitle)
        val candExpFuzzy = TransitRepository.normalizeHebrewForSearch(candidateTitle)

        return when {
            candRaw == rankPrep.rawClean || candExp == rankPrep.expClean -> 0
            candRawFuzzy == rankPrep.rawFuzzy || candExpFuzzy == rankPrep.expFuzzy -> 1
            candRaw.startsWith(rankPrep.rawClean) || candExp.startsWith(rankPrep.expClean) -> 2
            candRawFuzzy.startsWith(rankPrep.rawFuzzy) || candExpFuzzy.startsWith(rankPrep.expFuzzy) -> 3
            else -> 4
        }
    }

    private fun compactCityMatches(
        normCity: String,
        normPreferred: String,
        prefAlias: String?
    ): Boolean {
        if (normPreferred.isEmpty() || normCity.isEmpty()) return false
        if (normCity == normPreferred || normCity.contains(normPreferred) || normPreferred.contains(normCity)) return true
        val aliasA = CITY_ALIASES[normCity]
        if (aliasA != null && (aliasA == normPreferred || aliasA.contains(normPreferred) || normPreferred.contains(aliasA))) return true
        if (prefAlias != null && (prefAlias == normCity || prefAlias.contains(normCity) || normCity.contains(prefAlias))) return true
        return false
    }

    /**
     * בוחר את רשימת המועמדים הקטנה ביותר מאינדקס הקידומות לפי אחד מהטוקנים בשאילתה.
     * מכיוון שכל הטוקנים חייבים להופיע במועמד, די בבדיקת איחוד הגרסאות של הטוקן בעל הקבוצה הקטנה ביותר.
     */
    private fun gatherSmallestBucketCandidates(
        q: QueryPrepared,
        prefixIndex: HashMap<String, IntArray>
    ): IntArray? {
        val tokenCount = q.rawTokens.size
        if (tokenCount == 0) return null

        var bestBucketUnion: IntArray? = null
        var bestTotalSize = Int.MAX_VALUE

        for (i in 0 until tokenCount) {
            val rawTok = q.rawTokens[i]
            val p1 = if (rawTok.length >= 2) rawTok.substring(0, 2) else null
            val p2 = q.rawFuzzyTokens.getOrNull(i)?.takeIf { it.length >= 2 }?.substring(0, 2)
            val p3 = if (tokenCount == q.expTokens.size) q.expTokens[i].takeIf { it.length >= 2 }?.substring(0, 2) else null
            val p4 = if (tokenCount == q.expFuzzyTokens.size) q.expFuzzyTokens[i].takeIf { it.length >= 2 }?.substring(0, 2) else null

            if (p1 == null && p2 == null && p3 == null && p4 == null) continue

            val b1 = p1?.let { prefixIndex[it] }
            val b2 = if (p2 != null && p2 != p1) prefixIndex[p2] else null
            val b3 = if (p3 != null && p3 != p1 && p3 != p2) prefixIndex[p3] else null
            val b4 = if (p4 != null && p4 != p1 && p4 != p2 && p4 != p3) prefixIndex[p4] else null

            val total = (b1?.size ?: 0) + (b2?.size ?: 0) + (b3?.size ?: 0) + (b4?.size ?: 0)
            if (total == 0) return IntArray(0)

            if (total < bestTotalSize) {
                bestTotalSize = total
                if (b2 == null && b3 == null && b4 == null && b1 != null) {
                    bestBucketUnion = b1
                } else {
                    val combined = IntArray(total)
                    var pos = 0
                    b1?.let { System.arraycopy(it, 0, combined, pos, it.size); pos += it.size }
                    b2?.let { System.arraycopy(it, 0, combined, pos, it.size); pos += it.size }
                    b3?.let { System.arraycopy(it, 0, combined, pos, it.size); pos += it.size }
                    b4?.let { System.arraycopy(it, 0, combined, pos, it.size) }
                    bestBucketUnion = combined
                }
            }
        }

        if (bestBucketUnion == null && (q.expTokens != q.rawTokens)) {
            for (tok in q.expTokens) {
                if (tok.length < 2) continue
                val b = prefixIndex[tok.substring(0, 2)] ?: return IntArray(0)
                if (b.size < bestTotalSize) {
                    bestTotalSize = b.size
                    bestBucketUnion = b
                }
            }
        }

        return bestBucketUnion
    }

    private fun queryMatchedStreetsInMemory(
        index: AddressSearchIndex,
        streetQuery: QueryPrepared,
        cityQuery: QueryPrepared?,
        rankPrep: QueryPrepared,
        normPreferredCity: String,
        prefCityAlias: String?,
        lowRankLimit: Int,
        isCancelled: () -> Boolean
    ): List<IndexedStreet> {
        val candidates = gatherSmallestBucketCandidates(streetQuery, index.streetPrefixIndex)
        val results = ArrayList<IndexedStreet>(minOf(lowRankLimit, 64))

        if (candidates == null) {
            // תו בודד: סריקה מוגבלת ומהירה של התחלת שם הרחוב
            val tok = streetQuery.rawClean
            val maxSingleHits = minOf(lowRankLimit, 60)
            for (i in index.streets.indices) {
                if ((i and 511) == 0 && isCancelled()) return emptyList()
                val street = index.streets[i]
                if (tok.isNotEmpty() && !street.rawNorm.startsWith(tok) && !tokensMatchWordsArray(streetQuery.rawTokens, street.rawWords)) {
                    continue
                }
                if (cityQuery != null && !matchesPreparedWords(
                        cityQuery,
                        street.cityRawWords,
                        street.cityExpWords,
                        street.cityRawFuzzyWords,
                        street.cityExpFuzzyWords
                    )
                ) {
                    continue
                }
                results.add(street)
                if (results.size >= maxSingleHits) break
            }
            return results
        }

        val seenIndices = HashSet<Int>(minOf(candidates.size, 256))
        var lowRankCount = 0
        for (i in candidates.indices) {
            if ((i and 255) == 0 && isCancelled()) return emptyList()
            val idx = candidates[i]
            if (!seenIndices.add(idx)) continue
            val street = index.streets[idx]
            if (!matchesPreparedWords(
                    streetQuery,
                    street.rawWords,
                    street.expWords,
                    street.rawFuzzyWords,
                    street.expFuzzyWords
                )
            ) {
                continue
            }
            if (cityQuery != null && !matchesPreparedWords(
                    cityQuery,
                    street.cityRawWords,
                    street.cityExpWords,
                    street.cityRawFuzzyWords,
                    street.cityExpFuzzyWords
                )
            ) {
                continue
            }

            val rank = computeRankFromIndexed(
                street.rawNorm,
                street.expNorm,
                street.rawFuzzyWords,
                street.expFuzzyWords,
                rankPrep
            )
            val isPref = compactCityMatches(street.cityNormCompact, normPreferredCity, prefCityAlias)
            if (rank <= 2 || isPref) {
                results.add(street)
            } else if (lowRankCount < lowRankLimit) {
                results.add(street)
                lowRankCount++
            }
        }
        return results
    }

    fun search(
        rawQuery: String,
        limit: Int = 15,
        preferredCity: String = "",
        includeTransitStations: Boolean = false,
        isCancelled: () -> Boolean = { false }
    ): List<AddressResult> {
        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty() || isCancelled()) return emptyList()

        val index = getOrLoadIndex() ?: return emptyList()
        if (isCancelled()) return emptyList()

        val rankedCandidates = mutableListOf<RankedAddressResult>()
        val safeLimit = limit.coerceIn(1, 15)

        val normPreferredCity = if (preferredCity.isNotBlank()) OperatorTheme.normalizeHebrew(preferredCity) else ""
        val prefCityAlias = if (normPreferredCity.isNotEmpty()) CITY_ALIASES[normPreferredCity] else null

        try {
            val commaParts = trimmed.split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }

            val firstPart = commaParts.firstOrNull().orEmpty()
            val secondPart = commaParts.getOrNull(1).orEmpty()

            val tokens = firstPart.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
            val houseNumberToken = if (tokens.size >= 2) {
                tokens.lastOrNull { token ->
                    token.any { it.isDigit() } && token.length <= 6
                }
            } else null

            val rawStreetWords = if (houseNumberToken != null) {
                tokens.filterNot { it == houseNumberToken }.joinToString(" ")
            } else {
                firstPart
            }

            val rankBaseQuery = firstPart.ifBlank { trimmed }
            val rankPrep = prepareQuery(rankBaseQuery)
            val cityQueryPrep = if (secondPart.isNotEmpty()) prepareQuery(secondPart) else null
            val streetPrep = if (rawStreetWords.ifBlank { trimmed } == rankBaseQuery) {
                rankPrep
            } else {
                prepareQuery(rawStreetWords.ifBlank { trimmed })
            }

            // 1. חיפוש כתובת מדויקת עם מספר בית: איתור street_id בזיכרון (< 1ms) ושליפה ממוקדת מ-SQLite
            if (houseNumberToken != null && rawStreetWords.isNotBlank()) {
                val matchedStreets = queryMatchedStreetsInMemory(
                    index = index,
                    streetQuery = streetPrep,
                    cityQuery = cityQueryPrep,
                    rankPrep = streetPrep,
                    normPreferredCity = normPreferredCity,
                    prefCityAlias = prefCityAlias,
                    lowRankLimit = 80,
                    isCancelled = isCancelled
                )

                if (isCancelled()) return emptyList()

                if (matchedStreets.isNotEmpty()) {
                    val prioritizedStreets = matchedStreets.sortedWith(
                        compareBy<IndexedStreet>(
                            { s ->
                                computeRankFromIndexed(
                                    s.rawNorm, s.expNorm, s.rawFuzzyWords, s.expFuzzyWords, streetPrep
                                )
                            },
                            { s ->
                                if (compactCityMatches(s.cityNormCompact, normPreferredCity, prefCityAlias)) 0 else 1
                            }
                        )
                    ).take(60)

                    val db = openReadOnly()
                    if (db != null) {
                        try {
                            val placeholders = prioritizedStreets.joinToString(",") { "?" }
                            val addrArgs = (prioritizedStreets.map { it.streetId.toString() } + listOf(houseNumberToken, "40")).toTypedArray()
                            db.rawQuery(
                                """
                                SELECT s.city, s.street_name, a.house_number, a.lat, a.lon
                                FROM addresses a
                                JOIN streets s ON s.street_id = a.street_id
                                WHERE a.street_id IN ($placeholders) AND a.house_number = ?
                                LIMIT ?
                                """.trimIndent(),
                                addrArgs
                            ).use { cursor ->
                                while (cursor.moveToNext()) {
                                    if (isCancelled()) return emptyList()
                                    val city = cursor.getString(0) ?: ""
                                    val street = cursor.getString(1) ?: ""
                                    val house = cursor.getString(2) ?: ""
                                    val lat = cursor.getDouble(3)
                                    val lon = cursor.getDouble(4)
                                    val title = "$street $house"
                                    val normCity = if (city.isNotEmpty() && normPreferredCity.isNotEmpty()) {
                                        OperatorTheme.normalizeHebrew(city)
                                    } else ""

                                    rankedCandidates.add(
                                        RankedAddressResult(
                                            result = AddressResult(
                                                title = title,
                                                subtitle = city.ifBlank { appContext.getString(R.string.address_kind_address) },
                                                latitude = lat,
                                                longitude = lon,
                                                kind = ResultKind.ADDRESS,
                                                cityName = city
                                            ),
                                            rank = computeRankFromTitle(title, rankPrep),
                                            prefCityRank = if (compactCityMatches(normCity, normPreferredCity, prefCityAlias)) 0 else 1,
                                            kindPriority = 0
                                        )
                                    )
                                }
                            }
                        } finally {
                            db.close()
                        }
                    }
                }
            }

            if (isCancelled()) return emptyList()

            // 2. חיפוש ערים, יישובים, שכונות ומוסדות/אתרים מרכזיים מתוך האינדקס בזיכרון
            if (houseNumberToken == null && secondPart.isEmpty()) {
                val placePrep = if (trimmed == rankBaseQuery) rankPrep else prepareQuery(trimmed)
                val placeCandidates = gatherSmallestBucketCandidates(placePrep, index.placePrefixIndex)
                val matchedPlaces = ArrayList<IndexedPlace>(40)

                if (placeCandidates == null) {
                    val tok = placePrep.rawClean
                    for (i in index.places.indices) {
                        if ((i and 255) == 0 && isCancelled()) return emptyList()
                        val place = index.places[i]
                        if (!includeTransitStations && place.isTransitStation) continue
                        if (tok.isNotEmpty() && !place.rawNorm.startsWith(tok) && !tokensMatchWordsArray(placePrep.rawTokens, place.rawWords)) {
                            continue
                        }
                        matchedPlaces.add(place)
                        if (matchedPlaces.size >= 40) break
                    }
                } else {
                    val seenPlaceIdx = HashSet<Int>(minOf(placeCandidates.size, 128))
                    for (i in placeCandidates.indices) {
                        if ((i and 255) == 0 && isCancelled()) return emptyList()
                        val idx = placeCandidates[i]
                        if (!seenPlaceIdx.add(idx)) continue
                        val place = index.places[idx]
                        if (!includeTransitStations && place.isTransitStation) continue
                        if (matchesPreparedWords(
                                placePrep,
                                place.rawWords,
                                place.expWords,
                                place.rawFuzzyWords,
                                place.expFuzzyWords
                            )
                        ) {
                            matchedPlaces.add(place)
                        }
                    }
                }

                matchedPlaces
                    .sortedWith(compareBy<IndexedPlace> { it.kindPriority }.thenBy { it.name })
                    .forEach { place ->
                        val rank = computeRankFromIndexed(
                            place.rawNorm,
                            place.expNorm,
                            place.rawFuzzyWords,
                            place.expFuzzyWords,
                            rankPrep
                        )
                        val prefCityRank = if (place.isCity && normPreferredCity.isNotEmpty()) {
                            val normPlace = OperatorTheme.normalizeHebrew(place.name)
                            if (compactCityMatches(normPlace, normPreferredCity, prefCityAlias)) 0 else 1
                        } else {
                            1
                        }
                        rankedCandidates.add(
                            RankedAddressResult(
                                result = AddressResult(
                                    title = place.name,
                                    subtitle = placeSubtitle(place.kindStr),
                                    latitude = place.lat,
                                    longitude = place.lon,
                                    kind = if (place.isCity) ResultKind.CITY else ResultKind.PLACE,
                                    placeKind = place.kindStr,
                                    cityName = if (place.isCity) place.name else ""
                                ),
                                rank = rank,
                                prefCityRank = prefCityRank,
                                kindPriority = if (place.isCity) 1 else 2
                            )
                        )
                    }
            }

            if (isCancelled()) return emptyList()

            // 3. חיפוש רחובות מתוך האינדקס בזיכרון
            val matchedStreets = queryMatchedStreetsInMemory(
                index = index,
                streetQuery = streetPrep,
                cityQuery = cityQueryPrep,
                rankPrep = rankPrep,
                normPreferredCity = normPreferredCity,
                prefCityAlias = prefCityAlias,
                lowRankLimit = 160,
                isCancelled = isCancelled
            )
            for (street in matchedStreets) {
                rankedCandidates.add(
                    RankedAddressResult(
                        result = AddressResult(
                            title = street.streetName,
                            subtitle = if (street.city.isNotBlank()) {
                                appContext.getString(R.string.address_kind_street_in_city, street.city)
                            } else {
                                appContext.getString(R.string.address_kind_street)
                            },
                            latitude = street.lat,
                            longitude = street.lon,
                            kind = ResultKind.STREET,
                            cityName = street.city
                        ),
                        rank = computeRankFromIndexed(
                            street.rawNorm,
                            street.expNorm,
                            street.rawFuzzyWords,
                            street.expFuzzyWords,
                            rankPrep
                        ),
                        prefCityRank = if (compactCityMatches(street.cityNormCompact, normPreferredCity, prefCityAlias)) 0 else 1,
                        kindPriority = 3
                    )
                )
            }

            if (isCancelled()) return emptyList()

            // 4. אם המשתמש הקליד "שםרחוב שםעיר" בלי פסיק (כולל ערים בנות שתי מילים כמו "הרצל תל אביב")
            val rawTokens = trimmed.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
            if (secondPart.isEmpty() && houseNumberToken == null && rawTokens.size >= 2) {
                val maxCityWords = minOf(2, rawTokens.size - 1)
                for (cityWordCount in 1..maxCityWords) {
                    if (isCancelled()) return emptyList()
                    val splitIdx = rawTokens.size - cityWordCount
                    val possibleStreetRaw = rawTokens.subList(0, splitIdx).joinToString(" ")
                    val possibleCityRaw = rawTokens.subList(splitIdx, rawTokens.size).joinToString(" ")
                    val comboStreets = queryMatchedStreetsInMemory(
                        index = index,
                        streetQuery = prepareQuery(possibleStreetRaw),
                        cityQuery = prepareQuery(possibleCityRaw),
                        rankPrep = rankPrep,
                        normPreferredCity = normPreferredCity,
                        prefCityAlias = prefCityAlias,
                        lowRankLimit = 40,
                        isCancelled = isCancelled
                    )
                    for (street in comboStreets) {
                        rankedCandidates.add(
                            RankedAddressResult(
                                result = AddressResult(
                                    title = street.streetName,
                                    subtitle = if (street.city.isNotBlank()) {
                                        appContext.getString(R.string.address_kind_street_in_city, street.city)
                                    } else {
                                        appContext.getString(R.string.address_kind_street)
                                    },
                                    latitude = street.lat,
                                    longitude = street.lon,
                                    kind = ResultKind.STREET,
                                    cityName = street.city
                                ),
                                rank = computeRankFromIndexed(
                                    street.rawNorm,
                                    street.expNorm,
                                    street.rawFuzzyWords,
                                    street.expFuzzyWords,
                                    rankPrep
                                ),
                                prefCityRank = if (compactCityMatches(street.cityNormCompact, normPreferredCity, prefCityAlias)) 0 else 1,
                                kindPriority = 3
                            )
                        )
                    }
                }
            }
        } catch (_: Exception) {
            // אם מאגר הכתובות טרם יובא או חלקי - מחזיר מה שנמצא בלי לקרוס
        }

        if (isCancelled()) return emptyList()

        val seenDistinct = HashSet<String>(rankedCandidates.size * 2)
        val distinctResults = ArrayList<RankedAddressResult>(rankedCandidates.size)
        for (entry in rankedCandidates) {
            val item = entry.result
            val key = "${item.kind}|${item.title}|${item.subtitle}"
            if (seenDistinct.add(key)) {
                distinctResults.add(entry)
            }
        }

        return distinctResults
            .sortedWith(
                compareBy<RankedAddressResult>(
                    { it.rank },
                    { it.prefCityRank },
                    { it.kindPriority },
                    { it.result.title }
                )
            )
            .take(safeLimit)
            .map { it.result }
    }

    /**
     * זיהוי הכתובת, הרחוב, השכונה או היישוב הקרוב ביותר לקואורדינטה (עבור לחיצה ארוכה על המפה)
     */
    fun findNearestPlaceLabel(latitude: Double, longitude: Double): String? {
        val db = openReadOnly() ?: return null
        val cosLat = cos(Math.toRadians(latitude)).coerceAtLeast(0.1)

        try {
            val aLat = 0.0018
            val aLon = 0.0018 / cosLat

            var bestAddressLabel: String? = null
            var bestAddressDist = Double.MAX_VALUE

            db.rawQuery(
                """
                SELECT s.street_name, a.house_number, s.city, a.lat, a.lon
                FROM addresses a
                JOIN streets s ON s.street_id = a.street_id
                WHERE a.lat BETWEEN ? AND ? AND a.lon BETWEEN ? AND ?
                LIMIT 150
                """.trimIndent(),
                arrayOf(
                    (latitude - aLat).toString(),
                    (latitude + aLat).toString(),
                    (longitude - aLon).toString(),
                    (longitude + aLon).toString()
                )
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val street = cursor.getString(0) ?: continue
                    val house = cursor.getString(1) ?: ""
                    val city = cursor.getString(2) ?: ""
                    val pLat = cursor.getDouble(3)
                    val pLon = cursor.getDouble(4)
                    val d2 = (latitude - pLat) * (latitude - pLat) +
                        ((longitude - pLon) * cosLat) * ((longitude - pLon) * cosLat)
                    if (d2 < bestAddressDist) {
                        bestAddressDist = d2
                        val base = if (house.isNotBlank()) "$street $house" else street
                        bestAddressLabel = if (city.isNotBlank()) "$base, $city" else base
                    }
                }
            }

            if (bestAddressLabel != null) return bestAddressLabel

            val dLat = 0.0085
            val dLon = 0.0085 / cosLat

            var bestStreet: String? = null
            var bestStreetDist = Double.MAX_VALUE

            db.rawQuery(
                """
                SELECT street_name, city, lat, lon
                FROM streets
                WHERE lat BETWEEN ? AND ? AND lon BETWEEN ? AND ?
                LIMIT 200
                """.trimIndent(),
                arrayOf(
                    (latitude - dLat).toString(),
                    (latitude + dLat).toString(),
                    (longitude - dLon).toString(),
                    (longitude + dLon).toString()
                )
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val street = cursor.getString(0) ?: continue
                    val city = cursor.getString(1) ?: ""
                    val sLat = cursor.getDouble(2)
                    val sLon = cursor.getDouble(3)
                    val d2 = (latitude - sLat) * (latitude - sLat) +
                        ((longitude - sLon) * cosLat) * ((longitude - sLon) * cosLat)
                    if (d2 < bestStreetDist) {
                        bestStreetDist = d2
                        bestStreet = if (city.isNotBlank()) "$street, $city" else street
                    }
                }
            }

            if (bestStreet != null) return bestStreet

            val nDelta = 0.025
            val nLonDelta = 0.025 / cosLat
            var bestNeighbourhood: String? = null
            var bestNeighbourhoodDist = Double.MAX_VALUE

            db.rawQuery(
                """
                SELECT name, lat, lon
                FROM places
                WHERE kind IN ('suburb', 'quarter', 'neighbourhood')
                  AND lat BETWEEN ? AND ? AND lon BETWEEN ? AND ?
                LIMIT 80
                """.trimIndent(),
                arrayOf(
                    (latitude - nDelta).toString(),
                    (latitude + nDelta).toString(),
                    (longitude - nLonDelta).toString(),
                    (longitude + nLonDelta).toString()
                )
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val name = cursor.getString(0) ?: continue
                    val pLat = cursor.getDouble(1)
                    val pLon = cursor.getDouble(2)
                    val d2 = (latitude - pLat) * (latitude - pLat) +
                        ((longitude - pLon) * cosLat) * ((longitude - pLon) * cosLat)
                    if (d2 < bestNeighbourhoodDist) {
                        bestNeighbourhoodDist = d2
                        bestNeighbourhood = name
                    }
                }
            }

            val pDelta = 0.1
            var bestCity: String? = null
            var bestCityDist = Double.MAX_VALUE
            var bestSettlement: String? = null
            var bestSettlementDist = Double.MAX_VALUE

            db.rawQuery(
                """
                SELECT name, kind, lat, lon
                FROM places
                WHERE kind IN ('city', 'town', 'village')
                  AND lat BETWEEN ? AND ? AND lon BETWEEN ? AND ?
                LIMIT 80
                """.trimIndent(),
                arrayOf(
                    (latitude - pDelta).toString(),
                    (latitude + pDelta).toString(),
                    (longitude - pDelta).toString(),
                    (longitude + pDelta).toString()
                )
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val name = cursor.getString(0) ?: continue
                    val kind = cursor.getString(1) ?: ""
                    val pLat = cursor.getDouble(2)
                    val pLon = cursor.getDouble(3)
                    val d2 = (latitude - pLat) * (latitude - pLat) +
                        ((longitude - pLon) * cosLat) * ((longitude - pLon) * cosLat)
                    if ((kind == "city" || kind == "town") && d2 < bestCityDist) {
                        bestCityDist = d2
                        bestCity = name
                    }
                    if (d2 < bestSettlementDist) {
                        bestSettlementDist = d2
                        bestSettlement = name
                    }
                }
            }

            if (bestNeighbourhood != null) {
                return if (bestCity != null && bestNeighbourhood != bestCity) {
                    "$bestNeighbourhood, $bestCity"
                } else {
                    bestNeighbourhood
                }
            }

            return bestSettlement?.let { appContext.getString(R.string.address_near_settlement, it) }
        } catch (_: Exception) {
            return null
        } finally {
            db.close()
        }
    }
}
