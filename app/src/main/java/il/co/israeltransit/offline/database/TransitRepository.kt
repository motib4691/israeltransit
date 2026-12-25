
package il.co.israeltransit.offline.database

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import il.co.israeltransit.offline.R
import il.co.israeltransit.offline.ui.OperatorTheme
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class TransitRepository(
    private val databaseProvider: TransitDatabase
) {
    private val appContext = databaseProvider.context

    enum class StopTransportKind {
        BUS,
        RAIL,
        LIGHT_RAIL
    }

    data class TransitLine(
        val routeId: String,
        val lineNumber: String,
        val name: String,
        val agencyId: String,
        val agencyName: String,
        val routeType: String,
        val originName: String = "",
        val destinationName: String = "",
        val originCity: String = "",
        val destinationCity: String = "",
        val routeDesc: String = "",
        val officeLineId: String = "",
        val directionCode: String = "",
        val lineAlternative: String = "",
        val activeWindow: String = "",
        val isPrimaryAlt: Boolean = true
    )

    data class StopTransitLineGroup(
        val primaryLine: TransitLine,
        val routeIds: List<String>,
        val alternativesCount: Int
    )

    data class GroupedTransitLine(
        val lineNumber: String,
        val agencyName: String,
        val agencyId: String,
        val routeType: String,
        val cityHeader: String,
        val primaryOrigin: String,
        val primaryDestination: String,
        val forwardLine: TransitLine,
        val backwardLine: TransitLine? = null,
        val isUrban: Boolean = true,
        val alternativeLabel: String = "",
        val forwardRouteIds: List<String> = listOf(forwardLine.routeId),
        val backwardRouteIds: List<String> = backwardLine?.let { listOf(it.routeId) } ?: emptyList(),
        val isCircular: Boolean = false,
        val extraVariantsCount: Int = 0,
        val hasTimeVariants: Boolean = false
    )

    data class TransitStop(
        val stopId: String,
        val name: String,
        val latitude: Double?,
        val longitude: Double?,
        val stopCode: String = stopId,
        val customName: String? = null,
        val transportKind: StopTransportKind = StopTransportKind.BUS,
        val city: String = ""
    )

    data class DualStopGroup(
        val baseName: String,
        val stop1: TransitStop,
        val stop2: TransitStop? = null,
        val customName: String? = null
    )

    data class RouteStop(
        val stopId: String,
        val name: String,
        val sequence: Int,
        val arrivalTime: Int?,
        val departureTime: Int?,
        val stopCode: String = stopId,
        val latitude: Double? = null,
        val longitude: Double? = null,
        val pickupAllowed: Boolean = true,
        val dropOffAllowed: Boolean = true
    )

    data class SavedStopRef(
        val stopId: String,
        val customName: String,
        val stopCode: String = stopId
    )

    data class StopPlatform(
        val stopId: String,
        val stopCode: String,
        val name: String,
        val platformCode: String,
        val displayLabel: String
    )

    data class SubVariantInfo(
        val routeId: String,
        val label: String,
        val stopCount: Int,
        val differenceSummary: String,
        val activeWindow: String = ""
    )

    data class LineAlternativeOption(
        val index: Int,
        val label: String,
        val primaryLine: TransitLine,
        val routeIds: List<String>,
        val oppositeRouteIds: List<String>,
        val differenceSummary: String,
        val activeWindow: String = "",
        val isPrimary: Boolean = true,
        val shortDescriptor: String = "",
        val isMinor: Boolean = false
    )

    data class LineDetailsContext(
        val alternatives: List<LineAlternativeOption>,
        val activeAlternativeIndex: Int,
        val subVariants: List<SubVariantInfo>,
        val oppositeRouteIds: List<String>,
        val isCircular: Boolean = false
    )

    private data class ParsedRouteName(
        val originStation: String,
        val originCity: String,
        val destStation: String,
        val destCity: String
    )

    private data class StopsSchemaInfo(
        val hasStopIdx: Boolean,
        val hasParentStation: Boolean,
        val hasStopDesc: Boolean,
        val hasPlatformCode: Boolean
    )

    private data class DirectionBundle(
        val dirCode: String,
        val altCode: String,
        val primaryLine: TransitLine,
        val lines: List<TransitLine>,
        val normOrig: String,
        val normDest: String,
        val normOrigCity: String,
        val normDestCity: String,
        val isIntercity: Boolean,
        val isCircular: Boolean
    ) {
        val routeIds: List<String> get() = lines.map { it.routeId }
    }

    private data class PairedRouteBundle(
        val forward: DirectionBundle,
        val backward: DirectionBundle?
    )

    private class IndexedStop(
        val stopId: String,
        val stopCode: String,
        val name: String,
        val latitude: Double?,
        val longitude: Double?,
        val parentStation: String,
        val city: String,
        val normCity: String,
        val normSimpleName: String,
        val transportKind: StopTransportKind,
        val rawNormName: String,
        val expNormName: String,
        val rawWords: Array<String>,
        val expWords: Array<String>,
        val rawFuzzyWords: Array<String>,
        val expFuzzyWords: Array<String>
    ) {
        fun toTransitStop(customName: String? = null): TransitStop = TransitStop(
            stopId = stopId,
            name = name,
            latitude = latitude,
            longitude = longitude,
            stopCode = stopCode,
            customName = customName,
            transportKind = transportKind,
            city = city
        )
    }

    private class StopSearchIndex(
        val stamp: String,
        val stops: Array<IndexedStop>,
        val byId: HashMap<String, IndexedStop>,
        val prefixIndex: HashMap<String, IntArray>
    )

    companion object {
        private val CITY_REGEX = Regex("עיר:\\s*([^\\n\\r]+?)(?=\\s+(?:רציף|קומה|רחוב|שכונה|אזור):|$)")
        private val HEBREW_PREFIXES = charArrayOf('ה', 'ב', 'ל', 'מ', 'כ', 'ש', 'ו')

        private val stopIndexLock = Any()

        @Volatile
        private var cachedStopIndex: StopSearchIndex? = null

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

        private val ABBR_SHDEROT = Regex("""(?<=^|[\s/\-–.,])שד['"״׳]?(?=$|[\s/\-–.,])""")
        private val ABBR_REHOV = Regex("""(?<=^|[\s/\-–.,])רח['"״׳]?(?=$|[\s/\-–.,])""")
        private val ABBR_TM = Regex("""(?<=^|[\s/\-–.,])ת\.?\s?מ\.?(?=$|[\s/\-–.,])""")
        private val ABBR_BIH = Regex("""(?<=^|[\s/\-–.,])בי["״]ח(?=$|[\s/\-–.,])""")
        private val ABBR_BIS = Regex("""(?<=^|[\s/\-–.,])בי["״]ס(?=$|[\s/\-–.,])""")
        private val ABBR_TA = Regex("""(?<=^|[\s/\-–.,])ת["״]א(?=$|[\s/\-–.,])""")
        private val ABBR_PT = Regex("""(?<=^|[\s/\-–.,])פ["״]ת(?=$|[\s/\-–.,])""")
        private val ABBR_BS = Regex("""(?<=^|[\s/\-–.,])ב["״]ש(?=$|[\s/\-–.,])""")
        private val ABBR_RLZ = Regex("""(?<=^|[\s/\-–.,])ראשל["״]צ(?=$|[\s/\-–.,])""")
        private val ABBR_JLM = Regex("""(?<=^|[\s/\-–.,])י(?:-ם|["״]ם)(?=$|[\s/\-–.,])""")
        private val ABBR_RKL = Regex("""(?<=^|[\s/\-–.,])רק["״]ל(?=$|[\s/\-–.,])""")
        private val ABBR_EZT = Regex("""(?<=^|[\s/\-–.,])אזה["״]ת(?=$|[\s/\-–.,])""")

        fun expandHebrewAbbreviations(text: String): String {
            if (text.isEmpty()) return text
            var res = text
            if (res.contains("שד")) res = res.replace(ABBR_SHDEROT, "שדרות")
            if (res.contains("רח")) res = res.replace(ABBR_REHOV, "רחוב")
            if (res.contains('ת') && res.contains('מ')) res = res.replace(ABBR_TM, "תחנה מרכזית")
            if (res.contains("בי") && res.contains('ח')) res = res.replace(ABBR_BIH, "בית חולים")
            if (res.contains("בי") && res.contains('ס')) res = res.replace(ABBR_BIS, "בית ספר")
            if (res.contains('ת') && res.contains('א')) res = res.replace(ABBR_TA, "תל אביב")
            if (res.contains('פ') && res.contains('ת')) res = res.replace(ABBR_PT, "פתח תקווה")
            if (res.contains('ב') && res.contains('ש')) res = res.replace(ABBR_BS, "באר שבע")
            if (res.contains("ראשל")) res = res.replace(ABBR_RLZ, "ראשון לציון")
            if (res.contains('י') && res.contains('ם')) res = res.replace(ABBR_JLM, "ירושלים")
            if (res.contains("רק") && res.contains('ל')) res = res.replace(ABBR_RKL, "רכבת קלה")
            if (res.contains("אזה")) res = res.replace(ABBR_EZT, "אזור תעשייה")
            return res
        }

        fun normalizePunctuationRaw(text: String): String {
            if (text.isEmpty()) return ""
            val sb = StringBuilder(text.length)
            var lastWasSpace = true
            for (i in 0 until text.length) {
                val ch = text[i]
                when {
                    ch == '"' || ch == '\'' || ch == '״' || ch == '׳' -> Unit
                    ch == '/' || ch == '\\' || ch == '-' || ch == '–' || ch == '.' || ch == ',' || ch.isWhitespace() -> {
                        if (!lastWasSpace) {
                            sb.append(' ')
                            lastWasSpace = true
                        }
                    }
                    else -> {
                        sb.append(ch.lowercaseChar())
                        lastWasSpace = false
                    }
                }
            }
            val len = sb.length
            if (len > 0 && sb[len - 1] == ' ') {
                sb.setLength(len - 1)
            }
            return sb.toString()
        }

        fun normalizeSearchPunctuation(text: String): String {
            return normalizePunctuationRaw(expandHebrewAbbreviations(text))
        }

        /**
         * נרמול סימטרי לכתיב עברי מלא/חסר (כיכר/ככר, קריית/קרית, תקווה/תקוה, תעשייה/תעשיה)
         * מבלי לכווץ מילים קצרות או לשבש צירופי 'יה' בסוף מילה (כגון דניה / נהריה / נתניה)
         */
        fun normalizeHebrewWordSpelling(word: String): String {
            if (word.length <= 2) return word
            val collapsed = if (word.contains("יי") || word.contains("וו")) {
                word.replace("יי", "י").replace("וו", "ו")
            } else {
                word
            }
            if (collapsed.length <= 3) return collapsed

            val endsWithHe = collapsed[collapsed.length - 1] == 'ה'
            val sb = StringBuilder(collapsed.length)
            val lastIdx = collapsed.length - 1
            for (i in 0..lastIdx) {
                val ch = collapsed[i]
                val isFirst = i == 0
                val isLast = i == lastIdx
                val keepConsonantalYodBeforeHe = endsWithHe && i == lastIdx - 1 && ch == 'י'
                val isMedialMaterLectionis = (ch == 'י' || ch == 'ו') && !isFirst && !isLast && !keepConsonantalYodBeforeHe
                if (!isMedialMaterLectionis) {
                    sb.append(ch)
                }
            }
            return if (sb.length >= 3) sb.toString() else collapsed
        }

        fun normalizeHebrewForSearchRaw(text: String): String {
            val clean = normalizePunctuationRaw(text)
            if (clean.isEmpty()) return ""
            return clean.split(" ")
                .filter { it.isNotEmpty() }
                .joinToString(" ") { normalizeHebrewWordSpelling(it) }
        }

        fun normalizeHebrewForSearch(text: String): String {
            val clean = normalizeSearchPunctuation(text)
            if (clean.isEmpty()) return ""
            return clean.split(" ")
                .filter { it.isNotEmpty() }
                .joinToString(" ") { normalizeHebrewWordSpelling(it) }
        }

        fun wordMatchesToken(word: String, token: String): Boolean {
            if (word.startsWith(token)) return true
            if (word.length >= token.length + 2 &&
                word[0] in HEBREW_PREFIXES &&
                word.regionMatches(1, token, 0, token.length)
            ) {
                return true
            }
            return false
        }

        fun tokensMatchWords(tokens: List<String>, words: List<String>): Boolean {
            if (tokens.isEmpty() || words.isEmpty()) return false
            return tokens.all { tok -> words.any { w -> wordMatchesToken(w, tok) } }
        }

        private fun tokensMatchWordsArray(tokens: List<String>, words: Array<String>): Boolean {
            if (tokens.isEmpty() || words.isEmpty()) return false
            for (tIdx in tokens.indices) {
                val tok = tokens[tIdx]
                var found = false
                for (wIdx in words.indices) {
                    if (wordMatchesToken(words[wIdx], tok)) {
                        found = true
                        break
                    }
                }
                if (!found) return false
            }
            return true
        }

        private fun wordsStartWith(words: Array<String>, target: String): Boolean {
            if (target.isEmpty()) return true
            if (words.isEmpty()) return false
            var tIdx = 0
            val tLen = target.length
            for (wIdx in words.indices) {
                if (wIdx > 0) {
                    if (target[tIdx] != ' ') return false
                    tIdx++
                    if (tIdx == tLen) return true
                }
                val w = words[wIdx]
                for (cIdx in 0 until w.length) {
                    if (target[tIdx] != w[cIdx]) return false
                    tIdx++
                    if (tIdx == tLen) return true
                }
            }
            return false
        }

        fun citiesMatch(cityA: String, cityB: String): Boolean {
            val normA = OperatorTheme.normalizeHebrew(cityA)
            val normB = OperatorTheme.normalizeHebrew(cityB)
            if (normA.isEmpty() || normB.isEmpty()) return false
            if (normA == normB || normA.contains(normB) || normB.contains(normA)) return true
            val aliasA = CITY_ALIASES[normA]
            if (aliasA != null && (aliasA == normB || aliasA.contains(normB) || normB.contains(aliasA))) return true
            val aliasB = CITY_ALIASES[normB]
            if (aliasB != null && (aliasB == normA || aliasB.contains(normA) || normA.contains(aliasB))) return true
            return false
        }
    }

    private fun getStopsSchemaInfo(db: SQLiteDatabase): StopsSchemaInfo {
        var hasStopIdx = false
        var hasParentStation = false
        var hasStopDesc = false
        var hasPlatformCode = false
        try {
            db.rawQuery("PRAGMA table_info(stops)", null).use { cursor ->
                val nameCol = cursor.getColumnIndex("name")
                if (nameCol >= 0) {
                    while (cursor.moveToNext()) {
                        when (cursor.getString(nameCol)) {
                            "stop_idx" -> hasStopIdx = true
                            "parent_station" -> hasParentStation = true
                            "stop_desc" -> hasStopDesc = true
                            "platform_code" -> hasPlatformCode = true
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return StopsSchemaInfo(
            hasStopIdx = hasStopIdx,
            hasParentStation = hasParentStation,
            hasStopDesc = hasStopDesc,
            hasPlatformCode = hasPlatformCode
        )
    }

    private fun hasTableColumn(db: SQLiteDatabase, table: String, column: String): Boolean {
        return try {
            db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
                val nameCol = cursor.getColumnIndex("name")
                if (nameCol >= 0) {
                    while (cursor.moveToNext()) {
                        if (cursor.getString(nameCol) == column) {
                            return true
                        }
                    }
                }
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun classifyTransportKind(
        routeType: String,
        agencyName: String
    ): StopTransportKind {
        return when {
            routeType == "2" || agencyName.contains("רכבת ישראל") -> StopTransportKind.RAIL
            routeType == "0" || agencyName.contains("כפיר") || agencyName.contains("דנקל") || agencyName.contains("תבל") || agencyName.contains("הקלה") ->
                StopTransportKind.LIGHT_RAIL
            else -> StopTransportKind.BUS
        }
    }

    fun warmUpStopIndex() {
        getOrLoadStopIndex()
    }

    private fun getOrLoadStopIndex(): StopSearchIndex? {
        val stamp = databaseProvider.getDatabaseStamp()
        if (stamp.isEmpty()) return null

        val existing = cachedStopIndex
        if (existing != null && existing.stamp == stamp) {
            return existing
        }

        synchronized(stopIndexLock) {
            val currentStamp = databaseProvider.getDatabaseStamp()
            if (currentStamp.isEmpty()) return null
            val again = cachedStopIndex
            if (again != null && again.stamp == currentStamp) {
                return again
            }

            val db = databaseProvider.openReadOnly() ?: return null
            return try {
                val loaded = buildStopSearchIndex(db, currentStamp)
                cachedStopIndex = loaded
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
            val f = normalizeHebrewWordSpelling(w)
            if (f != w) changed = true
            f
        }
        return if (changed) out else words
    }

    private fun addWordKeysToPrefixBuckets(
        words: Array<String>,
        stopArrayIdx: Int,
        buckets: HashMap<String, MutableList<Int>>,
        seenKeysForStop: HashSet<String>
    ) {
        for (i in words.indices) {
            val w = words[i]
            if (w.length >= 2) {
                val k1 = w.substring(0, 2)
                if (seenKeysForStop.add(k1)) {
                    buckets.getOrPut(k1) { ArrayList() }.add(stopArrayIdx)
                }
            }
            if (w.length >= 3 && w[0] in HEBREW_PREFIXES) {
                val k2 = w.substring(1, 3)
                if (seenKeysForStop.add(k2)) {
                    buckets.getOrPut(k2) { ArrayList() }.add(stopArrayIdx)
                }
            }
        }
    }

    private fun buildStopSearchIndex(db: SQLiteDatabase, stamp: String): StopSearchIndex {
        val schema = getStopsSchemaInfo(db)

        val stopKindByIdx = if (schema.hasStopIdx) {
            loadStopKindByStopIdx(db)
        } else {
            ByteArray(0)
        }

        val stopIdxSql = if (schema.hasStopIdx) "stop_idx" else "-1"
        val parentSql = if (schema.hasParentStation) "COALESCE(parent_station, '')" else "''"
        val descSql = if (schema.hasStopDesc) "COALESCE(stop_desc, '')" else "''"

        val kindById = HashMap<String, StopTransportKind>(4096)
        val cityById = HashMap<String, String>(32_000)

        class RawLoadedStop(
            val stopId: String,
            val stopCode: String,
            val name: String,
            val lat: Double?,
            val lon: Double?,
            val parentStation: String,
            val city: String,
            val kind: StopTransportKind
        )

        val rawLoaded = ArrayList<RawLoadedStop>(34_000)

        db.rawQuery(
            """
            SELECT
                $stopIdxSql,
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
                val sIdx = cursor.getInt(0)
                val sId = cursor.getString(1) ?: continue
                val sCode = cursor.getString(2) ?: sId
                val sName = cursor.getString(3) ?: ""
                val lat = if (cursor.isNull(4)) null else cursor.getDouble(4)
                val lon = if (cursor.isNull(5)) null else cursor.getDouble(5)
                val parentId = cursor.getString(6) ?: ""
                val desc = cursor.getString(7) ?: ""
                val city = if (desc.contains("עיר:")) {
                    CITY_REGEX.find(desc)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                } else ""

                val rawKindCode = if (sIdx in stopKindByIdx.indices) stopKindByIdx[sIdx].toInt() else 0
                val kind = when (rawKindCode) {
                    2 -> StopTransportKind.RAIL
                    1 -> StopTransportKind.LIGHT_RAIL
                    else -> StopTransportKind.BUS
                }

                rawLoaded.add(
                    RawLoadedStop(
                        stopId = sId,
                        stopCode = sCode,
                        name = sName,
                        lat = lat,
                        lon = lon,
                        parentStation = parentId,
                        city = city,
                        kind = kind
                    )
                )

                if (kind != StopTransportKind.BUS) {
                    kindById[sId] = mergeTransportKind(kindById[sId], kind)
                    if (parentId.isNotEmpty()) {
                        kindById[parentId] = mergeTransportKind(kindById[parentId], kind)
                    }
                }
                if (city.isNotEmpty()) {
                    cityById[sId] = city
                    if (parentId.isNotEmpty() && parentId !in cityById) {
                        cityById[parentId] = city
                    }
                }
            }
        }

        val byId = HashMap<String, IndexedStop>(rawLoaded.size * 2)
        val stopsArray = arrayOfNulls<IndexedStop>(rawLoaded.size)
        val prefixBuckets = HashMap<String, MutableList<Int>>(16_384)
        val seenKeysForStop = HashSet<String>(16)

        for (i in rawLoaded.indices) {
            val item = rawLoaded[i]
            val resolvedKind = mergeTransportKind(
                item.kind,
                kindById[item.stopId] ?: if (item.parentStation.isNotEmpty()) kindById[item.parentStation] else null
            )
            val resolvedCity = item.city.ifEmpty {
                cityById[item.stopId] ?: if (item.parentStation.isNotEmpty()) cityById[item.parentStation].orEmpty() else ""
            }

            val rawNorm = normalizePunctuationRaw(item.name)
            val expandedText = expandHebrewAbbreviations(item.name)
            val expNorm = if (expandedText == item.name) {
                rawNorm
            } else {
                val normExp = normalizePunctuationRaw(expandedText)
                if (normExp == rawNorm) rawNorm else normExp
            }

            val rawWords = splitWordsToArray(rawNorm)
            val expWords = if (expNorm === rawNorm) rawWords else splitWordsToArray(expNorm)
            val rawFuzzyWords = fuzzyWordsArray(rawWords)
            val expFuzzyWords = if (expWords === rawWords) rawFuzzyWords else fuzzyWordsArray(expWords)

            val indexed = IndexedStop(
                stopId = item.stopId,
                stopCode = item.stopCode,
                name = item.name,
                latitude = item.lat,
                longitude = item.lon,
                parentStation = item.parentStation,
                city = resolvedCity,
                normCity = if (resolvedCity.isNotEmpty()) OperatorTheme.normalizeHebrew(resolvedCity) else "",
                normSimpleName = OperatorTheme.normalizeHebrew(item.name),
                transportKind = resolvedKind,
                rawNormName = rawNorm,
                expNormName = expNorm,
                rawWords = rawWords,
                expWords = expWords,
                rawFuzzyWords = rawFuzzyWords,
                expFuzzyWords = expFuzzyWords
            )

            stopsArray[i] = indexed
            byId[item.stopId] = indexed

            seenKeysForStop.clear()
            addWordKeysToPrefixBuckets(rawWords, i, prefixBuckets, seenKeysForStop)
            if (expWords !== rawWords) {
                addWordKeysToPrefixBuckets(expWords, i, prefixBuckets, seenKeysForStop)
            }
            if (rawFuzzyWords !== rawWords) {
                addWordKeysToPrefixBuckets(rawFuzzyWords, i, prefixBuckets, seenKeysForStop)
            }
            if (expFuzzyWords !== expWords && expFuzzyWords !== rawFuzzyWords) {
                addWordKeysToPrefixBuckets(expFuzzyWords, i, prefixBuckets, seenKeysForStop)
            }
        }

        val prefixIndex = HashMap<String, IntArray>(prefixBuckets.size * 2)
        for ((k, list) in prefixBuckets) {
            prefixIndex[k] = list.toIntArray()
        }

        @Suppress("UNCHECKED_CAST")
        return StopSearchIndex(
            stamp = stamp,
            stops = stopsArray as Array<IndexedStop>,
            byId = byId,
            prefixIndex = prefixIndex
        )
    }

    private fun mergeTransportKind(
        first: StopTransportKind?,
        second: StopTransportKind?
    ): StopTransportKind {
        return when {
            first == StopTransportKind.RAIL || second == StopTransportKind.RAIL -> StopTransportKind.RAIL
            first == StopTransportKind.LIGHT_RAIL || second == StopTransportKind.LIGHT_RAIL -> StopTransportKind.LIGHT_RAIL
            else -> StopTransportKind.BUS
        }
    }

    private fun loadStopKindByStopIdx(db: SQLiteDatabase): ByteArray {
        return try {
            val maxStopIdx = db.rawQuery("SELECT COALESCE(MAX(stop_idx), -1) FROM stops", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else -1
            }
            val maxPatternId = db.rawQuery("SELECT COALESCE(MAX(pattern_id), 0) FROM route_patterns", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
            if (maxStopIdx < 0 || maxPatternId <= 0) return ByteArray(0)

            val patternKind = ByteArray(maxPatternId + 1)
            var hasAnyRailPattern = false
            db.rawQuery(
                """
                SELECT rp.pattern_id, COALESCE(r.route_type, '3'), COALESCE(a.agency_name, '')
                FROM route_patterns rp
                JOIN routes r ON r.route_idx = rp.route_idx
                LEFT JOIN agency a ON a.agency_id = r.agency_id
                WHERE r.route_type IN ('0', '2')
                   OR a.agency_name LIKE '%רכבת%'
                   OR a.agency_name LIKE '%כפיר%'
                   OR a.agency_name LIKE '%דנקל%'
                   OR a.agency_name LIKE '%תבל%'
                   OR a.agency_name LIKE '%הקלה%'
                """.trimIndent(),
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val pId = cursor.getInt(0)
                    if (pId !in patternKind.indices) continue
                    val rType = cursor.getString(1) ?: "3"
                    val agName = cursor.getString(2) ?: ""
                    val kindCode: Byte = when (classifyTransportKind(rType, agName)) {
                        StopTransportKind.RAIL -> 2
                        StopTransportKind.LIGHT_RAIL -> 1
                        StopTransportKind.BUS -> 0
                    }
                    if (kindCode > patternKind[pId]) {
                        patternKind[pId] = kindCode
                        hasAnyRailPattern = true
                    }
                }
            }

            val stopKinds = ByteArray(maxStopIdx + 1)
            if (!hasAnyRailPattern) return stopKinds

            val railPatternIds = ArrayList<Int>()
            for (pId in patternKind.indices) {
                if (patternKind[pId] > 0) railPatternIds.add(pId)
            }

            for (start in railPatternIds.indices step 500) {
                val chunk = railPatternIds.subList(start, minOf(start + 500, railPatternIds.size))
                val placeholders = chunk.joinToString(",") { "?" }
                val args = chunk.map { it.toString() }.toTypedArray()
                db.rawQuery(
                    "SELECT pattern_id, stop_idx FROM route_pattern_stops WHERE pattern_id IN ($placeholders)",
                    args
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val pId = cursor.getInt(0)
                        val sIdx = cursor.getInt(1)
                        if (pId in patternKind.indices && sIdx in stopKinds.indices) {
                            val k = patternKind[pId]
                            if (k > stopKinds[sIdx]) {
                                stopKinds[sIdx] = k
                            }
                        }
                    }
                }
            }

            stopKinds
        } catch (_: Exception) {
            ByteArray(0)
        }
    }

    private fun isAlternativeSuffixToken(token: String, altFromDesc: String): Boolean {
        val clean = token.trim()
        if (clean.isEmpty()) return true
        if (clean.contains("#")) return true
        if (altFromDesc.isNotBlank() && altFromDesc != "#" && clean.equals(altFromDesc, ignoreCase = true)) {
            return true
        }
        if (clean.all { it.isDigit() }) return true
        if (clean.matches(Regex("^\\d+[א-תa-zA-Z]{1,2}$"))) return true
        if (clean.matches(Regex("^[א-תa-zA-Z]\\d+$"))) return true
        if (clean.length == 1 && clean[0] in 'א'..'ת') return true
        return false
    }

    private fun splitStationAndCity(
        rawText: String,
        altFromDesc: String
    ): Pair<String, String> {
        var tokens = rawText.split("-", "–")
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        while (tokens.size >= 2 && isAlternativeSuffixToken(tokens.last(), altFromDesc)) {
            tokens = tokens.dropLast(1)
        }

        if (tokens.size < 2) {
            val single = tokens.firstOrNull()?.replace("#", "")?.trim() ?: rawText.trim()
            return single to ""
        }

        val lastTwo = "${tokens[tokens.size - 2]}-${tokens.last()}"
        val lastThree = if (tokens.size >= 3) {
            "${tokens[tokens.size - 3]}-${tokens[tokens.size - 2]}-${tokens.last()}"
        } else ""

        return when {
            lastThree.replace(" ", "") == "מודיעין-מכבים-רעות" && tokens.size >= 4 -> {
                val city = tokens.takeLast(3).joinToString("-")
                val station = tokens.dropLast(3).joinToString("-")
                station to city
            }
            (lastTwo.replace(" ", "") in setOf("תלאביב-יפו", "בנימינה-גבעתעדה")) && tokens.size >= 3 -> {
                val city = tokens.takeLast(2).joinToString("-")
                val station = tokens.dropLast(2).joinToString("-")
                station to city
            }
            else -> {
                val city = tokens.last().replace("#", "").trim()
                val station = tokens.dropLast(1).joinToString("-")
                station to city
            }
        }
    }

    private fun parseRouteLongName(
        longName: String,
        routeDesc: String = ""
    ): ParsedRouteName {
        val clean = longName.trim()
        if (clean.isEmpty()) return ParsedRouteName("", "", "", "")

        val altFromDesc = routeDesc.split("-", "–").getOrNull(2)?.trim().orEmpty()

        val mainParts = clean.split("<->", "⟷", "<=>")
        if (mainParts.size >= 2) {
            val rawOrigin = mainParts[0].trim()
            val rawDest = mainParts[1].trim()

            val (origStation, origCity) = splitStationAndCity(rawOrigin, altFromDesc)
            val (destStation, destCity) = splitStationAndCity(rawDest, altFromDesc)

            return ParsedRouteName(origStation, origCity, destStation, destCity)
        }

        val parts = clean.split("-", "–").map { it.trim() }.filter { it.isNotEmpty() }
        return when {
            parts.size >= 4 -> ParsedRouteName(parts[0], parts[1], parts[2], parts[3])
            parts.size == 3 -> ParsedRouteName(parts[0], parts[1], parts[2], parts[1])
            parts.size == 2 -> ParsedRouteName(parts[0], "", parts[1], "")
            parts.size == 1 -> ParsedRouteName(parts[0], "", "", "")
            else -> ParsedRouteName("", "", "", "")
        }
    }

    /**
     * נרמול שם תחנת קצה לצורך התאמת כיוונים וחלופות בתחנות מרכזיות (רציפים / הורדה / קומה / מרכזית)
     */
    private fun normalizeTerminalName(stationName: String): String {
        var cleaned = stationName
            .replace("[\"'״׳]".toRegex(), "")
            .replace(Regex("תחנה\\s+מרכזית|ת\\.\\s*מרכזית|ת\\s+מרכזית"), "מרכזית")

        val suffixRegex = Regex("(?:^|[\\s/\\-–])(?:הורדה|איסוף|רציפים|רציף|בינעירוני|עירוני|כניסה|יציאה|קומה\\s*\\d*)(?=$|[\\s/\\-–])")
        var prev: String
        do {
            prev = cleaned
            cleaned = cleaned.replace(suffixRegex, " ")
        } while (cleaned != prev)

        val compact = cleaned
            .replace(Regex("[.\\-–/\\s]+"), "")
            .trim()
            .lowercase()

        return if (compact.isNotEmpty()) compact else OperatorTheme.normalizeHebrew(stationName)
    }

    fun isCircularLine(line: TransitLine): Boolean {
        val normOrig = normalizeTerminalName(line.originName)
        val normDest = normalizeTerminalName(line.destinationName)
        if (normOrig.isBlank() || normDest.isBlank()) return false
        if (normOrig != normDest) return false
        val origCity = line.originCity
        val destCity = line.destinationCity
        return origCity.isBlank() || destCity.isBlank() || citiesMatch(origCity, destCity)
    }

    private fun parseActiveWindowMinutes(window: String): Int? {
        val match = Regex("(\\d{1,2}):(\\d{2})\\s*[\\-–]\\s*(\\d{1,2}):(\\d{2})").find(window) ?: return null
        val h1 = match.groupValues[1].toIntOrNull() ?: return null
        val m1 = match.groupValues[2].toIntOrNull() ?: return null
        val h2 = match.groupValues[3].toIntOrNull() ?: return null
        val m2 = match.groupValues[4].toIntOrNull() ?: return null
        val start = h1 * 60 + m1
        var end = h2 * 60 + m2
        if (end < start) end += 24 * 60
        return end - start
    }

    private fun isMinorTimeVariant(line: TransitLine): Boolean {
        val w = line.activeWindow.trim()
        if (w.isEmpty()) return false
        if (!line.isPrimaryAlt) return true
        if (w.startsWith("בשעה") || w.contains("שישי") || w.contains("שבת") || w.contains("מוצ")) {
            return true
        }
        val spanMins = parseActiveWindowMinutes(w)
        if (spanMins != null && spanMins <= 240) {
            return true
        }
        return false
    }

    private fun isMinorTimeBundle(bundle: PairedRouteBundle): Boolean {
        return isMinorTimeVariant(bundle.forward.primaryLine) &&
            (bundle.backward == null || isMinorTimeVariant(bundle.backward.primaryLine))
    }

    private fun routeSelectColumns(hasV7: Boolean): String {
        return if (hasV7) {
            """
                r.route_id,
                COALESCE(r.route_short_name, ''),
                COALESCE(r.route_long_name, ''),
                COALESCE(r.agency_id, ''),
                COALESCE(a.agency_name, ''),
                COALESCE(r.route_type, ''),
                COALESCE(r.route_desc, ''),
                COALESCE(r.office_line_id, ''),
                COALESCE(r.direction_code, ''),
                COALESCE(r.line_alternative, ''),
                COALESCE(r.origin_city, ''),
                COALESCE(r.dest_city, ''),
                COALESCE(r.active_window, ''),
                COALESCE(r.is_primary_alt, 1)
            """.trimIndent()
        } else {
            """
                r.route_id,
                COALESCE(r.route_short_name, ''),
                COALESCE(r.route_long_name, ''),
                COALESCE(r.agency_id, ''),
                COALESCE(a.agency_name, ''),
                COALESCE(r.route_type, ''),
                COALESCE(r.route_desc, '')
            """.trimIndent()
        }
    }

    private fun readTransitLine(cursor: Cursor, hasV7: Boolean): TransitLine {
        val routeId = cursor.getString(0) ?: ""
        val shortName = cursor.getString(1) ?: ""
        val longName = cursor.getString(2) ?: ""
        val agencyId = cursor.getString(3) ?: ""
        val agencyName = cursor.getString(4) ?: ""
        val routeType = cursor.getString(5) ?: ""
        val routeDesc = if (cursor.columnCount > 6) cursor.getString(6) ?: "" else ""

        val parsed = parseRouteLongName(longName, routeDesc)

        val officeLineId = if (hasV7 && cursor.columnCount > 7) cursor.getString(7) ?: "" else ""
        val directionCode = if (hasV7 && cursor.columnCount > 8) cursor.getString(8) ?: "" else ""
        val lineAlternative = if (hasV7 && cursor.columnCount > 9) cursor.getString(9) ?: "" else ""
        val dbOriginCity = if (hasV7 && cursor.columnCount > 10) cursor.getString(10)?.trim().orEmpty() else ""
        val dbDestCity = if (hasV7 && cursor.columnCount > 11) cursor.getString(11)?.trim().orEmpty() else ""
        val activeWindow = if (hasV7 && cursor.columnCount > 12) cursor.getString(12) ?: "" else ""
        val isPrimaryAlt = if (hasV7 && cursor.columnCount > 13) cursor.getInt(13) != 0 else true

        return TransitLine(
            routeId = routeId,
            lineNumber = shortName,
            name = longName,
            agencyId = agencyId,
            agencyName = agencyName,
            routeType = routeType,
            originName = parsed.originStation.ifBlank { longName },
            destinationName = parsed.destStation,
            originCity = dbOriginCity.ifBlank { parsed.originCity },
            destinationCity = dbDestCity.ifBlank { parsed.destCity },
            routeDesc = routeDesc,
            officeLineId = officeLineId,
            directionCode = directionCode,
            lineAlternative = lineAlternative,
            activeWindow = activeWindow,
            isPrimaryAlt = isPrimaryAlt
        )
    }

    private fun queryLines(
        sqlBuilder: (hasV7: Boolean) -> String,
        args: Array<String>
    ): List<TransitLine> {
        val db = databaseProvider.openReadOnly() ?: return emptyList()

        return try {
            val hasV7 = hasTableColumn(db, "routes", "office_line_id")
            val sql = sqlBuilder(hasV7)
            db.rawQuery(sql, args).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        add(readTransitLine(cursor, hasV7))
                    }
                }
            }
        } finally {
            db.close()
        }
    }

    fun searchLines(
        searchText: String,
        limit: Int = 100
    ): List<TransitLine> {
        val query = searchText.trim()
        if (query.isEmpty()) return emptyList()

        return queryLines(
            sqlBuilder = { hasV7 ->
                """
                SELECT
                    ${routeSelectColumns(hasV7)}
                FROM routes r
                LEFT JOIN agency a ON a.agency_id = r.agency_id
                WHERE
                    r.route_short_name LIKE ?
                ORDER BY
                    CASE WHEN r.route_short_name = ? THEN 0 ELSE 1 END,
                    r.route_short_name
                LIMIT ?
                """.trimIndent()
            },
            args = arrayOf(
                "$query%",
                query,
                limit.coerceIn(1, 500).toString()
            )
        )
    }

    private fun extractCity(placeName: String): String {
        val clean = placeName.trim()
        if (clean.isEmpty()) return ""
        val parts = clean.split("-", "–")
        if (parts.size >= 2) {
            val candidate = parts.last().trim()
            if (candidate.isNotEmpty() && !candidate.startsWith("רציף") && !candidate.startsWith("ת. מרכזית")) {
                return candidate
            }
            return parts.first().trim()
        }
        return clean
    }

    private fun formatCityHeader(origin: String, destination: String): String {
        val cityA = origin.trim().ifEmpty { extractCity(origin) }
        val cityB = destination.trim().ifEmpty { extractCity(destination) }

        if (cityA.isBlank() && cityB.isBlank()) return ""
        if (cityA.isBlank()) return cityB
        if (cityB.isBlank()) return cityA

        return if (citiesMatch(cityA, cityB)) {
            cityA
        } else {
            "$cityA ⟷ $cityB"
        }
    }

    private fun resolvedDirectionCode(line: TransitLine): String {
        return line.directionCode.ifBlank {
            line.routeDesc.split("-", "–").getOrNull(1)?.trim().orEmpty()
        }
    }

    private fun resolvedAlternativeCode(line: TransitLine): String {
        return line.lineAlternative.ifBlank {
            line.routeDesc.split("-", "–").getOrNull(2)?.trim().orEmpty()
        }
    }

    private fun alternativeSortKey(line: TransitLine): Triple<Int, Int, String> {
        val primaryRank = if (line.isPrimaryAlt) 0 else 1
        val windowRank = if (line.activeWindow.isBlank()) 0 else 1
        val alt = resolvedAlternativeCode(line)
        val isCanonicalSymbol = alt.isEmpty() || alt == "#" || alt == "0" || alt == "1" || alt == "2"
        return Triple(primaryRank * 2 + windowRank, if (isCanonicalSymbol) 0 else 1, alt)
    }

    private fun buildPairedBundles(linesList: List<TransitLine>): List<PairedRouteBundle> {
        val fallbackCityA = linesList.firstNotNullOfOrNull { it.originCity.ifBlank { null } }.orEmpty()
        val fallbackCityB = linesList.firstNotNullOfOrNull { it.destinationCity.ifBlank { null } }.orEmpty()

        // איחוד מסלולים באותו כיוון שחולקים את אותם מוצא, יעד וערים (ללא פיצול מלאכותי לפי altCode)
        val bundleMap = linkedMapOf<String, MutableList<TransitLine>>()
        for (line in linesList) {
            val dirCode = resolvedDirectionCode(line)
            val normOrig = normalizeTerminalName(line.originName)
            val normDest = normalizeTerminalName(line.destinationName)
            val normOrigCity = OperatorTheme.normalizeHebrew(line.originCity)
            val normDestCity = OperatorTheme.normalizeHebrew(line.destinationCity)
            val key = "$dirCode|$normOrig|$normDest|$normOrigCity|$normDestCity"
            bundleMap.getOrPut(key) { mutableListOf() }.add(line)
        }

        val bundles = bundleMap.values.map { rawGroup ->
            val sorted = rawGroup.sortedWith(
                compareBy<TransitLine> { alternativeSortKey(it).first }
                    .thenBy { alternativeSortKey(it).second }
                    .thenBy { alternativeSortKey(it).third }
            )
            val primary = sorted.first()
            val dirCode = resolvedDirectionCode(primary)
            val altCode = resolvedAlternativeCode(primary)
            val normOrig = normalizeTerminalName(primary.originName)
            val normDest = normalizeTerminalName(primary.destinationName)
            val cOrig = primary.originCity.ifBlank { if (dirCode == "2") fallbackCityB else fallbackCityA }
            val cDest = primary.destinationCity.ifBlank { if (dirCode == "2") fallbackCityA else fallbackCityB }
            val normOrigCity = OperatorTheme.normalizeHebrew(cOrig)
            val normDestCity = OperatorTheme.normalizeHebrew(cDest)
            val isIntercity = normOrigCity.isNotBlank() && normDestCity.isNotBlank() && !citiesMatch(cOrig, cDest)
            val isCircular = normOrig.isNotBlank() && normOrig == normDest &&
                (normOrigCity.isEmpty() || normDestCity.isEmpty() || citiesMatch(cOrig, cDest))

            DirectionBundle(
                dirCode = dirCode,
                altCode = altCode,
                primaryLine = primary,
                lines = sorted,
                normOrig = normOrig,
                normDest = normDest,
                normOrigCity = normOrigCity,
                normDestCity = normDestCity,
                isIntercity = isIntercity,
                isCircular = isCircular
            )
        }.sortedWith(
            compareBy<DirectionBundle>(
                { alternativeSortKey(it.primaryLine).first },
                { when (it.dirCode) { "1" -> 0; "2" -> 1; "3" -> 2; else -> 3 } },
                { alternativeSortKey(it.primaryLine).second },
                { -it.lines.size }
            )
        )

        val used = BooleanArray(bundles.size)
        val pairs = mutableListOf<PairedRouteBundle>()

        fun matchScore(a: DirectionBundle, b: DirectionBundle): Int {
            // מסלול סיבובי אינו מזווג כהלוך/חזור
            if (a.isCircular || b.isCircular) return 0

            val differentDir = a.dirCode.isNotEmpty() && b.dirCode.isNotEmpty() && a.dirCode != b.dirCode
            val bothPrimaryDirs = a.dirCode in setOf("1", "2") && b.dirCode in setOf("1", "2") && a.dirCode != b.dirCode
            if (a.dirCode.isNotEmpty() && b.dirCode.isNotEmpty() && a.dirCode == b.dirCode) {
                return 0
            }

            val aAlts = a.lines.map { resolvedAlternativeCode(it) }.filter { it.isNotEmpty() }.toSet()
            val bAlts = b.lines.map { resolvedAlternativeCode(it) }.filter { it.isNotEmpty() }.toSet()
            val sameAltBonus = if (aAlts.any { it in bAlts }) 50 else 0
            val sameWindowBonus = if (a.primaryLine.activeWindow.isBlank() == b.primaryLine.activeWindow.isBlank()) 100 else 0
            val dirBonus = if (bothPrimaryDirs) 20 else if (differentDir) 10 else 0

            // התאמה מלאה: מוצא מול יעד בשני הקצוות
            if (a.normOrig.isNotBlank() && a.normDest.isNotBlank() &&
                a.normOrig == b.normDest && a.normDest == b.normOrig
            ) {
                return 500 + sameWindowBonus + sameAltBonus + dirBonus
            }

            // התאמה בינעירונית: הערים הפוכות ולפחות מסוף אחד תואם (למשל רציף/תחנה תפעולית שונה)
            if (a.isIntercity && b.isIntercity &&
                a.normOrigCity == b.normDestCity && a.normDestCity == b.normOrigCity
            ) {
                val partialTerminal = if (a.normOrig == b.normDest || a.normDest == b.normOrig) 60 else 0
                return 300 + partialTerminal + sameWindowBonus + sameAltBonus + dirBonus
            }

            // התאמה עירונית: כיוונים מנוגדים (1 מול 2) שחולקים לפחות תחנת קצה אחת (מוצא מול יעד)
            if (!a.isIntercity && !b.isIntercity &&
                bothPrimaryDirs &&
                ((a.normDest.isNotBlank() && a.normDest == b.normOrig) ||
                    (a.normOrig.isNotBlank() && a.normOrig == b.normDest))
            ) {
                return 200 + sameWindowBonus + sameAltBonus + dirBonus
            }

            return 0
        }

        // ממיינים זוגות פוטנציאליים לפי הציון הגבוה ביותר כדי שמסלולים תואמים לחלוטין יזווגו תמיד לפני חלקיים
        data class CandidatePair(val i: Int, val j: Int, val score: Int)
        val candidatePairs = mutableListOf<CandidatePair>()
        for (i in bundles.indices) {
            for (j in (i + 1) until bundles.size) {
                val s = matchScore(bundles[i], bundles[j])
                if (s > 0) {
                    candidatePairs.add(CandidatePair(i, j, s))
                }
            }
        }
        candidatePairs.sortByDescending { it.score }

        val pairedWith = IntArray(bundles.size) { -1 }
        for (cand in candidatePairs) {
            if (!used[cand.i] && !used[cand.j]) {
                used[cand.i] = true
                used[cand.j] = true
                pairedWith[cand.i] = cand.j
            }
        }

        for (i in bundles.indices) {
            val partnerIdx = pairedWith[i]
            if (partnerIdx >= 0) {
                val first = bundles[i]
                val second = bundles[partnerIdx]
                if (first.dirCode == "2" && second.dirCode == "1") {
                    pairs.add(PairedRouteBundle(forward = second, backward = first))
                } else {
                    pairs.add(PairedRouteBundle(forward = first, backward = second))
                }
            } else if (!used[i]) {
                used[i] = true
                pairs.add(PairedRouteBundle(forward = bundles[i], backward = null))
            }
        }

        return pairs
    }

    private fun getRouteIdsPassingThroughCity(
        routeIds: List<String>,
        cityName: String
    ): Set<String> {
        if (routeIds.isEmpty() || cityName.isBlank()) return emptySet()
        val index = getOrLoadStopIndex() ?: return emptySet()
        val db = databaseProvider.openReadOnly() ?: return emptySet()
        val matchingRouteIds = HashSet<String>()
        try {
            val cleanIds = routeIds.distinct()
            for (start in cleanIds.indices step 400) {
                val chunk = cleanIds.subList(start, minOf(start + 400, cleanIds.size))
                val placeholders = chunk.joinToString(",") { "?" }
                db.rawQuery(
                    """
                    SELECT DISTINCT r.route_id, s.stop_id
                    FROM routes r
                    JOIN route_patterns rp ON rp.route_idx = r.route_idx
                    JOIN route_pattern_stops rps ON rps.pattern_id = rp.pattern_id
                    JOIN stops s ON s.stop_idx = rps.stop_idx
                    WHERE r.route_id IN ($placeholders)
                    """.trimIndent(),
                    chunk.toTypedArray()
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val rId = cursor.getString(0) ?: continue
                        if (rId in matchingRouteIds) continue
                        val sId = cursor.getString(1) ?: continue
                        val stopCity = index.byId[sId]?.city.orEmpty()
                        if (stopCity.isNotEmpty() && citiesMatch(stopCity, cityName)) {
                            matchingRouteIds.add(rId)
                        }
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            db.close()
        }
        return matchingRouteIds
    }

    fun searchGroupedLines(
        query: String = "",
        cityFilter: String = "",
        agencyFilter: String = "",
        limit: Int = 100,
        preferredCity: String = ""
    ): List<GroupedTransitLine> {
        val cleanQuery = query.trim()
        val cleanCity = cityFilter.trim()
        val cleanAgency = agencyFilter.trim()

        if (cleanQuery.isEmpty() && cleanCity.isEmpty() && cleanAgency.isEmpty()) {
            return emptyList()
        }

        val conditions = mutableListOf<String>()
        val args = mutableListOf<String>()

        if (cleanQuery.isNotEmpty()) {
            conditions.add("r.route_short_name LIKE ?")
            args.add("$cleanQuery%")
        }

        if (cleanAgency.isNotEmpty()) {
            when (cleanAgency) {
                "אגד" -> {
                    conditions.add("a.agency_name LIKE ? AND a.agency_name NOT LIKE ?")
                    args.add("%אגד%")
                    args.add("%דרך אגד%")
                }
                "דן" -> {
                    conditions.add("a.agency_name LIKE ? AND a.agency_name NOT LIKE ? AND a.agency_name NOT LIKE ?")
                    args.add("%דן%")
                    args.add("%דן בדרום%")
                    args.add("%דן באר שבע%")
                }
                else -> {
                    conditions.add("a.agency_name LIKE ?")
                    args.add("%$cleanAgency%")
                }
            }
        }

        val whereClause = if (conditions.isNotEmpty()) "WHERE " + conditions.joinToString(" AND ") else ""
        val sqlFetchLimit = if (cleanCity.isNotEmpty()) {
            maxOf(limit * 40, 8000)
        } else {
            (limit * 15).coerceIn(1, 5000)
        }

        val rawLines = queryLines(
            sqlBuilder = { hasV7 ->
                """
                SELECT
                    ${routeSelectColumns(hasV7)}
                FROM routes r
                LEFT JOIN agency a ON a.agency_id = r.agency_id
                $whereClause
                ORDER BY
                    CASE WHEN r.route_short_name = ? THEN 0 ELSE 1 END,
                    r.route_short_name,
                    r.route_id
                LIMIT ?
                """.trimIndent()
            },
            args = (args + listOf(cleanQuery, sqlFetchLimit.toString())).toTypedArray()
        )

        val lineRefGroups = linkedMapOf<String, MutableList<TransitLine>>()
        for (line in rawLines) {
            val lineRef = line.officeLineId.ifBlank {
                line.routeDesc.split("-", "–").getOrNull(0)?.trim().orEmpty()
            }

            val key = if (lineRef.isNotEmpty()) {
                "${line.agencyId}_${line.lineNumber}_${lineRef}"
            } else {
                val cA = line.originCity.ifBlank { extractCity(line.originName) }
                val cB = line.destinationCity.ifBlank { extractCity(line.destinationName) }
                "${line.agencyId}_${line.lineNumber}_${formatCityHeader(cA, cB)}"
            }

            lineRefGroups.getOrPut(key) { mutableListOf() }.add(line)
        }

        val result = mutableListOf<GroupedTransitLine>()

        for ((_, linesList) in lineRefGroups) {
            val pairedBundles = buildPairedBundles(linesList)
            val fallbackCityA = linesList.firstNotNullOfOrNull { it.originCity.ifBlank { null } }.orEmpty()
            val fallbackCityB = linesList.firstNotNullOfOrNull { it.destinationCity.ifBlank { null } }.orEmpty()

            val cityFilteredBundles = if (cleanCity.isNotEmpty()) {
                val normCity = OperatorTheme.normalizeHebrew(cleanCity)
                pairedBundles.filter { bundle ->
                    val forward = bundle.forward.primaryLine
                    val backward = bundle.backward?.primaryLine
                    val cityA = forward.originCity.ifBlank { backward?.destinationCity.orEmpty() }.ifBlank { fallbackCityA }
                    val cityB = forward.destinationCity.ifBlank { backward?.originCity.orEmpty() }.ifBlank { fallbackCityB }
                    val normOrigCity = OperatorTheme.normalizeHebrew(cityA)
                    val normDestCity = OperatorTheme.normalizeHebrew(cityB)
                    normOrigCity.contains(normCity) ||
                        normDestCity.contains(normCity) ||
                        citiesMatch(cityA, cleanCity) ||
                        citiesMatch(cityB, cleanCity)
                }
            } else {
                pairedBundles
            }

            if (cityFilteredBundles.isEmpty()) continue

            // כרטיסייה אחת לכל קו: בוחרים את החבילה הראשית ומאחדים את כל החלופות תחתיה
            val sortedBundles = cityFilteredBundles.sortedWith(
                compareBy<PairedRouteBundle>(
                    { if (isMinorTimeBundle(it)) 1 else 0 },
                    { alternativeSortKey(it.forward.primaryLine).first },
                    { alternativeSortKey(it.forward.primaryLine).second },
                    { if (it.backward != null) 0 else 1 },
                    { -it.forward.lines.size }
                )
            )
            val mainBundle = sortedBundles.first()
            val forward = mainBundle.forward.primaryLine
            val backward = mainBundle.backward?.primaryLine
                ?: sortedBundles.firstNotNullOfOrNull { it.backward?.primaryLine }

            val originStation = forward.originName.ifBlank { forward.name }
            val destStation = forward.destinationName.ifBlank { backward?.originName.orEmpty() }

            val cityA = forward.originCity
                .ifBlank { backward?.destinationCity.orEmpty() }
                .ifBlank { fallbackCityA }
            val cityB = forward.destinationCity
                .ifBlank { backward?.originCity.orEmpty() }
                .ifBlank { fallbackCityB }

            val isUrban = cityA.isNotBlank() && cityB.isNotBlank() && citiesMatch(cityA, cityB)

            val cityHeader = if (isUrban || cityB.isBlank()) {
                cityA.ifBlank { cityB }
            } else {
                "$cityA ⟷ $cityB"
            }

            val allForwardRouteIds = sortedBundles.flatMap { it.forward.routeIds }.distinct()
            val allBackwardRouteIds = sortedBundles.flatMap { it.backward?.routeIds.orEmpty() }.distinct()
            val minorBundlesCount = sortedBundles.count { isMinorTimeBundle(it) }
            val otherMajorBundlesCount = (sortedBundles.size - minorBundlesCount - if (!isMinorTimeBundle(mainBundle)) 1 else 0).coerceAtLeast(0)
            val sameEndpointExtras = (mainBundle.forward.lines.size - 1).coerceAtLeast(0) +
                ((mainBundle.backward?.lines?.size ?: 1) - 1).coerceAtLeast(0)
            val totalExtras = (sortedBundles.size - 1).coerceAtLeast(0) + sameEndpointExtras
            val isCircularCard = mainBundle.forward.isCircular && backward == null

            val label = when {
                isCircularCard ->
                    appContext.getString(R.string.line_circular)
                minorBundlesCount > 0 && otherMajorBundlesCount == 0 && sameEndpointExtras == 0 ->
                    appContext.resources.getQuantityString(
                        R.plurals.line_extra_time_variants,
                        minorBundlesCount,
                        minorBundlesCount
                    )
                totalExtras > 0 ->
                    appContext.resources.getQuantityString(
                        R.plurals.line_extra_routes,
                        totalExtras,
                        totalExtras
                    )
                else -> ""
            }

            result.add(
                GroupedTransitLine(
                    lineNumber = forward.lineNumber,
                    agencyName = forward.agencyName,
                    agencyId = forward.agencyId,
                    routeType = forward.routeType,
                    cityHeader = cityHeader,
                    primaryOrigin = originStation,
                    primaryDestination = destStation,
                    forwardLine = forward,
                    backwardLine = backward,
                    isUrban = isUrban,
                    alternativeLabel = label,
                    forwardRouteIds = allForwardRouteIds,
                    backwardRouteIds = allBackwardRouteIds,
                    isCircular = isCircularCard,
                    extraVariantsCount = totalExtras,
                    hasTimeVariants = minorBundlesCount > 0
                )
            )
        }

        val sortedResult = if (preferredCity.isNotBlank()) {
            val needStopLookupIds = mutableListOf<String>()
            val directCityMatch = BooleanArray(result.size)
            for (i in result.indices) {
                val item = result[i]
                val matchesEndpoints = citiesMatch(item.forwardLine.originCity, preferredCity) ||
                    citiesMatch(item.forwardLine.destinationCity, preferredCity) ||
                    citiesMatch(item.cityHeader, preferredCity)
                directCityMatch[i] = matchesEndpoints
                if (!matchesEndpoints) {
                    needStopLookupIds.add(item.forwardLine.routeId)
                    item.backwardLine?.routeId?.let { needStopLookupIds.add(it) }
                }
            }

            val passingRouteIds = if (needStopLookupIds.isNotEmpty()) {
                getRouteIdsPassingThroughCity(needStopLookupIds, preferredCity)
            } else {
                emptySet()
            }

            result.indices.sortedWith(
                compareBy<Int>(
                    { idx ->
                        val item = result[idx]
                        if (cleanQuery.isNotEmpty() && item.lineNumber.equals(cleanQuery, ignoreCase = true)) 0 else 1
                    },
                    { idx ->
                        val item = result[idx]
                        when {
                            directCityMatch[idx] -> 0
                            item.forwardLine.routeId in passingRouteIds ||
                                (item.backwardLine?.routeId in passingRouteIds) -> 1
                            else -> 2
                        }
                    },
                    { idx -> idx }
                )
            ).map { result[it] }
        } else {
            result
        }

        return sortedResult.take(limit)
    }

    fun getLine(routeId: String): TransitLine? {
        return queryLines(
            sqlBuilder = { hasV7 ->
                """
                SELECT
                    ${routeSelectColumns(hasV7)}
                FROM routes r
                LEFT JOIN agency a ON a.agency_id = r.agency_id
                WHERE r.route_id = ?
                LIMIT 1
                """.trimIndent()
            },
            args = arrayOf(routeId)
        ).firstOrNull()
    }

    fun getLineDetailsContext(routeId: String): LineDetailsContext {
        val currentLine = getLine(routeId) ?: return LineDetailsContext(
            alternatives = emptyList(),
            activeAlternativeIndex = 0,
            subVariants = emptyList(),
            oppositeRouteIds = emptyList(),
            isCircular = false
        )

        val authOfficeLineId = currentLine.officeLineId
        val lineRef = authOfficeLineId.ifBlank {
            currentLine.routeDesc.split("-", "–").getOrNull(0)?.trim().orEmpty()
        }

        val siblingLines = if (authOfficeLineId.isNotBlank()) {
            queryLines(
                sqlBuilder = { hasV7 ->
                    """
                    SELECT
                        ${routeSelectColumns(hasV7)}
                    FROM routes r
                    LEFT JOIN agency a ON a.agency_id = r.agency_id
                    WHERE r.office_line_id = ?
                    ORDER BY r.route_id
                    LIMIT 150
                    """.trimIndent()
                },
                args = arrayOf(authOfficeLineId)
            )
        } else {
            queryLines(
                sqlBuilder = { hasV7 ->
                    """
                    SELECT
                        ${routeSelectColumns(hasV7)}
                    FROM routes r
                    LEFT JOIN agency a ON a.agency_id = r.agency_id
                    WHERE r.route_short_name = ?
                      AND r.agency_id = ?
                    ORDER BY r.route_id
                    LIMIT 100
                    """.trimIndent()
                },
                args = arrayOf(currentLine.lineNumber, currentLine.agencyId)
            ).filter { candidate ->
                if (lineRef.isNotEmpty()) {
                    candidate.routeDesc.split("-", "–").getOrNull(0)?.trim() == lineRef
                } else {
                    val curHeader = formatCityHeader(currentLine.originCity, currentLine.destinationCity)
                    val candHeader = formatCityHeader(candidate.originCity, candidate.destinationCity)
                    curHeader.isBlank() || candHeader.isBlank() || curHeader == candHeader
                }
            }
        }

        if (siblingLines.isEmpty()) {
            return LineDetailsContext(
                alternatives = listOf(
                    LineAlternativeOption(
                        index = 0,
                        label = appContext.getString(R.string.line_alt_numbered, 1),
                        primaryLine = currentLine,
                        routeIds = listOf(currentLine.routeId),
                        oppositeRouteIds = emptyList(),
                        differenceSummary = "",
                        activeWindow = currentLine.activeWindow,
                        isPrimary = currentLine.isPrimaryAlt,
                        isMinor = isMinorTimeVariant(currentLine)
                    )
                ),
                activeAlternativeIndex = 0,
                subVariants = emptyList(),
                oppositeRouteIds = emptyList(),
                isCircular = isCircularLine(currentLine)
            )
        }

        val pairedBundles = buildPairedBundles(siblingLines)

        var activePairIdx = pairedBundles.indexOfFirst { pair ->
            pair.forward.lines.any { it.routeId == routeId } ||
                (pair.backward?.lines?.any { it.routeId == routeId } == true)
        }
        if (activePairIdx < 0) activePairIdx = 0

        val activePair = pairedBundles[activePairIdx]
        val isBackwardSide = activePair.backward?.lines?.any { it.routeId == routeId } == true

        val alternativeSides = pairedBundles.mapIndexedNotNull { idx, pair ->
            val activeBundle = if (isBackwardSide) {
                pair.backward ?: pair.forward
            } else {
                pair.forward
            }
            val oppositeBundle = if (isBackwardSide) {
                if (pair.backward != null) pair.forward else null
            } else {
                pair.backward
            }
            Triple(idx, activeBundle, oppositeBundle)
        }.sortedWith(
            compareBy<Triple<Int, DirectionBundle, DirectionBundle?>>(
                { if (isMinorTimeVariant(it.second.primaryLine)) 1 else 0 },
                { alternativeSortKey(it.second.primaryLine).first },
                { alternativeSortKey(it.second.primaryLine).second },
                { -it.second.lines.size }
            )
        )

        val stopsByRoute = mutableMapOf<String, List<String>>()
        for ((_, bundle, _) in alternativeSides) {
            for (l in bundle.lines) {
                if (l.routeId !in stopsByRoute) {
                    stopsByRoute[l.routeId] = getStopsForLine(l.routeId, 300).map { it.name }
                }
            }
        }

        fun buildDiffSummary(
            myLine: TransitLine,
            myStops: List<String>,
            otherStopsList: List<List<String>>,
            orig: String,
            dest: String,
            activeWindow: String
        ): String {
            val stopsCountText = appContext.resources.getQuantityString(
                R.plurals.line_stops_count,
                myStops.size,
                myStops.size
            )
            if (otherStopsList.isEmpty()) {
                return if (activeWindow.isNotBlank()) "$activeWindow • $stopsCountText" else stopsCountText
            }
            val allOtherStops = otherStopsList.flatten().toSet()
            val uniqueToMe = myStops.filter { it !in allOtherStops }
            val commonToOthers = otherStopsList.firstOrNull()?.filter { it !in myStops.toSet() }.orEmpty()

            return buildString {
                if (activeWindow.isNotBlank()) {
                    append(activeWindow)
                }
                if (orig.isNotBlank() && dest.isNotBlank()) {
                    if (isNotEmpty()) append(" • ")
                    append(appContext.getString(R.string.line_origin_to_dest_arrow, orig, dest))
                }
                if (uniqueToMe.isNotEmpty()) {
                    if (isNotEmpty()) append(" • ")
                    append(appContext.getString(R.string.line_diff_passes_via, uniqueToMe.take(2).joinToString(", ")))
                } else if (commonToOthers.isNotEmpty()) {
                    if (isNotEmpty()) append(" • ")
                    append(appContext.getString(R.string.line_diff_without, commonToOthers.take(2).joinToString(", ")))
                } else if (activeWindow.isBlank()) {
                    val altDesc = resolvedAlternativeCode(myLine)
                    append(appContext.getString(R.string.line_diff_same_endpoints_prefix))
                    if (altDesc.isNotBlank() && altDesc != "#") {
                        append(appContext.getString(R.string.line_diff_alt_schedule_diff, altDesc))
                    } else {
                        append(appContext.getString(R.string.line_diff_schedule_diff))
                    }
                }
                if (isNotEmpty()) append(" ")
                append("($stopsCountText)")
            }
        }

        val distinctDestsCount = alternativeSides.map { normalizeTerminalName(it.second.primaryLine.destinationName) }.distinct().size
        val distinctOrigsCount = alternativeSides.map { normalizeTerminalName(it.second.primaryLine.originName) }.distinct().size

        val alternatives = alternativeSides.mapIndexed { listIdx, (pairIdx, bundle, oppBundle) ->
            val pLine = bundle.primaryLine
            val primaryStops = stopsByRoute[pLine.routeId].orEmpty()
            val otherPrimaryStops = alternativeSides
                .filterIndexed { otherIdx, _ -> otherIdx != listIdx }
                .map { stopsByRoute[it.second.primaryLine.routeId].orEmpty() }

            val summary = buildDiffSummary(
                myLine = pLine,
                myStops = primaryStops,
                otherStopsList = otherPrimaryStops,
                orig = pLine.originName,
                dest = pLine.destinationName,
                activeWindow = pLine.activeWindow
            )

            val shortDesc = when {
                distinctDestsCount > 1 && pLine.destinationName.isNotBlank() ->
                    pLine.destinationName.substringBefore("/").trim()
                distinctOrigsCount > 1 && pLine.originName.isNotBlank() ->
                    appContext.getString(
                        R.string.line_from_origin_short,
                        pLine.originName.substringBefore("/").trim()
                    )
                pLine.activeWindow.isNotBlank() -> pLine.activeWindow
                else -> ""
            }

            LineAlternativeOption(
                index = pairIdx,
                label = appContext.getString(R.string.line_alt_numbered, listIdx + 1),
                primaryLine = pLine,
                routeIds = bundle.routeIds,
                oppositeRouteIds = oppBundle?.routeIds ?: emptyList(),
                differenceSummary = summary,
                activeWindow = pLine.activeWindow,
                isPrimary = pLine.isPrimaryAlt,
                shortDescriptor = shortDesc,
                isMinor = isMinorTimeVariant(pLine)
            )
        }

        val resolvedActiveAltIndex = alternatives.indexOfFirst { routeId in it.routeIds }.coerceAtLeast(0)
        val activeAlt = alternatives.getOrNull(resolvedActiveAltIndex)
        val activeSubIds = activeAlt?.routeIds ?: listOf(routeId)
        val linesByRouteId = siblingLines.associateBy { it.routeId }

        val subVariants = if (activeSubIds.size > 1) {
            activeSubIds.mapIndexed { idx, subId ->
                val subLine = linesByRouteId[subId]
                val myStops = stopsByRoute[subId].orEmpty()
                val others = activeSubIds.filter { it != subId }.map { stopsByRoute[it].orEmpty() }
                val allOtherSet = others.flatten().toSet()
                val unique = myStops.filter { it !in allOtherSet }
                val omitted = others.firstOrNull()?.filter { it !in myStops.toSet() }.orEmpty()
                val win = subLine?.activeWindow.orEmpty()
                val stopsCountText = appContext.resources.getQuantityString(
                    R.plurals.line_stops_count,
                    myStops.size,
                    myStops.size
                )

                val diff = when {
                    unique.isNotEmpty() -> {
                        val prefix = if (win.isNotBlank()) "$win • " else ""
                        prefix + appContext.getString(
                            R.string.line_subvariant_via_stops,
                            unique.take(2).joinToString(", "),
                            stopsCountText
                        )
                    }
                    omitted.isNotEmpty() -> {
                        val prefix = if (win.isNotBlank()) "$win • " else ""
                        prefix + appContext.getString(
                            R.string.line_subvariant_skips_stops,
                            omitted.take(2).joinToString(", "),
                            stopsCountText
                        )
                    }
                    win.isNotBlank() -> "$win ($stopsCountText)"
                    else -> appContext.getString(R.string.line_subvariant_same_stops_diff_time, stopsCountText)
                }

                SubVariantInfo(
                    routeId = subId,
                    label = if (win.isNotBlank()) {
                        appContext.getString(R.string.line_subvariant_label_with_window, idx + 1, win)
                    } else {
                        appContext.getString(R.string.line_subvariant_label, idx + 1)
                    },
                    stopCount = myStops.size,
                    differenceSummary = diff,
                    activeWindow = win
                )
            }
        } else {
            emptyList()
        }

        val activeBundleIsCircular = alternativeSides.getOrNull(resolvedActiveAltIndex)?.second?.isCircular
            ?: isCircularLine(currentLine)

        return LineDetailsContext(
            alternatives = alternatives,
            activeAlternativeIndex = resolvedActiveAltIndex,
            subVariants = subVariants,
            oppositeRouteIds = activeAlt?.oppositeRouteIds ?: emptyList(),
            isCircular = activeBundleIsCircular
        )
    }

    fun findOppositeLine(line: TransitLine): TransitLine? {
        val context = getLineDetailsContext(line.routeId)
        val oppId = context.oppositeRouteIds.firstOrNull() ?: return null
        return getLine(oppId)
    }

    fun getTransportKindsForStopIds(stopIds: Collection<String>): Map<String, StopTransportKind> {
        if (stopIds.isEmpty()) return emptyMap()
        val index = getOrLoadStopIndex() ?: return emptyMap()
        val result = HashMap<String, StopTransportKind>(stopIds.size * 2)
        for (id in stopIds) {
            val found = index.byId[id]
            if (found != null) {
                result[id] = found.transportKind
            }
        }
        return result
    }

    private fun normalizeStopQuery(text: String): String {
        return normalizeSearchPunctuation(text)
    }

    private fun findSmallestBucketForTokens(
        tokens: List<String>,
        prefixIndex: HashMap<String, IntArray>
    ): IntArray? {
        var bestBucket: IntArray? = null
        var bestSize = Int.MAX_VALUE
        for (i in tokens.indices) {
            val tok = tokens[i]
            if (tok.length < 2) continue
            val bucket = prefixIndex[tok.substring(0, 2)] ?: return IntArray(0)
            if (bucket.size < bestSize) {
                bestSize = bucket.size
                bestBucket = bucket
            }
        }
        return bestBucket
    }

    /**
     * חיפוש תחנות מהיר על בסיס אינדקס קידומות בזיכרון, כולל חיתוך לפי הקבוצה הקטנה ביותר בכל מסלול,
     * תמיכה בסימטרית בכתיב מלא/חסר, התאמה גם לקיצורים וגם לצורה המורחבת, ותיקון חיפוש קודי תחנה מספריים.
     */
    fun searchStops(
        searchText: String,
        limit: Int = 100,
        savedStops: List<SavedStopRef> = emptyList(),
        preferredCity: String = "",
        isCancelled: () -> Boolean = { false }
    ): List<TransitStop> {
        val raw = searchText.trim()
        if (raw.isEmpty() || isCancelled()) return emptyList()

        val index = getOrLoadStopIndex() ?: return emptyList()
        if (isCancelled()) return emptyList()

        val savedById = HashMap<String, String>(savedStops.size * 2)
        for (s in savedStops) {
            savedById[s.stopId] = s.customName
        }

        val isDigitsOnly = raw.all { it.isDigit() }
        val rawClean = normalizePunctuationRaw(raw)
        val expClean = normalizeStopQuery(raw)
        val rawFuzzy = normalizeHebrewForSearchRaw(raw)
        val expFuzzy = normalizeHebrewForSearch(raw)

        val rawTokens = rawClean.split(" ").filter { it.isNotEmpty() }
        val expTokens = expClean.split(" ").filter { it.isNotEmpty() }
        val rawFuzzyTokens = rawFuzzy.split(" ").filter { it.isNotEmpty() }
        val expFuzzyTokens = expFuzzy.split(" ").filter { it.isNotEmpty() }

        val matchedSavedIds = savedStops.filter { saved ->
            val sRaw = normalizePunctuationRaw(saved.customName)
            val sExp = normalizeStopQuery(saved.customName)
            val sFuzzy = normalizeHebrewForSearch(saved.customName)
            val sRawWords = sRaw.split(" ").filter { it.isNotEmpty() }
            val sExpWords = sExp.split(" ").filter { it.isNotEmpty() }
            val sFuzzyWords = sFuzzy.split(" ").filter { it.isNotEmpty() }

            val textMatch = tokensMatchWords(rawTokens, sRawWords) ||
                tokensMatchWords(expTokens, sExpWords) ||
                tokensMatchWords(rawFuzzyTokens, sFuzzyWords) ||
                tokensMatchWords(expFuzzyTokens, sFuzzyWords)

            val codeMatch = if (isDigitsOnly) {
                saved.stopCode == raw || saved.stopCode.startsWith(raw)
            } else {
                saved.stopCode.startsWith(raw)
            }
            textMatch || codeMatch
        }.mapTo(HashSet()) { it.stopId }

        val exactChildCodeHits = ArrayList<IndexedStop>()
        val prefixChildCodeHits = ArrayList<IndexedStop>()
        var hasDirectNonChildCodeExact = false
        var hasDirectNonChildCodePrefix = false

        val matchedRawStops = ArrayList<IndexedStop>()
        // 0 = exact/raw/exp token match, 1 = fuzzy token match, 2 = substring/saved fallback
        val matchTierByStopId = HashMap<String, Int>(256)

        fun recordMatch(stop: IndexedStop, tier: Int) {
            val prev = matchTierByStopId[stop.stopId]
            if (prev == null) {
                matchTierByStopId[stop.stopId] = tier
                matchedRawStops.add(stop)
            } else if (tier < prev) {
                matchTierByStopId[stop.stopId] = tier
            }
        }

        if (isDigitsOnly) {
            val maxCodeHits = maxOf(limit * 4, 200)
            for (i in index.stops.indices) {
                if ((i and 511) == 0 && isCancelled()) return emptyList()
                val stop = index.stops[i]
                val isSaved = stop.stopId in matchedSavedIds
                val exactCode = stop.stopCode == raw
                val prefixCode = !exactCode && stop.stopCode.startsWith(raw)
                val nameWordHit = raw.length >= 2 && tokensMatchWordsArray(rawTokens, stop.rawWords)

                if (!exactCode && !prefixCode && !nameWordHit && !isSaved) continue

                if (exactCode) {
                    if (stop.parentStation.isBlank()) hasDirectNonChildCodeExact = true
                    else exactChildCodeHits.add(stop)
                } else if (prefixCode) {
                    if (stop.parentStation.isBlank()) hasDirectNonChildCodePrefix = true
                    else prefixChildCodeHits.add(stop)
                }

                val tier = if (nameWordHit) 0 else 2
                recordMatch(stop, tier)
                if (raw.length == 1 && matchedRawStops.size >= maxCodeHits) break
            }
        } else {
            val rawBucket = findSmallestBucketForTokens(rawTokens, index.prefixIndex)
            val expBucket = if (expTokens != rawTokens) findSmallestBucketForTokens(expTokens, index.prefixIndex) else IntArray(0)
            val rawFuzzyBucket = findSmallestBucketForTokens(rawFuzzyTokens, index.prefixIndex)
            val expFuzzyBucket = if (expFuzzyTokens != rawFuzzyTokens) findSmallestBucketForTokens(expFuzzyTokens, index.prefixIndex) else IntArray(0)

            if (rawBucket == null || expBucket == null || rawFuzzyBucket == null || expFuzzyBucket == null) {
                // חיפוש תו בודד: סינון מהיר ומבוקר למניעת הצפה
                val singleToken = rawClean
                val maxSingleHits = maxOf(limit * 5, 160)
                for (i in index.stops.indices) {
                    if ((i and 511) == 0 && isCancelled()) return emptyList()
                    val stop = index.stops[i]
                    val isSaved = stop.stopId in matchedSavedIds
                    val wordMatched = tokensMatchWordsArray(rawTokens, stop.rawWords)
                    val matched = isSaved ||
                        wordMatched ||
                        (singleToken.isNotEmpty() && stop.rawNormName.startsWith(singleToken))
                    if (matched) {
                        recordMatch(stop, if (wordMatched) 0 else 2)
                        if (matchedRawStops.size >= maxSingleHits && !isSaved) break
                    }
                }
            } else {
                val checkedRaw = HashSet<Int>(minOf(rawBucket.size, 256))
                val allowContains = rawClean.length >= 3

                for (i in rawBucket.indices) {
                    if ((i and 255) == 0 && isCancelled()) return emptyList()
                    val idx = rawBucket[i]
                    if (!checkedRaw.add(idx)) continue
                    val stop = index.stops[idx]
                    val exactMatch = tokensMatchWordsArray(rawTokens, stop.rawWords)
                    if (exactMatch) {
                        recordMatch(stop, 0)
                    } else if (tokensMatchWordsArray(rawFuzzyTokens, stop.rawFuzzyWords)) {
                        recordMatch(stop, 1)
                    } else if (allowContains && (stop.rawNormName.contains(rawClean) || (stop.expNormName !== stop.rawNormName && stop.expNormName.contains(expClean)))) {
                        recordMatch(stop, 2)
                    }
                }

                if (expBucket.isNotEmpty()) {
                    for (i in expBucket.indices) {
                        if ((i and 255) == 0 && isCancelled()) return emptyList()
                        val idx = expBucket[i]
                        if (idx in checkedRaw) continue
                        val stop = index.stops[idx]
                        if (tokensMatchWordsArray(expTokens, stop.expWords)) {
                            recordMatch(stop, 0)
                        } else if (allowContains && (stop.rawNormName.contains(rawClean) || (stop.expNormName !== stop.rawNormName && stop.expNormName.contains(expClean)))) {
                            recordMatch(stop, 2)
                        }
                    }
                }

                if (rawFuzzyBucket.isNotEmpty()) {
                    for (i in rawFuzzyBucket.indices) {
                        if ((i and 255) == 0 && isCancelled()) return emptyList()
                        val idx = rawFuzzyBucket[i]
                        if (idx in checkedRaw) continue
                        val stop = index.stops[idx]
                        val prev = matchTierByStopId[stop.stopId]
                        if (prev != null && prev <= 1) continue
                        if (tokensMatchWordsArray(rawFuzzyTokens, stop.rawFuzzyWords)) {
                            recordMatch(stop, 1)
                        }
                    }
                }

                if (expFuzzyBucket.isNotEmpty()) {
                    for (i in expFuzzyBucket.indices) {
                        if ((i and 255) == 0 && isCancelled()) return emptyList()
                        val idx = expFuzzyBucket[i]
                        val stop = index.stops[idx]
                        val prev = matchTierByStopId[stop.stopId]
                        if (prev != null && prev <= 1) continue
                        if (tokensMatchWordsArray(expFuzzyTokens, stop.expFuzzyWords)) {
                            recordMatch(stop, 1)
                        }
                    }
                }

                // השלמת התאמות אמצע-מילה חריגות רק כשנמצאו מעט תוצאות קידומת
                val fallbackThreshold = minOf(limit, 15)
                if (allowContains && matchedRawStops.size < fallbackThreshold) {
                    val maxFallback = limit * 2
                    for (idx in index.stops.indices) {
                        if ((idx and 511) == 0 && isCancelled()) return emptyList()
                        val stop = index.stops[idx]
                        if (stop.stopId in matchTierByStopId) continue
                        if (stop.rawNormName.contains(rawClean) ||
                            (stop.expNormName !== stop.rawNormName && stop.expNormName.contains(expClean))
                        ) {
                            recordMatch(stop, 2)
                            if (matchedRawStops.size >= maxFallback) break
                        }
                    }
                }
            }
        }

        if (isCancelled()) return emptyList()

        val keepChildPlatformsOnCode = isDigitsOnly && (
            (exactChildCodeHits.isNotEmpty() && !hasDirectNonChildCodeExact) ||
                (prefixChildCodeHits.isNotEmpty() && !hasDirectNonChildCodePrefix && !hasDirectNonChildCodeExact)
            )

        data class ScoredStop(val stop: TransitStop, val score: Int)

        val candidatesById = LinkedHashMap<String, IndexedStop>()
        val resolvedTierById = HashMap<String, Int>(matchedRawStops.size * 2)

        for (sId in matchedSavedIds) {
            val found = index.byId[sId] ?: continue
            candidatesById[found.stopId] = found
            resolvedTierById[found.stopId] = matchTierByStopId[found.stopId] ?: 2
        }

        for (stop in matchedRawStops) {
            val resolved = if (stop.parentStation.isNotBlank() &&
                !(keepChildPlatformsOnCode && (stop.stopCode == raw || stop.stopCode.startsWith(raw)))
            ) {
                index.byId[stop.parentStation] ?: stop
            } else {
                stop
            }
            val tier = matchTierByStopId[stop.stopId] ?: 2
            val prevTier = resolvedTierById[resolved.stopId]
            if (prevTier == null || tier < prevTier) {
                resolvedTierById[resolved.stopId] = tier
            }
            candidatesById.putIfAbsent(resolved.stopId, resolved)
        }

        val hasPreferredCity = preferredCity.isNotBlank()
        val normPreferredCity = if (hasPreferredCity) OperatorTheme.normalizeHebrew(preferredCity) else ""
        val prefCityAlias = if (hasPreferredCity) CITY_ALIASES[normPreferredCity] else null

        fun matchesPreferredCity(stop: IndexedStop): Boolean {
            if (!hasPreferredCity || stop.normCity.isEmpty()) return false
            val normA = stop.normCity
            if (normA == normPreferredCity || normA.contains(normPreferredCity) || normPreferredCity.contains(normA)) return true
            val aliasA = CITY_ALIASES[normA]
            if (aliasA != null && (aliasA == normPreferredCity || aliasA.contains(normPreferredCity) || normPreferredCity.contains(aliasA))) return true
            if (prefCityAlias != null && (prefCityAlias == normA || prefCityAlias.contains(normA) || normA.contains(prefCityAlias))) return true
            return false
        }

        fun scoreIndexedStop(stop: IndexedStop, customName: String?, tier: Int): Int {
            var score = 0
            if (customName != null) score -= 5000

            if (isDigitsOnly) {
                when {
                    stop.stopCode == raw -> score -= 12000
                    stop.stopCode.startsWith(raw) -> score -= (6000 - stop.stopCode.length * 10)
                    else -> score -= 500
                }
            } else {
                if (stop.stopCode == raw) score -= 4500
                else if (stop.stopCode.startsWith(raw)) score -= 2000
            }

            when {
                stop.rawNormName == rawClean || stop.expNormName == expClean -> score -= 2400
                stop.rawNormName.startsWith(rawClean) || stop.expNormName.startsWith(expClean) -> score -= 1600
                tier == 0 -> score -= 1000
                wordsStartWith(stop.expFuzzyWords, expFuzzy) || wordsStartWith(stop.rawFuzzyWords, rawFuzzy) -> score -= 700
                tier == 1 -> score -= 500
                else -> score -= 150
            }

            if (stop.parentStation.isBlank()) score -= 50

            if (matchesPreferredCity(stop)) {
                score -= 700
            }
            return score
        }

        val scored = candidatesById.values.map { idxStop ->
            val custom = savedById[idxStop.stopId]
            val tier = resolvedTierById[idxStop.stopId] ?: 2
            ScoredStop(
                stop = idxStop.toTransitStop(custom),
                score = scoreIndexedStop(idxStop, custom, tier)
            )
        }

        return scored
            .sortedWith(compareBy<ScoredStop> { it.score }.thenBy { it.stop.name })
            .take(limit)
            .map { it.stop }
    }

    fun getPlatformsForStop(stopId: String): List<StopPlatform> {
        if (stopId.isBlank()) return emptyList()
        val db = databaseProvider.openReadOnly() ?: return emptyList()

        return try {
            val schema = getStopsSchemaInfo(db)
            if (!schema.hasParentStation) return emptyList()

            val platformColSql = if (schema.hasPlatformCode) "COALESCE(platform_code, '')" else "''"
            val descColSql = if (schema.hasStopDesc) "COALESCE(stop_desc, '')" else "''"

            val descPlatformRegex = Regex("רציף:\\s*([^\\s\\n\\r]+)")
            val namePlatformRegex = Regex("רציף\\s+([^\\s/\\-]+)")

            val platforms = db.rawQuery(
                """
                SELECT
                    stop_id,
                    COALESCE(NULLIF(stop_code, ''), stop_id) AS real_stop_code,
                    COALESCE(stop_name, ''),
                    $platformColSql AS p_code,
                    $descColSql AS s_desc
                FROM stops
                WHERE parent_station = ?
                """.trimIndent(),
                arrayOf(stopId)
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        val sId = cursor.getString(0) ?: continue
                        val sCode = cursor.getString(1) ?: sId
                        val sName = cursor.getString(2) ?: ""
                        val pCodeCol = cursor.getString(3)?.trim().orEmpty()
                        val sDesc = cursor.getString(4).orEmpty()

                        val pFromDesc = descPlatformRegex.find(sDesc)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                        val pFromName = namePlatformRegex.find(sName)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                        val platformCode = pCodeCol.ifBlank { pFromDesc }.ifBlank { pFromName }

                        val label = when {
                            platformCode.isNotBlank() -> appContext.getString(R.string.stop_platform_label, platformCode)
                            sName.isNotBlank() -> sName
                            else -> appContext.getString(R.string.stop_platform_label_code, sCode)
                        }

                        add(
                            StopPlatform(
                                stopId = sId,
                                stopCode = sCode,
                                name = sName,
                                platformCode = platformCode,
                                displayLabel = label
                            )
                        )
                    }
                }
            }

            platforms.sortedWith(
                compareBy<StopPlatform>(
                    { it.platformCode.toIntOrNull() ?: Int.MAX_VALUE },
                    { it.platformCode },
                    { it.stopCode }
                )
            )
        } catch (_: Exception) {
            emptyList()
        } finally {
            db.close()
        }
    }

    fun getStopById(
        stopId: String,
        savedStops: List<SavedStopRef> = emptyList()
    ): TransitStop? {
        if (stopId.isBlank()) return null
        val customName = savedStops.firstOrNull { it.stopId == stopId }?.customName
        val indexed = getOrLoadStopIndex()?.byId?.get(stopId)
        if (indexed != null) {
            return indexed.toTransitStop(customName)
        }

        val db = databaseProvider.openReadOnly() ?: return null
        return try {
            db.rawQuery(
                """
                SELECT
                    stop_id,
                    COALESCE(NULLIF(stop_code, ''), stop_id) AS real_stop_code,
                    COALESCE(stop_name, ''),
                    stop_lat,
                    stop_lon
                FROM stops
                WHERE stop_id = ?
                LIMIT 1
                """.trimIndent(),
                arrayOf(stopId)
            ).use { cursor ->
                if (cursor.moveToFirst()) {
                    val sId = cursor.getString(0) ?: stopId
                    TransitStop(
                        stopId = sId,
                        stopCode = cursor.getString(1) ?: sId,
                        name = cursor.getString(2) ?: "",
                        latitude = if (cursor.isNull(3)) null else cursor.getDouble(3),
                        longitude = if (cursor.isNull(4)) null else cursor.getDouble(4),
                        customName = customName
                    )
                } else null
            }
        } finally {
            db.close()
        }
    }

    fun getStopCity(stopId: String): String {
        if (stopId.isBlank()) return ""
        getOrLoadStopIndex()?.byId?.get(stopId)?.city?.takeIf { it.isNotEmpty() }?.let { return it }

        val db = databaseProvider.openReadOnly() ?: return ""
        return try {
            val schema = getStopsSchemaInfo(db)
            if (!schema.hasStopDesc) return ""

            fun extractFromDesc(desc: String?): String {
                if (desc.isNullOrBlank()) return ""
                return CITY_REGEX.find(desc)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            }

            val sql = if (schema.hasParentStation) {
                "SELECT COALESCE(stop_desc, ''), COALESCE(parent_station, '') FROM stops WHERE stop_id = ? LIMIT 1"
            } else {
                "SELECT COALESCE(stop_desc, ''), '' FROM stops WHERE stop_id = ? LIMIT 1"
            }

            var parentStation = ""
            db.rawQuery(sql, arrayOf(stopId)).use { cursor ->
                if (cursor.moveToFirst()) {
                    val city = extractFromDesc(cursor.getString(0))
                    if (city.isNotBlank()) return city
                    parentStation = cursor.getString(1) ?: ""
                }
            }

            if (schema.hasParentStation && parentStation.isNotBlank()) {
                db.rawQuery(
                    "SELECT COALESCE(stop_desc, '') FROM stops WHERE stop_id = ? LIMIT 1",
                    arrayOf(parentStation)
                ).use { cursor ->
                    if (cursor.moveToFirst()) {
                        val city = extractFromDesc(cursor.getString(0))
                        if (city.isNotBlank()) return city
                    }
                }
            }

            ""
        } catch (_: Exception) {
            ""
        } finally {
            db.close()
        }
    }

    fun searchGroupedStops(
        searchText: String,
        limit: Int = 50,
        savedStops: List<SavedStopRef> = emptyList(),
        preferredCity: String = "",
        isCancelled: () -> Boolean = { false }
    ): List<DualStopGroup> {
        val poolLimit = maxOf(limit * 3, 120)
        val stops = searchStops(searchText, poolLimit, savedStops, preferredCity, isCancelled)
        if (isCancelled()) return emptyList()
        val isCodeSearch = searchText.trim().all { it.isDigit() }

        if (isCodeSearch) {
            return stops.map {
                DualStopGroup(
                    baseName = it.name,
                    stop1 = it,
                    stop2 = null,
                    customName = it.customName
                )
            }.take(limit)
        }

        val index = getOrLoadStopIndex()
        val groups = ArrayList<MutableList<TransitStop>>(stops.size)
        val groupsByName = HashMap<String, MutableList<MutableList<TransitStop>>>(stops.size)

        fun canPairStops(a: TransitStop, b: TransitStop): Boolean {
            if (a.customName != null || b.customName != null) return false
            if (a.transportKind != b.transportKind) return false

            val idxA = index?.byId?.get(a.stopId)
            val idxB = index?.byId?.get(b.stopId)
            val normA = idxA?.normSimpleName ?: OperatorTheme.normalizeHebrew(a.name)
            val normB = idxB?.normSimpleName ?: OperatorTheme.normalizeHebrew(b.name)
            if (normA != normB) return false

            val cityA = idxA?.city.orEmpty()
            val cityB = idxB?.city.orEmpty()
            if (cityA.isNotEmpty() && cityB.isNotEmpty() && !citiesMatch(cityA, cityB)) {
                return false
            }

            val aLat = a.latitude
            val aLon = a.longitude
            val bLat = b.latitude
            val bLon = b.longitude
            if (aLat != null && aLon != null && bLat != null && bLon != null) {
                val dist = haversineMeters(aLat, aLon, bLat, bLon)
                if (dist > 500.0) return false
            } else if (cityA.isEmpty() || cityB.isEmpty()) {
                return false
            }

            return true
        }

        for (stop in stops) {
            if (isCancelled()) return emptyList()
            val normName = index?.byId?.get(stop.stopId)?.normSimpleName ?: OperatorTheme.normalizeHebrew(stop.name)
            val existingBucket = if (stop.customName == null) {
                groupsByName[normName]?.firstOrNull { bucket ->
                    bucket.size < 2 && canPairStops(bucket[0], stop)
                }
            } else null

            if (existingBucket != null) {
                existingBucket.add(stop)
            } else {
                val newBucket = mutableListOf(stop)
                groups.add(newBucket)
                if (stop.customName == null) {
                    groupsByName.getOrPut(normName) { ArrayList(2) }.add(newBucket)
                }
            }
        }

        return groups.map { list ->
            DualStopGroup(
                baseName = list[0].name,
                stop1 = list[0],
                stop2 = list.getOrNull(1),
                customName = list[0].customName
            )
        }.take(limit)
    }

    fun findOppositeStop(stop: TransitStop): TransitStop? {
        val index = getOrLoadStopIndex()
        if (index != null) {
            val stopCity = index.byId[stop.stopId]?.city.orEmpty()
            val normName = OperatorTheme.normalizeHebrew(stop.name)
            var bestCandidate: TransitStop? = null
            var bestDist = Double.MAX_VALUE

            for (cand in index.stops) {
                if (cand.stopId == stop.stopId) continue
                if (cand.transportKind != stop.transportKind) continue
                if (cand.normSimpleName != normName) continue
                if (stopCity.isNotEmpty() && cand.city.isNotEmpty() && !citiesMatch(stopCity, cand.city)) continue

                val sLat = stop.latitude
                val sLon = stop.longitude
                val cLat = cand.latitude
                val cLon = cand.longitude
                if (sLat != null && sLon != null && cLat != null && cLon != null) {
                    val d = haversineMeters(sLat, sLon, cLat, cLon)
                    if (d <= 500.0 && d < bestDist) {
                        bestDist = d
                        bestCandidate = cand.toTransitStop()
                    }
                } else if (bestCandidate == null && stopCity.isNotEmpty() && cand.city.isNotEmpty()) {
                    bestCandidate = cand.toTransitStop()
                }
            }
            return bestCandidate
        }

        val sLat = stop.latitude ?: return null
        val sLon = stop.longitude ?: return null

        val db = databaseProvider.openReadOnly() ?: return null
        return try {
            val sql = """
                SELECT
                    stop_id,
                    COALESCE(NULLIF(stop_code, ''), stop_id) AS real_stop_code,
                    COALESCE(stop_name, ''),
                    stop_lat,
                    stop_lon
                FROM stops
                WHERE stop_name = ? AND stop_id != ?
                  AND stop_lat IS NOT NULL AND stop_lon IS NOT NULL
            """.trimIndent()

            db.rawQuery(sql, arrayOf(stop.name, stop.stopId)).use { cursor ->
                var bestStop: TransitStop? = null
                var bestDist = Double.MAX_VALUE
                while (cursor.moveToNext()) {
                    val cLat = cursor.getDouble(3)
                    val cLon = cursor.getDouble(4)
                    val d = haversineMeters(sLat, sLon, cLat, cLon)
                    if (d <= 500.0 && d < bestDist) {
                        bestDist = d
                        bestStop = TransitStop(
                            stopId = cursor.getString(0) ?: "",
                            stopCode = cursor.getString(1) ?: "",
                            name = cursor.getString(2) ?: "",
                            latitude = cLat,
                            longitude = cLon,
                            transportKind = stop.transportKind
                        )
                    }
                }
                bestStop
            }
        } finally {
            db.close()
        }
    }

    fun findNearestStop(
        latitude: Double,
        longitude: Double,
        maxDistanceMeters: Double = 3000.0
    ): TransitStop? {
        val deltaLat = maxDistanceMeters / 111000.0
        val cosLat = cos(Math.toRadians(latitude)).coerceAtLeast(0.1)
        val deltaLon = maxDistanceMeters / (111000.0 * cosLat)

        val index = getOrLoadStopIndex()
        if (index != null) {
            var bestStop: IndexedStop? = null
            var minDistance = Double.MAX_VALUE
            val minLat = latitude - deltaLat
            val maxLat = latitude + deltaLat
            val minLon = longitude - deltaLon
            val maxLon = longitude + deltaLon

            for (cand in index.stops) {
                val sLat = cand.latitude ?: continue
                val sLon = cand.longitude ?: continue
                if (sLat < minLat || sLat > maxLat || sLon < minLon || sLon > maxLon) continue
                val dist = haversineMeters(latitude, longitude, sLat, sLon)
                if (dist <= maxDistanceMeters && dist < minDistance) {
                    minDistance = dist
                    bestStop = cand
                }
            }
            return bestStop?.toTransitStop()
        }

        val db = databaseProvider.openReadOnly() ?: return null
        return try {
            db.rawQuery(
                """
                SELECT
                    stop_id,
                    COALESCE(NULLIF(stop_code, ''), stop_id) AS real_stop_code,
                    COALESCE(stop_name, ''),
                    stop_lat,
                    stop_lon
                FROM stops
                WHERE stop_lat BETWEEN ? AND ?
                  AND stop_lon BETWEEN ? AND ?
                """.trimIndent(),
                arrayOf(
                    (latitude - deltaLat).toString(),
                    (latitude + deltaLat).toString(),
                    (longitude - deltaLon).toString(),
                    (longitude + deltaLon).toString()
                )
            ).use { cursor ->
                var bestStop: TransitStop? = null
                var minDistance = Double.MAX_VALUE

                while (cursor.moveToNext()) {
                    if (cursor.isNull(3) || cursor.isNull(4)) continue
                    val sLat = cursor.getDouble(3)
                    val sLon = cursor.getDouble(4)
                    val dist = haversineMeters(latitude, longitude, sLat, sLon)
                    if (dist < minDistance && dist <= maxDistanceMeters) {
                        minDistance = dist
                        bestStop = TransitStop(
                            stopId = cursor.getString(0) ?: "",
                            stopCode = cursor.getString(1) ?: "",
                            name = cursor.getString(2) ?: "",
                            latitude = sLat,
                            longitude = sLon
                        )
                    }
                }
                bestStop
            }
        } finally {
            db.close()
        }
    }

    private fun haversineMeters(
        lat1: Double, lon1: Double,
        lat2: Double, lon2: Double
    ): Double {
        val earthRadius = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2).let { it * it } +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
                sin(dLon / 2).let { it * it }
        val c = 2.0 * atan2(sqrt(a), sqrt(1.0 - a))
        return earthRadius * c
    }

    fun getStopsForLine(
        routeId: String,
        limit: Int = 500
    ): List<RouteStop> {
        val db = databaseProvider.openReadOnly() ?: return emptyList()

        return try {
            val hasFlags = hasTableColumn(db, "route_pattern_stops", "flags")
            val flagsColSql = if (hasFlags) ", rps.flags" else ""

            db.rawQuery(
                """
                SELECT
                    s.stop_id,
                    COALESCE(s.stop_name, ''),
                    rps.stop_sequence,
                    NULL AS arrival_time,
                    NULL AS departure_time,
                    COALESCE(NULLIF(s.stop_code, ''), s.stop_id) AS real_stop_code,
                    s.stop_lat,
                    s.stop_lon$flagsColSql
                FROM routes r
                JOIN route_patterns rp ON rp.route_idx = r.route_idx
                JOIN route_pattern_stops rps ON rps.pattern_id = rp.pattern_id
                JOIN stops s ON s.stop_idx = rps.stop_idx
                WHERE r.route_id = ?
                  AND rp.pattern_id = (
                      SELECT rp2.pattern_id
                      FROM route_patterns rp2
                      WHERE rp2.route_idx = r.route_idx
                      ORDER BY rp2.stop_count DESC, rp2.pattern_id
                      LIMIT 1
                  )
                ORDER BY rps.stop_sequence
                LIMIT ?
                """.trimIndent(),
                arrayOf(
                    routeId,
                    limit.coerceIn(1, 2000).toString()
                )
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        val flags = if (hasFlags && cursor.columnCount > 8 && !cursor.isNull(8)) cursor.getInt(8) else 3
                        add(
                            RouteStop(
                                stopId = cursor.getString(0) ?: "",
                                name = cursor.getString(1) ?: "",
                                sequence = cursor.getInt(2),
                                arrivalTime = if (cursor.isNull(3)) null else cursor.getInt(3),
                                departureTime = if (cursor.isNull(4)) null else cursor.getInt(4),
                                stopCode = cursor.getString(5) ?: "",
                                latitude = if (cursor.isNull(6)) null else cursor.getDouble(6),
                                longitude = if (cursor.isNull(7)) null else cursor.getDouble(7),
                                pickupAllowed = (flags and 1) != 0,
                                dropOffAllowed = (flags and 2) != 0
                            )
                        )
                    }
                }
            }
        } finally {
            db.close()
        }
    }

    fun getStopsForPattern(
        patternId: Int,
        limit: Int = 500
    ): List<RouteStop> {
        if (patternId <= 0) return emptyList()
        val db = databaseProvider.openReadOnly() ?: return emptyList()

        return try {
            val hasFlags = hasTableColumn(db, "route_pattern_stops", "flags")
            val flagsColSql = if (hasFlags) ", rps.flags" else ""

            db.rawQuery(
                """
                SELECT
                    s.stop_id,
                    COALESCE(s.stop_name, ''),
                    rps.stop_sequence,
                    NULL AS arrival_time,
                    NULL AS departure_time,
                    COALESCE(NULLIF(s.stop_code, ''), s.stop_id) AS real_stop_code,
                    s.stop_lat,
                    s.stop_lon$flagsColSql
                FROM route_pattern_stops rps
                JOIN stops s ON s.stop_idx = rps.stop_idx
                WHERE rps.pattern_id = ?
                ORDER BY rps.stop_sequence
                LIMIT ?
                """.trimIndent(),
                arrayOf(
                    patternId.toString(),
                    limit.coerceIn(1, 2000).toString()
                )
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        val flags = if (hasFlags && cursor.columnCount > 8 && !cursor.isNull(8)) cursor.getInt(8) else 3
                        add(
                            RouteStop(
                                stopId = cursor.getString(0) ?: "",
                                name = cursor.getString(1) ?: "",
                                sequence = cursor.getInt(2),
                                arrivalTime = if (cursor.isNull(3)) null else cursor.getInt(3),
                                departureTime = if (cursor.isNull(4)) null else cursor.getInt(4),
                                stopCode = cursor.getString(5) ?: "",
                                latitude = if (cursor.isNull(6)) null else cursor.getDouble(6),
                                longitude = if (cursor.isNull(7)) null else cursor.getDouble(7),
                                pickupAllowed = (flags and 1) != 0,
                                dropOffAllowed = (flags and 2) != 0
                            )
                        )
                    }
                }
            }
        } catch (_: Exception) {
            emptyList()
        } finally {
            db.close()
        }
    }

    /**
     * קריאת תוואי כביש אמיתי של מסלול מתוך טבלאות pattern_shapes + shape_geoms הדחוסות (v7),
     * עם תאימות אחורה למבנה shapes רגיל במידה ויופיע.
     */
    fun getShapeCoordinatesForPattern(patternId: Int): List<Pair<Double, Double>> {
        if (patternId <= 0) return emptyList()
        val db = databaseProvider.openReadOnly() ?: return emptyList()

        return try {
            val tables = HashSet<String>()
            db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use { c ->
                while (c.moveToNext()) {
                    c.getString(0)?.let { tables.add(it.lowercase()) }
                }
            }

            if ("pattern_shapes" in tables && "shape_geoms" in tables) {
                db.rawQuery(
                    """
                    SELECT sg.geom
                    FROM pattern_shapes ps
                    JOIN shape_geoms sg ON sg.shape_idx = ps.shape_idx
                    WHERE ps.pattern_id = ?
                    LIMIT 1
                    """.trimIndent(),
                    arrayOf(patternId.toString())
                ).use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) {
                        val blob = c.getBlob(0)
                        if (blob != null && blob.isNotEmpty()) {
                            val decoded = TransitV6Codec.decodeShapeBlob(blob)
                            if (decoded.size >= 2) return decoded
                        }
                    }
                }
            }

            fun columnsOf(tableName: String): Set<String> {
                val cols = HashSet<String>()
                db.rawQuery("PRAGMA table_info($tableName)", null).use { c ->
                    val nameIdx = c.getColumnIndex("name")
                    if (nameIdx >= 0) {
                        while (c.moveToNext()) {
                            c.getString(nameIdx)?.let { cols.add(it.lowercase()) }
                        }
                    }
                }
                return cols
            }

            if ("pattern_shapes" in tables) {
                val cols = columnsOf("pattern_shapes")
                val latCol = when {
                    "shape_pt_lat" in cols -> "shape_pt_lat"
                    "lat" in cols -> "lat"
                    else -> null
                }
                val lonCol = when {
                    "shape_pt_lon" in cols -> "shape_pt_lon"
                    "lon" in cols -> "lon"
                    else -> null
                }
                val seqCol = when {
                    "shape_pt_sequence" in cols -> "shape_pt_sequence"
                    "point_sequence" in cols -> "point_sequence"
                    "seq" in cols -> "seq"
                    else -> "rowid"
                }
                if ("pattern_id" in cols && latCol != null && lonCol != null) {
                    val pts = db.rawQuery(
                        "SELECT $latCol, $lonCol FROM pattern_shapes WHERE pattern_id = ? ORDER BY $seqCol",
                        arrayOf(patternId.toString())
                    ).use { c ->
                        buildList {
                            while (c.moveToNext()) {
                                if (!c.isNull(0) && !c.isNull(1)) {
                                    add(c.getDouble(0) to c.getDouble(1))
                                }
                            }
                        }
                    }
                    if (pts.size >= 2) return pts
                }
            }

            val rpCols = columnsOf("route_patterns")
            val shapeTable = when {
                "shapes" in tables -> "shapes"
                "shape_points" in tables -> "shape_points"
                else -> null
            }
            if ("shape_id" in rpCols && shapeTable != null) {
                val sCols = columnsOf(shapeTable)
                val latCol = when {
                    "shape_pt_lat" in sCols -> "shape_pt_lat"
                    "lat" in sCols -> "lat"
                    else -> null
                }
                val lonCol = when {
                    "shape_pt_lon" in sCols -> "shape_pt_lon"
                    "lon" in sCols -> "lon"
                    else -> null
                }
                val seqCol = when {
                    "shape_pt_sequence" in sCols -> "shape_pt_sequence"
                    "point_sequence" in sCols -> "point_sequence"
                    "seq" in sCols -> "seq"
                    else -> "rowid"
                }
                if ("shape_id" in sCols && latCol != null && lonCol != null) {
                    val pts = db.rawQuery(
                        """
                        SELECT s.$latCol, s.$lonCol
                        FROM route_patterns rp
                        JOIN $shapeTable s ON s.shape_id = rp.shape_id
                        WHERE rp.pattern_id = ?
                        ORDER BY s.$seqCol
                        """.trimIndent(),
                        arrayOf(patternId.toString())
                    ).use { c ->
                        buildList {
                            while (c.moveToNext()) {
                                if (!c.isNull(0) && !c.isNull(1)) {
                                    add(c.getDouble(0) to c.getDouble(1))
                                }
                            }
                        }
                    }
                    if (pts.size >= 2) return pts
                }
            }

            emptyList()
        } catch (_: Exception) {
            emptyList()
        } finally {
            db.close()
        }
    }

    fun getLinesForStop(
        stopId: String,
        limit: Int = 100
    ): List<TransitLine> {
        val db = databaseProvider.openReadOnly() ?: return emptyList()

        return try {
            val schema = getStopsSchemaInfo(db)
            val hasV7 = hasTableColumn(db, "routes", "office_line_id")
            val stopFilterSql = if (schema.hasParentStation) {
                "(target.stop_id = ? OR target.parent_station = ?)"
            } else {
                "target.stop_id = ?"
            }

            val queryArgs = if (schema.hasParentStation) {
                arrayOf(stopId, stopId, limit.coerceIn(1, 500).toString())
            } else {
                arrayOf(stopId, limit.coerceIn(1, 500).toString())
            }

            db.rawQuery(
                """
                SELECT DISTINCT
                    ${routeSelectColumns(hasV7)}
                FROM stops target
                JOIN route_pattern_stops rps ON rps.stop_idx = target.stop_idx
                JOIN route_patterns rp ON rp.pattern_id = rps.pattern_id
                JOIN routes r ON r.route_idx = rp.route_idx
                LEFT JOIN agency a ON a.agency_id = r.agency_id
                WHERE $stopFilterSql
                LIMIT ?
                """.trimIndent(),
                queryArgs
            ).use { cursor ->
                val lines = mutableListOf<TransitLine>()
                while (cursor.moveToNext()) {
                    lines.add(readTransitLine(cursor, hasV7))
                }

                lines.sortedWith(
                    compareBy<TransitLine> { line ->
                        val isUrban = line.originCity.isNotBlank() && line.destinationCity.isNotBlank() &&
                            citiesMatch(line.originCity, line.destinationCity)
                        if (isUrban) 0 else 1
                    }.thenBy { it.lineNumber.toIntOrNull() ?: Int.MAX_VALUE }
                     .thenBy { it.lineNumber }
                )
            }
        } finally {
            db.close()
        }
    }

    fun getGroupedLinesForStop(
        stopId: String,
        limit: Int = 100
    ): List<StopTransitLineGroup> {
        val rawLines = getLinesForStop(stopId, maxOf(limit * 4, 400))
        if (rawLines.isEmpty()) return emptyList()

        val groupedMap = linkedMapOf<String, MutableList<TransitLine>>()
        for (line in rawLines) {
            val lineRef = line.officeLineId.ifBlank {
                line.routeDesc.split("-", "–").getOrNull(0)?.trim().orEmpty()
            }
            val dirCode = resolvedDirectionCode(line)
            val key = if (lineRef.isNotEmpty()) {
                val dirKey = dirCode.ifBlank { normalizeTerminalName(line.destinationName) }
                "${line.agencyId}_${line.lineNumber}_${lineRef}_$dirKey"
            } else {
                "${line.agencyId}_${line.lineNumber}_${normalizeTerminalName(line.originName)}_${normalizeTerminalName(line.destinationName)}"
            }
            groupedMap.getOrPut(key) { mutableListOf() }.add(line)
        }

        return groupedMap.values.map { group ->
            val sorted = group.sortedWith(
                compareBy<TransitLine> { alternativeSortKey(it).first }
                    .thenBy { alternativeSortKey(it).second }
                    .thenBy { alternativeSortKey(it).third }
            )
            val primary = sorted.first()
            val routeIds = sorted.map { it.routeId }.distinct()
            StopTransitLineGroup(
                primaryLine = primary,
                routeIds = routeIds,
                alternativesCount = routeIds.size
            )
        }.sortedWith(
            compareBy<StopTransitLineGroup> { item ->
                val line = item.primaryLine
                val isUrban = line.originCity.isNotBlank() && line.destinationCity.isNotBlank() &&
                    citiesMatch(line.originCity, line.destinationCity)
                if (isUrban) 0 else 1
            }.thenBy { it.primaryLine.lineNumber.toIntOrNull() ?: Int.MAX_VALUE }
                .thenBy { it.primaryLine.lineNumber }
        ).take(limit)
    }
}
