package il.co.israeltransit.offline.maps

import android.content.Context
import il.co.israeltransit.offline.R
import il.co.israeltransit.offline.database.TransitDatabase

data class TransitStopLine(
    val routeId: String,
    val lineNumber: String,
    val lineName: String,
    val agencyName: String = "",
    val routeType: String = "3",
    val patternId: Int = 0
)

class TransitStopDetailsRepository(context: Context) {

    private val appContext = context.applicationContext
    private val database = TransitDatabase(appContext)

    fun getLinesForStop(stopId: String): List<TransitStopLine> {
        require(stopId.isNotBlank()) { appContext.getString(R.string.stop_details_invalid_stop_id) }

        val db = database.openReadOnly()
            ?: throw IllegalStateException(appContext.getString(R.string.db_cannot_open_transit_db))

        return db.use { readableDatabase ->
            val result = mutableListOf<TransitStopLine>()
            val seenRouteIds = HashSet<String>()

            val sql = """
                SELECT
                    r.route_id,
                    COALESCE(NULLIF(r.route_short_name, ''), r.route_id) AS line_number,
                    COALESCE(r.route_long_name, '') AS line_name,
                    COALESCE(a.agency_name, '') AS agency_name,
                    COALESCE(r.route_type, '3') AS route_type,
                    rp.pattern_id AS pattern_id
                FROM stops AS s
                INNER JOIN route_pattern_stops AS rps
                    ON rps.stop_idx = s.stop_idx
                INNER JOIN route_patterns AS rp
                    ON rp.pattern_id = rps.pattern_id
                INNER JOIN routes AS r
                    ON r.route_idx = rp.route_idx
                LEFT JOIN agency AS a
                    ON a.agency_id = r.agency_id
                WHERE s.stop_id = ? OR s.parent_station = ?
                ORDER BY rp.stop_count DESC, rp.pattern_id
                LIMIT 400
            """.trimIndent()

            readableDatabase.rawQuery(sql, arrayOf(stopId, stopId)).use { cursor ->
                val routeIdIndex = cursor.getColumnIndexOrThrow("route_id")
                val lineNumberIndex = cursor.getColumnIndexOrThrow("line_number")
                val lineNameIndex = cursor.getColumnIndexOrThrow("line_name")
                val agencyNameIndex = cursor.getColumnIndexOrThrow("agency_name")
                val routeTypeIndex = cursor.getColumnIndexOrThrow("route_type")
                val patternIdIndex = cursor.getColumnIndexOrThrow("pattern_id")

                while (cursor.moveToNext()) {
                    val rId = cursor.getString(routeIdIndex) ?: continue
                    if (!seenRouteIds.add(rId)) continue
                    result.add(
                        TransitStopLine(
                            routeId = rId,
                            lineNumber = cursor.getString(lineNumberIndex) ?: rId,
                            lineName = cursor.getString(lineNameIndex) ?: "",
                            agencyName = cursor.getString(agencyNameIndex) ?: "",
                            routeType = cursor.getString(routeTypeIndex) ?: "3",
                            patternId = cursor.getInt(patternIdIndex)
                        )
                    )
                    if (result.size >= 100) break
                }
            }

            result.sortedWith(
                compareBy<TransitStopLine>(
                    { it.lineNumber.filter(Char::isDigit).toIntOrNull() ?: Int.MAX_VALUE },
                    { it.lineNumber },
                    { it.lineName }
                )
            )
        }
    }
}
