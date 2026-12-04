package il.co.israeltransit.offline.maps

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import il.co.israeltransit.offline.database.TransitRepository
import kotlin.math.cos

class AddressSearchRepository(context: Context) {

    private val mapStorage = OfflineMapStorage(context.applicationContext)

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
        val kind: ResultKind
    )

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

    fun getAvailableCities(limit: Int = 300): List<String> {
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
                    val subtitle = when (kind) {
                        "city" -> "עיר"
                        "town" -> "עיר / יישוב"
                        else -> "יישוב / כפר"
                    }
                    list.add(
                        AddressResult(
                            title = name,
                            subtitle = subtitle,
                            latitude = lat,
                            longitude = lon,
                            kind = ResultKind.CITY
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

    private fun sqlStrippedExpr(col: String): String {
        return "LOWER(REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(REPLACE($col, 'י', ''), 'ו', ''), '\"', ''), '''', ''), '״', ''), '׳', ''))"
    }

    private fun tokenSkeleton(token: String): String {
        return token
            .replace("[\"'״׳]".toRegex(), "")
            .replace("י", "")
            .replace("ו", "")
            .trim()
            .lowercase()
    }

    private fun buildDualTokenWhereClause(
        column: String,
        rawQuery: String,
        expQuery: String,
        argsOut: MutableList<String>
    ): String {
        val rawTokens = TransitRepository.normalizePunctuationRaw(rawQuery)
            .split(" ").filter { it.isNotEmpty() }
        val expTokens = TransitRepository.normalizeSearchPunctuation(expQuery)
            .split(" ").filter { it.isNotEmpty() }

        fun buildTokensCondition(tokens: List<String>): String? {
            if (tokens.isEmpty()) return null
            val parts = mutableListOf<String>()
            val strippedCol = sqlStrippedExpr(column)
            for (tok in tokens) {
                val skel = tokenSkeleton(tok)
                if (skel.length >= 2) {
                    parts.add("($column LIKE ? OR $strippedCol LIKE ?)")
                    argsOut.add("%$tok%")
                    argsOut.add("%$skel%")
                } else {
                    parts.add("$column LIKE ?")
                    argsOut.add("%$tok%")
                }
            }
            return "(" + parts.joinToString(" AND ") + ")"
        }

        val rawCond = buildTokensCondition(rawTokens)
        val expCond = if (expTokens != rawTokens) buildTokensCondition(expTokens) else null

        return when {
            rawCond != null && expCond != null -> "($rawCond OR $expCond)"
            rawCond != null -> rawCond
            expCond != null -> expCond
            else -> "$column LIKE ?".also { argsOut.add("%${rawQuery.trim()}%") }
        }
    }

    private fun matchesQueryWords(candidate: String, rawQuery: String): Boolean {
        val rawClean = TransitRepository.normalizePunctuationRaw(rawQuery)
        val expClean = TransitRepository.normalizeSearchPunctuation(rawQuery)
        if (rawClean.isEmpty() && expClean.isEmpty()) return true

        val rawTokens = rawClean.split(" ").filter { it.isNotEmpty() }
        val expTokens = expClean.split(" ").filter { it.isNotEmpty() }
        val rawFuzzyTokens = TransitRepository.normalizeHebrewForSearchRaw(rawQuery)
            .split(" ").filter { it.isNotEmpty() }
        val expFuzzyTokens = TransitRepository.normalizeHebrewForSearch(rawQuery)
            .split(" ").filter { it.isNotEmpty() }

        val candRawWords = TransitRepository.normalizePunctuationRaw(candidate)
            .split(" ").filter { it.isNotEmpty() }
        val candExpWords = TransitRepository.normalizeSearchPunctuation(candidate)
            .split(" ").filter { it.isNotEmpty() }
        val candRawFuzzyWords = TransitRepository.normalizeHebrewForSearchRaw(candidate)
            .split(" ").filter { it.isNotEmpty() }
        val candExpFuzzyWords = TransitRepository.normalizeHebrewForSearch(candidate)
            .split(" ").filter { it.isNotEmpty() }

        return TransitRepository.tokensMatchWords(rawTokens, candRawWords) ||
            TransitRepository.tokensMatchWords(expTokens, candExpWords) ||
            TransitRepository.tokensMatchWords(rawFuzzyTokens, candRawFuzzyWords) ||
            TransitRepository.tokensMatchWords(expFuzzyTokens, candExpFuzzyWords)
    }

    private fun matchRank(candidateTitle: String, rawQuery: String): Int {
        val rawClean = TransitRepository.normalizePunctuationRaw(rawQuery)
        val expClean = TransitRepository.normalizeSearchPunctuation(rawQuery)
        val rawFuzzy = TransitRepository.normalizeHebrewForSearchRaw(rawQuery)
        val expFuzzy = TransitRepository.normalizeHebrewForSearch(rawQuery)

        val candRaw = TransitRepository.normalizePunctuationRaw(candidateTitle)
        val candExp = TransitRepository.normalizeSearchPunctuation(candidateTitle)
        val candRawFuzzy = TransitRepository.normalizeHebrewForSearchRaw(candidateTitle)
        val candExpFuzzy = TransitRepository.normalizeHebrewForSearch(candidateTitle)

        return when {
            candRaw == rawClean || candExp == expClean -> 0
            candRawFuzzy == rawFuzzy || candExpFuzzy == expFuzzy -> 1
            candRaw.startsWith(rawClean) || candExp.startsWith(expClean) -> 2
            candRawFuzzy.startsWith(rawFuzzy) || candExpFuzzy.startsWith(expFuzzy) -> 3
            else -> 4
        }
    }

    fun search(
        rawQuery: String,
        limit: Int = 15,
        preferredCity: String = "",
        includeTransitStations: Boolean = false
    ): List<AddressResult> {
        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty()) return emptyList()

        val db = openReadOnly() ?: return emptyList()
        val results = mutableListOf<AddressResult>()
        val safeLimit = limit.coerceIn(1, 15)
        val sqlFetchLimit = 250

        try {
            val commaParts = trimmed.split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }

            val firstPart = commaParts.firstOrNull().orEmpty()
            val secondPart = commaParts.getOrNull(1).orEmpty()
            val expandedSecond = TransitRepository.expandHebrewAbbreviations(secondPart)

            val tokens = firstPart.split(Regex("\\s+")).filter { it.isNotEmpty() }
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
            val expandedStreetWords = TransitRepository.expandHebrewAbbreviations(rawStreetWords)
            val expandedTrimmed = TransitRepository.expandHebrewAbbreviations(trimmed)

            // 1. חיפוש כתובת מדויקת עם מספר בית: איתור street_id בטבלת streets תחילה (ללא סריקת REPLACE על טבלת addresses)
            if (houseNumberToken != null && rawStreetWords.isNotBlank()) {
                val streetIdsArgs = mutableListOf<String>()
                val streetWhere = buildDualTokenWhereClause(
                    column = "street_name",
                    rawQuery = rawStreetWords,
                    expQuery = expandedStreetWords,
                    argsOut = streetIdsArgs
                )
                val cityWhere = if (secondPart.isNotEmpty()) {
                    " AND " + buildDualTokenWhereClause(
                        column = "city",
                        rawQuery = secondPart,
                        expQuery = expandedSecond,
                        argsOut = streetIdsArgs
                    )
                } else ""

                val matchedStreetIds = mutableListOf<Long>()
                db.rawQuery(
                    """
                    SELECT street_id, city, street_name
                    FROM streets
                    WHERE $streetWhere$cityWhere
                    LIMIT 120
                    """.trimIndent(),
                    streetIdsArgs.toTypedArray()
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val sId = cursor.getLong(0)
                        val cName = cursor.getString(1) ?: ""
                        val stName = cursor.getString(2) ?: ""
                        if (!matchesQueryWords(stName, rawStreetWords)) continue
                        if (secondPart.isNotEmpty() && !matchesQueryWords(cName, secondPart)) continue
                        matchedStreetIds.add(sId)
                    }
                }

                if (matchedStreetIds.isNotEmpty()) {
                    val chunk = matchedStreetIds.take(80)
                    val placeholders = chunk.joinToString(",") { "?" }
                    val addrArgs = (chunk.map { it.toString() } + listOf(houseNumberToken, "40")).toTypedArray()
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
                            val city = cursor.getString(0) ?: ""
                            val street = cursor.getString(1) ?: ""
                            val house = cursor.getString(2) ?: ""
                            val lat = cursor.getDouble(3)
                            val lon = cursor.getDouble(4)

                            results.add(
                                AddressResult(
                                    title = "$street $house",
                                    subtitle = city.ifBlank { "כתובת" },
                                    latitude = lat,
                                    longitude = lon,
                                    kind = ResultKind.ADDRESS
                                )
                            )
                        }
                    }
                }
            }

            // 2. חיפוש ערים, יישובים, שכונות ומוסדות/אתרים מרכזיים (ללא כפילויות של תחנות תחבורה שכבר קיימות במאגר התחבורה)
            if (houseNumberToken == null && secondPart.isEmpty()) {
                val placeArgs = mutableListOf<String>()
                val placeWhere = buildDualTokenWhereClause(
                    column = "name",
                    rawQuery = trimmed,
                    expQuery = expandedTrimmed,
                    argsOut = placeArgs
                )
                val stationFilter = if (includeTransitStations) {
                    ""
                } else {
                    " AND kind NOT IN ('train_station', 'bus_station')"
                }

                placeArgs.add(expandedTrimmed)
                placeArgs.add("$expandedTrimmed%")
                placeArgs.add(sqlFetchLimit.toString())

                db.rawQuery(
                    """
                    SELECT name, kind, lat, lon
                    FROM places
                    WHERE $placeWhere$stationFilter
                    ORDER BY
                        CASE
                            WHEN name = ? THEN 0
                            WHEN name LIKE ? THEN 1
                            ELSE 2
                        END,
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
                    LIMIT ?
                    """.trimIndent(),
                    placeArgs.toTypedArray()
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val name = cursor.getString(0) ?: continue
                        if (!matchesQueryWords(name, trimmed)) continue

                        val kindStr = cursor.getString(1) ?: ""
                        val lat = cursor.getDouble(2)
                        val lon = cursor.getDouble(3)

                        val isCity = kindStr == "city" || kindStr == "town" || kindStr == "village"
                        val subtitle = when (kindStr) {
                            "city" -> "עיר"
                            "town" -> "עיר / יישוב"
                            "village" -> "יישוב / כפר"
                            "suburb", "quarter", "neighbourhood" -> "שכונה / רובע"
                            "hospital" -> "בית חולים / מרכז רפואי"
                            "university" -> "אוניברסיטה / מכללה"
                            "mall" -> "קניון / מרכז קניות"
                            "airport" -> "שדה תעופה"
                            "train_station" -> "תחנת רכבת"
                            "bus_station" -> "מסוף / תחנה מרכזית"
                            "parking" -> "חניון חנה וסע"
                            "park" -> "פארק / שמורת טבע"
                            "poi" -> "מוזיאון / אתר מרכזי"
                            else -> "אתר / שכונה"
                        }

                        results.add(
                            AddressResult(
                                title = name,
                                subtitle = subtitle,
                                latitude = lat,
                                longitude = lon,
                                kind = if (isCity) ResultKind.CITY else ResultKind.PLACE
                            )
                        )
                    }
                }
            }

            // 3. חיפוש רחובות
            val rawStreetQuery = rawStreetWords.ifBlank { trimmed }
            val expStreetQuery = expandedStreetWords.ifBlank { expandedTrimmed }
            val streetArgs = mutableListOf<String>()
            val streetCond = buildDualTokenWhereClause(
                column = "street_name",
                rawQuery = rawStreetQuery,
                expQuery = expStreetQuery,
                argsOut = streetArgs
            )
            val cityCond = if (secondPart.isNotEmpty()) {
                " AND " + buildDualTokenWhereClause(
                    column = "city",
                    rawQuery = secondPart,
                    expQuery = expandedSecond,
                    argsOut = streetArgs
                )
            } else ""

            streetArgs.add(expStreetQuery)
            streetArgs.add("$expStreetQuery%")
            streetArgs.add(sqlFetchLimit.toString())

            db.rawQuery(
                """
                SELECT city, street_name, lat, lon
                FROM streets
                WHERE $streetCond$cityCond
                ORDER BY
                    CASE WHEN street_name = ? THEN 0 WHEN street_name LIKE ? THEN 1 ELSE 2 END,
                    city, street_name
                LIMIT ?
                """.trimIndent(),
                streetArgs.toTypedArray()
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val city = cursor.getString(0) ?: ""
                    val street = cursor.getString(1) ?: continue
                    if (!matchesQueryWords(street, rawStreetQuery)) continue
                    if (secondPart.isNotEmpty() && !matchesQueryWords(city, secondPart)) continue

                    val lat = cursor.getDouble(2)
                    val lon = cursor.getDouble(3)

                    results.add(
                        AddressResult(
                            title = street,
                            subtitle = if (city.isNotBlank()) "רחוב • $city" else "רחוב",
                            latitude = lat,
                            longitude = lon,
                            kind = ResultKind.STREET
                        )
                    )
                }
            }

            // 4. אם המשתמש הקליד "שםרחוב שםעיר" בלי פסיק (כולל ערים בנות שתי מילים כמו "הרצל תל אביב")
            val rawTokens = trimmed.split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (secondPart.isEmpty() && houseNumberToken == null && rawTokens.size >= 2) {
                val maxCityWords = minOf(2, rawTokens.size - 1)
                for (cityWordCount in 1..maxCityWords) {
                    val splitIdx = rawTokens.size - cityWordCount
                    val possibleStreetRaw = rawTokens.subList(0, splitIdx).joinToString(" ")
                    val possibleCityRaw = rawTokens.subList(splitIdx, rawTokens.size).joinToString(" ")
                    val possibleStreetExp = TransitRepository.expandHebrewAbbreviations(possibleStreetRaw)
                    val possibleCityExp = TransitRepository.expandHebrewAbbreviations(possibleCityRaw)

                    val comboArgs = mutableListOf<String>()
                    val psCond = buildDualTokenWhereClause(
                        column = "street_name",
                        rawQuery = possibleStreetRaw,
                        expQuery = possibleStreetExp,
                        argsOut = comboArgs
                    )
                    val pcCond = buildDualTokenWhereClause(
                        column = "city",
                        rawQuery = possibleCityRaw,
                        expQuery = possibleCityExp,
                        argsOut = comboArgs
                    )
                    comboArgs.add(possibleStreetExp)
                    comboArgs.add("40")

                    db.rawQuery(
                        """
                        SELECT city, street_name, lat, lon
                        FROM streets
                        WHERE $psCond AND $pcCond
                        ORDER BY CASE WHEN street_name = ? THEN 0 ELSE 1 END, city, street_name
                        LIMIT ?
                        """.trimIndent(),
                        comboArgs.toTypedArray()
                    ).use { cursor ->
                        while (cursor.moveToNext()) {
                            val city = cursor.getString(0) ?: ""
                            val street = cursor.getString(1) ?: continue
                            if (!matchesQueryWords(street, possibleStreetRaw) ||
                                !matchesQueryWords(city, possibleCityRaw)
                            ) {
                                continue
                            }

                            val lat = cursor.getDouble(2)
                            val lon = cursor.getDouble(3)
                            results.add(
                                AddressResult(
                                    title = street,
                                    subtitle = if (city.isNotBlank()) "רחוב • $city" else "רחוב",
                                    latitude = lat,
                                    longitude = lon,
                                    kind = ResultKind.STREET
                                )
                            )
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // אם מאגר הכתובות טרם יובא או חלקי - מחזיר מה שנמצא בלי לקרוס
        } finally {
            db.close()
        }

        val rankBaseQuery = rawQuery.split(",").firstOrNull()?.trim().orEmpty().ifBlank { trimmed }
        val distinctResults = results.distinctBy { "${it.kind}|${it.title}|${it.subtitle}" }

        val rankedResults = distinctResults.sortedWith(
            compareBy<AddressResult>(
                { item -> matchRank(item.title, rankBaseQuery) },
                { item ->
                    if (preferredCity.isBlank()) {
                        1
                    } else {
                        val cityPart = when (item.kind) {
                            ResultKind.CITY -> item.title
                            ResultKind.STREET -> item.subtitle.removePrefix("רחוב • ").trim()
                            ResultKind.ADDRESS -> item.subtitle
                            ResultKind.PLACE -> ""
                        }
                        if (cityPart.isNotEmpty() && TransitRepository.citiesMatch(cityPart, preferredCity)) 0 else 1
                    }
                },
                { item ->
                    when (item.kind) {
                        ResultKind.ADDRESS -> 0
                        ResultKind.CITY -> 1
                        ResultKind.PLACE -> 2
                        ResultKind.STREET -> 3
                    }
                },
                { it.title }
            )
        )

        return rankedResults.take(safeLimit)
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

            return bestSettlement?.let { "סמוך ל$it" }
        } catch (_: Exception) {
            return null
        } finally {
            db.close()
        }
    }
}
