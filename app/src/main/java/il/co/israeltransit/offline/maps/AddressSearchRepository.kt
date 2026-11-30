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

    private fun sqlStrippedExpr(col: String): String {
        return "REPLACE(REPLACE(REPLACE(REPLACE($col, 'י', ''), 'ו', ''), '\"', ''), '''', '')"
    }

    private fun skeletonOf(text: String): String {
        return TransitRepository.normalizeSearchPunctuation(text)
            .replace("י", "")
            .replace("ו", "")
            .trim()
    }

    private fun matchesFuzzy(candidate: String, rawQuery: String): Boolean {
        val qNorm = TransitRepository.normalizeSearchPunctuation(rawQuery)
        val qFuzzy = TransitRepository.normalizeHebrewForSearch(rawQuery)
        val cNorm = TransitRepository.normalizeSearchPunctuation(candidate)
        val cFuzzy = TransitRepository.normalizeHebrewForSearch(candidate)
        if (qNorm.isEmpty()) return true
        val tokens = qNorm.split(" ").filter { it.isNotEmpty() }
        val fuzzyTokens = qFuzzy.split(" ").filter { it.isNotEmpty() }
        return tokens.all { cNorm.contains(it) } ||
            (fuzzyTokens.isNotEmpty() && fuzzyTokens.all { cFuzzy.contains(it) })
    }

    fun search(
        rawQuery: String,
        limit: Int = 25,
        preferredCity: String = ""
    ): List<AddressResult> {
        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty()) return emptyList()

        val db = openReadOnly() ?: return emptyList()
        val results = mutableListOf<AddressResult>()
        val safeLimit = limit.coerceIn(1, 100)

        try {
            // הפרדה לפי פסיק אם המשתמש הקליד "רחוב, עיר"
            val commaParts = trimmed.split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }

            val firstPart = commaParts.firstOrNull().orEmpty()
            val secondPart = commaParts.getOrNull(1).orEmpty()
            val expandedSecond = TransitRepository.expandHebrewAbbreviations(secondPart)

            // זיהוי מספר בית (למשל "הרצל 15" או "הרצל 15א")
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
            val streetWords = TransitRepository.expandHebrewAbbreviations(rawStreetWords)
            val expandedTrimmed = TransitRepository.expandHebrewAbbreviations(trimmed)

            // 1. חיפוש כתובת מדויקת עם מספר בית אם הוזן מספר
            if (houseNumberToken != null && streetWords.isNotBlank()) {
                val streetSkel = skeletonOf(streetWords)
                val streetCond = if (streetSkel.length >= 2) {
                    "(s.street_name LIKE ? OR ${sqlStrippedExpr("s.street_name")} LIKE ?)"
                } else {
                    "s.street_name LIKE ?"
                }

                val citySkel = skeletonOf(expandedSecond)
                val cityCond = if (expandedSecond.isNotEmpty()) {
                    if (citySkel.length >= 2) {
                        " AND (s.city LIKE ? OR ${sqlStrippedExpr("s.city")} LIKE ?)"
                    } else {
                        " AND s.city LIKE ?"
                    }
                } else ""

                val sql = """
                    SELECT s.city, s.street_name, a.house_number, a.lat, a.lon
                    FROM addresses a
                    JOIN streets s ON s.street_id = a.street_id
                    WHERE $streetCond AND a.house_number = ?$cityCond
                    ORDER BY CASE WHEN s.street_name = ? THEN 0 ELSE 1 END, s.city, s.street_name
                    LIMIT ?
                """.trimIndent()

                val args = mutableListOf<String>()
                args.add("%$streetWords%")
                if (streetSkel.length >= 2) args.add("%$streetSkel%")
                args.add(houseNumberToken)
                if (expandedSecond.isNotEmpty()) {
                    args.add("%$expandedSecond%")
                    if (citySkel.length >= 2) args.add("%$citySkel%")
                }
                args.add(streetWords)
                args.add(maxOf(safeLimit, 25).toString())

                db.rawQuery(sql, args.toTypedArray()).use { cursor ->
                    while (cursor.moveToNext()) {
                        val city = cursor.getString(0) ?: ""
                        val street = cursor.getString(1) ?: ""
                        val house = cursor.getString(2) ?: ""
                        val lat = cursor.getDouble(3)
                        val lon = cursor.getDouble(4)

                        if (!matchesFuzzy(street, streetWords)) continue
                        if (expandedSecond.isNotEmpty() && !matchesFuzzy(city, expandedSecond)) continue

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

            // 2. חיפוש ערים, יישובים, שכונות ומוסדות/אתרים מרכזיים (רק אם לא הוזן מספר בית או פסיק)
            if (houseNumberToken == null && secondPart.isEmpty()) {
                val placeSkel = skeletonOf(expandedTrimmed)
                val placeCond = if (placeSkel.length >= 2) {
                    "(name LIKE ? OR ${sqlStrippedExpr("name")} LIKE ?)"
                } else {
                    "name LIKE ?"
                }
                val placeArgs = mutableListOf<String>()
                placeArgs.add("%$expandedTrimmed%")
                if (placeSkel.length >= 2) placeArgs.add("%$placeSkel%")
                placeArgs.add(expandedTrimmed)
                placeArgs.add("$expandedTrimmed%")
                placeArgs.add(30.toString())

                db.rawQuery(
                    """
                    SELECT name, kind, lat, lon
                    FROM places
                    WHERE $placeCond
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
                        if (!matchesFuzzy(name, expandedTrimmed)) continue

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
            val streetQuery = streetWords.ifBlank { expandedTrimmed }
            val streetSkel = skeletonOf(streetQuery)
            val streetCond = if (streetSkel.length >= 2) {
                "(street_name LIKE ? OR ${sqlStrippedExpr("street_name")} LIKE ?)"
            } else {
                "street_name LIKE ?"
            }
            val citySkel = skeletonOf(expandedSecond)
            val cityCond = if (expandedSecond.isNotEmpty()) {
                if (citySkel.length >= 2) {
                    " AND (city LIKE ? OR ${sqlStrippedExpr("city")} LIKE ?)"
                } else {
                    " AND city LIKE ?"
                }
            } else ""

            val streetSql = """
                SELECT city, street_name, lat, lon
                FROM streets
                WHERE $streetCond$cityCond
                ORDER BY
                    CASE WHEN street_name = ? THEN 0 WHEN street_name LIKE ? THEN 1 ELSE 2 END,
                    city, street_name
                LIMIT ?
            """.trimIndent()

            val streetArgs = mutableListOf<String>()
            streetArgs.add("%$streetQuery%")
            if (streetSkel.length >= 2) streetArgs.add("%$streetSkel%")
            if (expandedSecond.isNotEmpty()) {
                streetArgs.add("%$expandedSecond%")
                if (citySkel.length >= 2) streetArgs.add("%$citySkel%")
            }
            streetArgs.add(streetQuery)
            streetArgs.add("$streetQuery%")
            streetArgs.add((safeLimit * 2).toString())

            db.rawQuery(streetSql, streetArgs.toTypedArray()).use { cursor ->
                while (cursor.moveToNext()) {
                    val city = cursor.getString(0) ?: ""
                    val street = cursor.getString(1) ?: continue
                    if (!matchesFuzzy(street, streetQuery)) continue
                    if (expandedSecond.isNotEmpty() && !matchesFuzzy(city, expandedSecond)) continue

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

            // 4. אם המשתמש הקליד "שםרחוב שםעיר" בלי פסיק (למשל "הרצל רחובות" או "ככר דניה ירושלים")
            val expandedTokens = expandedTrimmed.split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (secondPart.isEmpty() && houseNumberToken == null && expandedTokens.size >= 2) {
                val possibleStreet = expandedTokens.dropLast(1).joinToString(" ")
                val possibleCity = expandedTokens.last()
                val pStreetSkel = skeletonOf(possibleStreet)
                val pCitySkel = skeletonOf(possibleCity)

                val psCond = if (pStreetSkel.length >= 2) {
                    "(street_name LIKE ? OR ${sqlStrippedExpr("street_name")} LIKE ?)"
                } else {
                    "street_name LIKE ?"
                }
                val pcCond = if (pCitySkel.length >= 2) {
                    "(city LIKE ? OR ${sqlStrippedExpr("city")} LIKE ?)"
                } else {
                    "city LIKE ?"
                }

                val comboArgs = mutableListOf<String>()
                comboArgs.add("%$possibleStreet%")
                if (pStreetSkel.length >= 2) comboArgs.add("%$pStreetSkel%")
                comboArgs.add("%$possibleCity%")
                if (pCitySkel.length >= 2) comboArgs.add("%$pCitySkel%")
                comboArgs.add(possibleStreet)

                db.rawQuery(
                    """
                    SELECT city, street_name, lat, lon
                    FROM streets
                    WHERE $psCond AND $pcCond
                    ORDER BY CASE WHEN street_name = ? THEN 0 ELSE 1 END, city, street_name
                    LIMIT 20
                    """.trimIndent(),
                    comboArgs.toTypedArray()
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val city = cursor.getString(0) ?: ""
                        val street = cursor.getString(1) ?: continue
                        if (!matchesFuzzy(street, possibleStreet) || !matchesFuzzy(city, possibleCity)) continue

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

        } catch (_: Exception) {
            // אם מאגר הכתובות טרם יובא או חלקי - מחזיר מה שנמצא בלי לקרוס
        } finally {
            db.close()
        }

        val distinctResults = results.distinctBy { "${it.kind}|${it.title}|${it.subtitle}" }
        val rankedResults = if (preferredCity.isNotBlank()) {
            distinctResults.sortedWith(
                compareBy<AddressResult>(
                    { item ->
                        val cityPart = when (item.kind) {
                            ResultKind.CITY -> item.title
                            ResultKind.STREET -> item.subtitle.removePrefix("רחוב • ").trim()
                            ResultKind.ADDRESS -> item.subtitle
                            ResultKind.PLACE -> ""
                        }
                        if (cityPart.isNotEmpty() && TransitRepository.citiesMatch(cityPart, preferredCity)) 0 else 1
                    },
                    { item ->
                        val normTitle = TransitRepository.normalizeSearchPunctuation(item.title)
                        val normQ = TransitRepository.normalizeSearchPunctuation(trimmed)
                        when {
                            normTitle == normQ -> 0
                            normTitle.startsWith(normQ) -> 1
                            else -> 2
                        }
                    }
                )
            )
        } else {
            distinctResults
        }

        return rankedResults.take(safeLimit)
    }

    /**
     * זיהוי הכתובת, הרחוב, השכונה או היישוב הקרוב ביותר לקואורדינטה (עבור לחיצה ארוכה על המפה)
     */
    fun findNearestPlaceLabel(latitude: Double, longitude: Double): String? {
        val db = openReadOnly() ?: return null
        val cosLat = cos(Math.toRadians(latitude)).coerceAtLeast(0.1)

        try {
            // 1. חיפוש כתובת/בניין קרוב ברדיוס של ~180 מטר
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

            // 2. חיפוש רחוב קרוב ברדיוס של ~900 מטר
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

            // 3. גיבוי: עדיפות לשכונה/רובע בטווח של ~2.5 ק"מ על פני כפר/יישוב חיצוני סמוך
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

            // חיפוש עיר/יישוב קרוב ברדיוס של ~10 ק"מ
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
