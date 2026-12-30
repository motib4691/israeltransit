package il.co.israeltransit.offline.maps

import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream

/**
 * Offline vector & raster map style for Israel (OsmAnd-inspired, Light & Dark).
 *
 * Supports:
 * - Built-in PMTiles (Tilemaker schema)
 * - External MBTiles / PMTiles (Shortbread, OpenMapTiles, Protomaps, or Raster tiles)
 * Glyphs: bundled inside the APK assets.
 */
object OfflineMapStyle {

    private const val SOURCE_ID = "israel-basemap"
    private const val FONT_STACK = "Noto Sans Regular"

    private const val GLYPHS_URL =
        "asset://glyphs/{fontstack}/{range}.pbf"

    private enum class MapSchema {
        LOCAL_TILEMAKER,
        OPENMAPTILES,
        PROTOMAPS,
        SHORTBREAD,
        RASTER
    }

    private data class DetectedMapInfo(
        val sourceUrl: String,
        val schema: MapSchema
    )

    private data class Palette(
        val background: String,
        val water: String,
        val waterway: String,
        val forest: String,
        val park: String,
        val residential: String,
        val buildingFill: String,
        val buildingOutline: String,
        val railway: String,
        val lightRail: String,
        val walkingPath: String,
        val serviceRoad: String,
        val minorCasing: String,
        val minorFill: String,
        val majorCasing: String,
        val majorFill: String,
        val primaryCasing: String,
        val primaryFill: String,
        val highwayCasing: String,
        val highwayFill: String,
        val shieldHalo: String,
        val shieldText: String,
        val waterText: String,
        val landuseText: String,
        val streetText: String,
        val airportText: String,
        val stationText: String,
        val tramText: String,
        val poiHospital: String,
        val poiUniversity: String,
        val poiMall: String,
        val poiParking: String,
        val poiDefault: String,
        val neighbourhoodText: String,
        val villageText: String,
        val cityText: String,
        val textHalo: String
    )

    private fun palette(isDark: Boolean): Palette {
        return if (isDark) {
            Palette(
                background = "#1B2028",
                water = "#162C42",
                waterway = "#1F3E5C",
                forest = "#1D3224",
                park = "#213829",
                residential = "#202630",
                buildingFill = "#29313D",
                buildingOutline = "#364150",
                railway = "#64748B",
                lightRail = "#9575CD",
                walkingPath = "#B86B5A",
                serviceRoad = "#2A323D",
                minorCasing = "#14181E",
                minorFill = "#303946",
                majorCasing = "#3D321D",
                majorFill = "#5E4D2C",
                primaryCasing = "#4D3919",
                primaryFill = "#735424",
                highwayCasing = "#592E1C",
                highwayFill = "#8A4B30",
                shieldHalo = "#991B1B",
                shieldText = "#FFFFFF",
                waterText = "#64B5F6",
                landuseText = "#81C784",
                streetText = "#E2E8F0",
                airportText = "#4FC3F7",
                stationText = "#90CAF9",
                tramText = "#B39DDB",
                poiHospital = "#EF5350",
                poiUniversity = "#7986CB",
                poiMall = "#BA68C8",
                poiParking = "#4FC3F7",
                poiDefault = "#BCAAA4",
                neighbourhoodText = "#94A3B8",
                villageText = "#CBD5E1",
                cityText = "#F8FAFC",
                textHalo = "#11161D"
            )
        } else {
            Palette(
                background = "#F1EEE8",
                water = "#AAD3DF",
                waterway = "#89C4D8",
                forest = "#ADD19E",
                park = "#C8FACC",
                residential = "#EAE6DE",
                buildingFill = "#D8D0C8",
                buildingOutline = "#C2B8AE",
                railway = "#787878",
                lightRail = "#7E57C2",
                walkingPath = "#E06D53",
                serviceRoad = "#FFFFFF",
                minorCasing = "#C9C3B8",
                minorFill = "#FFFFFF",
                majorCasing = "#D5B16E",
                majorFill = "#FFF2BA",
                primaryCasing = "#D5A158",
                primaryFill = "#FCD6A4",
                highwayCasing = "#D96B43",
                highwayFill = "#F9B29C",
                shieldHalo = "#C62828",
                shieldText = "#FFFFFF",
                waterText = "#1565C0",
                landuseText = "#2E7D32",
                streetText = "#2D2D2D",
                airportText = "#0277BD",
                stationText = "#0D47A1",
                tramText = "#5E35B1",
                poiHospital = "#C62828",
                poiUniversity = "#283593",
                poiMall = "#6A1B9A",
                poiParking = "#0277BD",
                poiDefault = "#4E342E",
                neighbourhoodText = "#5E5E5E",
                villageText = "#37474F",
                cityText = "#1E293B",
                textHalo = "#FFFFFF"
            )
        }
    }

    fun create(pmtilesFile: File, isDark: Boolean = false): String {
        require(pmtilesFile.exists() && pmtilesFile.isFile) {
            "Map archive does not exist or is not a file"
        }
        require(pmtilesFile.canRead() && pmtilesFile.length() > 0L) {
            "Map archive is empty or unreadable"
        }

        val info = detectMapInfo(pmtilesFile)
        val p = palette(isDark)

        val source = when (info.schema) {
            MapSchema.RASTER -> JSONObject()
                .put("type", "raster")
                .put("url", info.sourceUrl)
                .put("tileSize", 256)
                .put("attribution", "© OpenStreetMap contributors")

            else -> JSONObject()
                .put("type", "vector")
                .put("url", info.sourceUrl)
                .put("attribution", "© OpenStreetMap contributors")
        }

        val sources = JSONObject().put(SOURCE_ID, source)

        val layers = when (info.schema) {
            MapSchema.RASTER -> buildRasterLayers(p, isDark)
            MapSchema.OPENMAPTILES -> buildOpenMapTilesLayers(p)
            MapSchema.PROTOMAPS -> buildProtomapsLayers(p)
            MapSchema.SHORTBREAD -> buildShortbreadLayers(p)
            MapSchema.LOCAL_TILEMAKER -> buildLocalTilemakerLayers(p)
        }

        return JSONObject()
            .put("version", 8)
            .put("name", "Israel Offline Vector Map")
            .put("glyphs", GLYPHS_URL)
            .put("sources", sources)
            .put("layers", layers)
            .toString()
    }

    private fun detectMapInfo(file: File): DetectedMapInfo {
        val isMbtiles = file.name.endsWith(".mbtiles", ignoreCase = true) || isSqliteFile(file)
        if (isMbtiles) {
            val url = "mbtiles://${file.absolutePath}"
            val schema = detectMbtilesSchema(file)
            return DetectedMapInfo(url, schema)
        }

        val url = "pmtiles://${Uri.fromFile(file)}"
        val schema = detectPmtilesSchema(file)
        return DetectedMapInfo(url, schema)
    }

    private fun isSqliteFile(file: File): Boolean {
        return try {
            FileInputStream(file).use { input ->
                val header = ByteArray(16)
                if (input.read(header) != 16) return false
                header.contentEquals("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII))
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun detectMbtilesSchema(file: File): MapSchema {
        return try {
            val db = SQLiteDatabase.openDatabase(
                file.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY
            )
            try {
                var format = ""
                var jsonMeta = ""
                var nameMeta = ""
                db.rawQuery("SELECT name, value FROM metadata", null).use { cursor ->
                    while (cursor.moveToNext()) {
                        val k = cursor.getString(0)?.lowercase().orEmpty()
                        val v = cursor.getString(1).orEmpty()
                        when (k) {
                            "format" -> format = v.lowercase()
                            "json" -> jsonMeta = v
                            "name" -> nameMeta = v
                        }
                    }
                }

                if (format in setOf("png", "jpg", "jpeg", "webp")) {
                    return MapSchema.RASTER
                }

                val layerIds = extractVectorLayerIds(jsonMeta)
                if (layerIds.isEmpty() && nameMeta.contains("shortbread", ignoreCase = true)) {
                    return MapSchema.SHORTBREAD
                }
                classifyVectorLayers(layerIds, defaultSchema = MapSchema.OPENMAPTILES)
            } finally {
                db.close()
            }
        } catch (_: Exception) {
            MapSchema.OPENMAPTILES
        }
    }

    private fun detectPmtilesSchema(file: File): MapSchema {
        return try {
            RandomAccessFile(file, "r").use { raf ->
                if (raf.length() < 127L) return MapSchema.LOCAL_TILEMAKER
                val header = ByteArray(127)
                raf.readFully(header)
                val magic = "PMTiles".toByteArray(Charsets.US_ASCII)
                if (!header.copyOfRange(0, 7).contentEquals(magic) || (header[7].toInt() and 0xFF) != 3) {
                    return MapSchema.LOCAL_TILEMAKER
                }

                val tileType = header[99].toInt() and 0xFF
                if (tileType != 1) {
                    return MapSchema.RASTER
                }

                val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                val metaOffset = bb.getLong(24)
                val metaLength = bb.getLong(32)
                val internalCompression = header[97].toInt() and 0xFF

                if (metaOffset <= 0L || metaLength <= 0L || metaLength > 2 * 1024 * 1024L) {
                    return if (file.name == OfflineMapStorage.MAP_FILE_NAME) {
                        MapSchema.LOCAL_TILEMAKER
                    } else {
                        MapSchema.OPENMAPTILES
                    }
                }

                val rawMeta = ByteArray(metaLength.toInt())
                raf.seek(metaOffset)
                raf.readFully(rawMeta)

                val metaText = if (internalCompression == 2) {
                    GZIPInputStream(ByteArrayInputStream(rawMeta)).use { it.readBytes().toString(Charsets.UTF_8) }
                } else {
                    rawMeta.toString(Charsets.UTF_8)
                }

                val layerIds = extractVectorLayerIds(metaText)
                val fallback = if (file.name == OfflineMapStorage.MAP_FILE_NAME) {
                    MapSchema.LOCAL_TILEMAKER
                } else {
                    MapSchema.OPENMAPTILES
                }
                classifyVectorLayers(layerIds, defaultSchema = fallback)
            }
        } catch (_: Exception) {
            if (file.name == OfflineMapStorage.MAP_FILE_NAME) {
                MapSchema.LOCAL_TILEMAKER
            } else {
                MapSchema.OPENMAPTILES
            }
        }
    }

    private fun extractVectorLayerIds(jsonText: String): Set<String> {
        if (jsonText.isBlank()) return emptySet()
        return try {
            val obj = JSONObject(jsonText)
            val arr = obj.optJSONArray("vector_layers") ?: return emptySet()
            val ids = HashSet<String>(arr.length() * 2)
            for (i in 0 until arr.length()) {
                val id = arr.optJSONObject(i)?.optString("id")?.lowercase()?.trim()
                if (!id.isNullOrEmpty()) ids.add(id)
            }
            ids
        } catch (_: Exception) {
            emptySet()
        }
    }

    private fun classifyVectorLayers(layerIds: Set<String>, defaultSchema: MapSchema): MapSchema {
        if (layerIds.isEmpty()) return defaultSchema
        return when {
            "ocean" in layerIds && "roads" in layerIds -> MapSchema.LOCAL_TILEMAKER
            "streets" in layerIds -> MapSchema.SHORTBREAD
            "transportation" in layerIds -> MapSchema.OPENMAPTILES
            "earth" in layerIds && "roads" in layerIds -> MapSchema.PROTOMAPS
            else -> defaultSchema
        }
    }

    private fun buildRasterLayers(p: Palette, isDark: Boolean): JSONArray {
        val paint = JSONObject()
        if (isDark) {
            paint.put("raster-brightness-max", 0.72)
                .put("raster-contrast", 0.1)
                .put("raster-saturation", -0.15)
        }
        return JSONArray()
            .put(backgroundLayer(p))
            .put(
                JSONObject()
                    .put("id", "raster-tiles")
                    .put("type", "raster")
                    .put("source", SOURCE_ID)
                    .put("paint", paint)
            )
    }

    private fun buildLocalTilemakerLayers(p: Palette): JSONArray {
        return JSONArray()
            .put(backgroundLayer(p))
            .put(oceanLayer(p))
            .put(inlandWaterLayer(p))
            .put(landuseLayer(p))
            .put(waterwayLayer(p))
            .put(railwayLayer(p))
            .put(walkingPathsLayer(p))
            .put(serviceRoadsLayer(p))
            .put(minorRoadsCasingLayer(p))
            .put(majorRoadsCasingLayer(p))
            .put(highwaysCasingLayer(p))
            .put(minorRoadsFillLayer(p))
            .put(majorRoadsFillLayer(p))
            .put(highwaysFillLayer(p))
            .put(highwayShieldsLayer(p))
            .put(waterLabelsLayer(p))
            .put(waterwayLabelsLayer(p))
            .put(landuseLabelsLayer(p))
            .put(streetLabelsLayer(p))
            .put(airportLabelsLayer(p))
            .put(stationLabelsLayer(p))
            .put(tramStopLabelsLayer(p))
            .put(poiLabelsLayer(p))
            .put(neighbourhoodLabelsLayer(p))
            .put(villageLabelsLayer(p))
            .put(cityLabelsLayer(p))
    }

    private fun buildShortbreadLayers(p: Palette): JSONArray {
        val sbNameExpr = JSONArray()
            .put("coalesce")
            .put(JSONArray().put("get").put("name_he"))
            .put(JSONArray().put("get").put("name:he"))
            .put(JSONArray().put("get").put("name"))
            .put(JSONArray().put("get").put("name_en"))
            .put(JSONArray().put("get").put("name:en"))

        return JSONArray()
            .put(backgroundLayer(p))
            .put(
                JSONObject()
                    .put("id", "sb-ocean")
                    .put("type", "fill")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "ocean")
                    .put("paint", JSONObject().put("fill-color", p.water))
            )
            .put(
                JSONObject()
                    .put("id", "sb-land")
                    .put("type", "fill")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "land")
                    .put(
                        "paint",
                        JSONObject()
                            .put(
                                "fill-color",
                                JSONArray()
                                    .put("match")
                                    .put(JSONArray().put("get").put("kind"))
                                    .put("forest").put(p.forest)
                                    .put("wood").put(p.forest)
                                    .put("park").put(p.park)
                                    .put("grass").put(p.park)
                                    .put("meadow").put(p.park)
                                    .put("recreation_ground").put(p.park)
                                    .put("cemetery").put(p.park)
                                    .put("garden").put(p.park)
                                    .put("allotments").put(p.park)
                                    .put("orchard").put(p.park)
                                    .put("vineyard").put(p.park)
                                    .put("residential").put(p.residential)
                                    .put("commercial").put(p.residential)
                                    .put("industrial").put(p.residential)
                                    .put("retail").put(p.residential)
                                    .put(p.park)
                            )
                            .put("fill-opacity", 0.78)
                    )
            )
            .put(
                JSONObject()
                    .put("id", "sb-water-polygons")
                    .put("type", "fill")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "water_polygons")
                    .put("paint", JSONObject().put("fill-color", p.water))
            )
            .put(
                JSONObject()
                    .put("id", "sb-water-lines")
                    .put("type", "line")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "water_lines")
                    .put("layout", JSONObject().put("line-cap", "round").put("line-join", "round"))
                    .put(
                        "paint",
                        JSONObject()
                            .put("line-color", p.waterway)
                            .put("line-width", zoomWidth(9 to 0.9, 13 to 2.0, 16 to 3.5))
                    )
            )
            .put(
                JSONObject()
                    .put("id", "sb-buildings")
                    .put("type", "fill")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "buildings")
                    .put("minzoom", 13)
                    .put(
                        "paint",
                        JSONObject()
                            .put("fill-color", p.buildingFill)
                            .put("fill-outline-color", p.buildingOutline)
                            .put("fill-opacity", 0.88)
                    )
            )
            .put(
                JSONObject()
                    .put("id", "sb-railway")
                    .put("type", "line")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "streets")
                    .put("filter", fieldIn("kind", "rail", "narrow_gauge", "subway"))
                    .put(
                        "paint",
                        JSONObject()
                            .put("line-color", p.railway)
                            .put("line-width", zoomWidth(8 to 0.9, 13 to 1.8, 16 to 2.8))
                            .put("line-dasharray", JSONArray().put(3).put(2))
                    )
            )
            .put(
                JSONObject()
                    .put("id", "sb-light-rail")
                    .put("type", "line")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "streets")
                    .put("filter", fieldIn("kind", "light_rail", "tram"))
                    .put(
                        "paint",
                        JSONObject()
                            .put("line-color", p.lightRail)
                            .put("line-width", zoomWidth(10 to 1.2, 13 to 2.0, 16 to 3.0))
                            .put("line-dasharray", JSONArray().put(3).put(2))
                    )
            )
            .put(
                JSONObject()
                    .put("id", "sb-paths")
                    .put("type", "line")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "streets")
                    .put("minzoom", 13)
                    .put(
                        "filter",
                        fieldIn("kind", "path", "footway", "cycleway", "steps", "pedestrian", "track", "bridleway")
                    )
                    .put("layout", JSONObject().put("line-cap", "round").put("line-join", "round"))
                    .put(
                        "paint",
                        JSONObject()
                            .put("line-color", p.walkingPath)
                            .put("line-width", zoomWidth(13 to 1.1, 16 to 2.2))
                            .put("line-dasharray", JSONArray().put(2.0).put(1.8))
                    )
            )
            .put(
                sbRoadLayer(
                    id = "sb-service-casing",
                    filter = fieldEquals("kind", "service"),
                    color = p.minorCasing,
                    widthExpr = zoomWidth(13 to 2.0, 16 to 5.0),
                    minZoom = 13
                )
            )
            .put(
                sbRoadLayer(
                    id = "sb-service-roads",
                    filter = fieldEquals("kind", "service"),
                    color = p.serviceRoad,
                    widthExpr = zoomWidth(13 to 1.2, 16 to 3.5),
                    minZoom = 13
                )
            )
            .put(
                sbRoadLayer(
                    id = "sb-minor-casing",
                    filter = fieldIn("kind", "residential", "unclassified", "living_street", "road"),
                    color = p.minorCasing,
                    widthExpr = zoomWidth(11 to 1.4, 13 to 4.2, 16 to 10.5),
                    minZoom = 11
                )
            )
            .put(
                sbRoadLayer(
                    id = "sb-secondary-casing",
                    filter = fieldIn("kind", "secondary", "secondary_link", "tertiary", "tertiary_link"),
                    color = p.majorCasing,
                    widthExpr = zoomWidth(9 to 1.6, 13 to 5.4, 16 to 12.5),
                    minZoom = 9
                )
            )
            .put(
                sbRoadLayer(
                    id = "sb-primary-casing",
                    filter = fieldIn("kind", "primary", "primary_link"),
                    color = p.primaryCasing,
                    widthExpr = zoomWidth(8 to 1.6, 13 to 6.0, 16 to 13.5),
                    minZoom = 8
                )
            )
            .put(
                sbRoadLayer(
                    id = "sb-highway-casing",
                    filter = fieldIn("kind", "motorway", "motorway_link", "trunk", "trunk_link"),
                    color = p.highwayCasing,
                    widthExpr = zoomWidth(6 to 1.5, 10 to 3.2, 14 to 7.8, 16 to 15.5),
                    minZoom = 6
                )
            )
            .put(
                sbRoadLayer(
                    id = "sb-minor-fill",
                    filter = fieldIn("kind", "residential", "unclassified", "living_street", "road"),
                    color = p.minorFill,
                    widthExpr = zoomWidth(11 to 0.8, 13 to 2.8, 16 to 8.5),
                    minZoom = 11
                )
            )
            .put(
                sbRoadLayer(
                    id = "sb-secondary-fill",
                    filter = fieldIn("kind", "secondary", "secondary_link", "tertiary", "tertiary_link"),
                    color = p.majorFill,
                    widthExpr = zoomWidth(9 to 1.0, 13 to 3.8, 16 to 10.0),
                    minZoom = 9
                )
            )
            .put(
                sbRoadLayer(
                    id = "sb-primary-fill",
                    filter = fieldIn("kind", "primary", "primary_link"),
                    color = p.primaryFill,
                    widthExpr = zoomWidth(8 to 1.0, 13 to 4.4, 16 to 11.0),
                    minZoom = 8
                )
            )
            .put(
                sbRoadLayer(
                    id = "sb-highway-fill",
                    filter = fieldIn("kind", "motorway", "motorway_link", "trunk", "trunk_link"),
                    color = p.highwayFill,
                    widthExpr = zoomWidth(6 to 0.9, 10 to 2.0, 14 to 5.8, 16 to 12.5),
                    minZoom = 6
                )
            )
            .put(
                JSONObject()
                    .put("id", "sb-water-labels")
                    .put("type", "symbol")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "water_polygons_labels")
                    .put("minzoom", 8)
                    .put(
                        "layout",
                        JSONObject()
                            .put("text-field", sbNameExpr)
                            .put("text-font", JSONArray().put(FONT_STACK))
                            .put("text-size", 11.5)
                            .put("text-max-width", 8)
                    )
                    .put(
                        "paint",
                        JSONObject()
                            .put("text-color", p.waterText)
                            .put("text-halo-color", p.textHalo)
                            .put("text-halo-width", 1.6)
                    )
            )
            .put(
                JSONObject()
                    .put("id", "sb-street-labels")
                    .put("type", "symbol")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "street_labels")
                    .put("minzoom", 13)
                    .put(
                        "layout",
                        JSONObject()
                            .put("symbol-placement", "line")
                            .put("text-field", sbNameExpr)
                            .put("text-font", JSONArray().put(FONT_STACK))
                            .put("text-size", zoomWidth(13 to 10.5, 16 to 13.0))
                            .put("text-max-width", 8)
                            .put("text-rotation-alignment", "map")
                            .put("text-pitch-alignment", "viewport")
                            .put("text-allow-overlap", false)
                    )
                    .put(
                        "paint",
                        JSONObject()
                            .put("text-color", p.streetText)
                            .put("text-halo-color", p.textHalo)
                            .put("text-halo-width", 1.6)
                    )
            )
            .put(
                JSONObject()
                    .put("id", "sb-poi-labels")
                    .put("type", "symbol")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "pois")
                    .put("minzoom", 13)
                    .put(
                        "layout",
                        JSONObject()
                            .put("text-field", sbNameExpr)
                            .put("text-font", JSONArray().put(FONT_STACK))
                            .put("text-size", 10.5)
                            .put("text-max-width", 9)
                    )
                    .put(
                        "paint",
                        JSONObject()
                            .put("text-color", p.poiDefault)
                            .put("text-halo-color", p.textHalo)
                            .put("text-halo-width", 1.6)
                    )
            )
            .put(
                JSONObject()
                    .put("id", "sb-place-neighbourhood")
                    .put("type", "symbol")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "place_labels")
                    .put("minzoom", 12)
                    .put("filter", fieldIn("kind", "suburb", "quarter", "neighbourhood"))
                    .put(
                        "layout",
                        JSONObject()
                            .put("text-field", sbNameExpr)
                            .put("text-font", JSONArray().put(FONT_STACK))
                            .put("text-size", 11.5)
                            .put("text-max-width", 8)
                    )
                    .put(
                        "paint",
                        JSONObject()
                            .put("text-color", p.neighbourhoodText)
                            .put("text-halo-color", p.textHalo)
                            .put("text-halo-width", 1.5)
                    )
            )
            .put(
                JSONObject()
                    .put("id", "sb-place-village")
                    .put("type", "symbol")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "place_labels")
                    .put("minzoom", 10)
                    .put("filter", fieldIn("kind", "village", "hamlet"))
                    .put(
                        "layout",
                        JSONObject()
                            .put("text-field", sbNameExpr)
                            .put("text-font", JSONArray().put(FONT_STACK))
                            .put("text-size", 12.0)
                            .put("text-max-width", 8)
                    )
                    .put(
                        "paint",
                        JSONObject()
                            .put("text-color", p.villageText)
                            .put("text-halo-color", p.textHalo)
                            .put("text-halo-width", 1.6)
                    )
            )
            .put(
                JSONObject()
                    .put("id", "sb-place-city")
                    .put("type", "symbol")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "place_labels")
                    .put("minzoom", 6)
                    .put("filter", fieldIn("kind", "city", "town"))
                    .put(
                        "layout",
                        JSONObject()
                            .put("text-field", sbNameExpr)
                            .put("text-font", JSONArray().put(FONT_STACK))
                            .put(
                                "text-size",
                                JSONArray()
                                    .put("match")
                                    .put(JSONArray().put("get").put("kind"))
                                    .put("city").put(15.0)
                                    .put(13.0)
                            )
                            .put("text-max-width", 9)
                    )
                    .put(
                        "paint",
                        JSONObject()
                            .put("text-color", p.cityText)
                            .put("text-halo-color", p.textHalo)
                            .put("text-halo-width", 2.0)
                    )
            )
    }

    private fun sbRoadLayer(
        id: String,
        filter: JSONArray,
        color: String,
        widthExpr: Any,
        minZoom: Int
    ): JSONObject {
        return JSONObject()
            .put("id", id)
            .put("type", "line")
            .put("source", SOURCE_ID)
            .put("source-layer", "streets")
            .put("minzoom", minZoom)
            .put("filter", filter)
            .put(
                "layout",
                JSONObject()
                    .put("line-cap", "round")
                    .put("line-join", "round")
            )
            .put(
                "paint",
                JSONObject()
                    .put("line-color", color)
                    .put("line-width", widthExpr)
            )
    }

    private fun buildOpenMapTilesLayers(p: Palette): JSONArray {
        val omtNameExpr = JSONArray()
            .put("coalesce")
            .put(JSONArray().put("get").put("name:he"))
            .put(JSONArray().put("get").put("name"))
            .put(JSONArray().put("get").put("name:latin"))
            .put(JSONArray().put("get").put("name:en"))

        return JSONArray()
            .put(backgroundLayer(p))
            .put(
                JSONObject()
                    .put("id", "omt-landcover")
                    .put("type", "fill")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "landcover")
                    .put(
                        "paint",
                        JSONObject()
                            .put(
                                "fill-color",
                                JSONArray()
                                    .put("match")
                                    .put(JSONArray().put("get").put("class"))
                                    .put("wood").put(p.forest)
                                    .put("grass").put(p.park)
                                    .put(p.park)
                            )
                            .put("fill-opacity", 0.88)
                    )
            )
            .put(
                JSONObject()
                    .put("id", "omt-landuse")
                    .put("type", "fill")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "landuse")
                    .put(
                        "paint",
                        JSONObject()
                            .put(
                                "fill-color",
                                JSONArray()
                                    .put("match")
                                    .put(JSONArray().put("get").put("class"))
                                    .put("residential").put(p.residential)
                                    .put("park").put(p.park)
                                    .put("cemetery").put(p.park)
                                    .put(p.residential)
                            )
                            .put("fill-opacity", 0.75)
                    )
            )
            .put(
                JSONObject()
                    .put("id", "omt-park")
                    .put("type", "fill")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "park")
                    .put(
                        "paint",
                        JSONObject()
                            .put("fill-color", p.park)
                            .put("fill-opacity", 0.85)
                    )
            )
            .put(
                JSONObject()
                    .put("id", "omt-water")
                    .put("type", "fill")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "water")
                    .put("paint", JSONObject().put("fill-color", p.water))
            )
            .put(
                JSONObject()
                    .put("id", "omt-waterway")
                    .put("type", "line")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "waterway")
                    .put(
                        "layout",
                        JSONObject().put("line-cap", "round").put("line-join", "round")
                    )
                    .put(
                        "paint",
                        JSONObject()
                            .put("line-color", p.waterway)
                            .put("line-width", zoomWidth(9 to 0.9, 13 to 2.0, 16 to 3.5))
                    )
            )
            .put(
                JSONObject()
                    .put("id", "omt-buildings")
                    .put("type", "fill")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "building")
                    .put("minzoom", 13)
                    .put(
                        "paint",
                        JSONObject()
                            .put("fill-color", p.buildingFill)
                            .put("fill-outline-color", p.buildingOutline)
                            .put("fill-opacity", 0.88)
                    )
            )
            .put(
                JSONObject()
                    .put("id", "omt-railway")
                    .put("type", "line")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "transportation")
                    .put("filter", fieldEquals("class", "rail"))
                    .put(
                        "paint",
                        JSONObject()
                            .put("line-color", p.railway)
                            .put("line-width", zoomWidth(8 to 0.9, 13 to 1.8, 16 to 2.8))
                            .put("line-dasharray", JSONArray().put(3).put(2))
                    )
            )
            .put(
                JSONObject()
                    .put("id", "omt-transit")
                    .put("type", "line")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "transportation")
                    .put("filter", fieldEquals("class", "transit"))
                    .put(
                        "paint",
                        JSONObject()
                            .put("line-color", p.lightRail)
                            .put("line-width", zoomWidth(10 to 1.2, 13 to 2.0, 16 to 3.0))
                            .put("line-dasharray", JSONArray().put(3).put(2))
                    )
            )
            .put(
                JSONObject()
                    .put("id", "omt-paths")
                    .put("type", "line")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "transportation")
                    .put("minzoom", 13)
                    .put("filter", fieldIn("class", "path", "track"))
                    .put("layout", JSONObject().put("line-cap", "round").put("line-join", "round"))
                    .put(
                        "paint",
                        JSONObject()
                            .put("line-color", p.walkingPath)
                            .put("line-width", zoomWidth(13 to 1.1, 16 to 2.2))
                            .put("line-dasharray", JSONArray().put(2.0).put(1.8))
                    )
            )
            .put(
                omtRoadLayer(
                    id = "omt-service-roads",
                    filter = fieldEquals("class", "service"),
                    color = p.serviceRoad,
                    widthExpr = zoomWidth(13 to 1.2, 16 to 3.5),
                    minZoom = 13
                )
            )
            .put(
                omtRoadLayer(
                    id = "omt-minor-casing",
                    filter = fieldIn("class", "minor", "tertiary"),
                    color = p.minorCasing,
                    widthExpr = zoomWidth(11 to 1.4, 13 to 4.2, 16 to 10.5),
                    minZoom = 11
                )
            )
            .put(
                omtRoadLayer(
                    id = "omt-secondary-casing",
                    filter = fieldEquals("class", "secondary"),
                    color = p.majorCasing,
                    widthExpr = zoomWidth(9 to 1.6, 13 to 5.4, 16 to 12.5),
                    minZoom = 9
                )
            )
            .put(
                omtRoadLayer(
                    id = "omt-primary-casing",
                    filter = fieldEquals("class", "primary"),
                    color = p.primaryCasing,
                    widthExpr = zoomWidth(8 to 1.6, 13 to 6.0, 16 to 13.5),
                    minZoom = 8
                )
            )
            .put(
                omtRoadLayer(
                    id = "omt-highway-casing",
                    filter = fieldIn("class", "motorway", "trunk"),
                    color = p.highwayCasing,
                    widthExpr = zoomWidth(6 to 1.5, 10 to 3.2, 14 to 7.8, 16 to 15.5),
                    minZoom = 6
                )
            )
            .put(
                omtRoadLayer(
                    id = "omt-minor-fill",
                    filter = fieldIn("class", "minor", "tertiary"),
                    color = p.minorFill,
                    widthExpr = zoomWidth(11 to 0.8, 13 to 2.8, 16 to 8.5),
                    minZoom = 11
                )
            )
            .put(
                omtRoadLayer(
                    id = "omt-secondary-fill",
                    filter = fieldEquals("class", "secondary"),
                    color = p.majorFill,
                    widthExpr = zoomWidth(9 to 1.0, 13 to 3.8, 16 to 10.0),
                    minZoom = 9
                )
            )
            .put(
                omtRoadLayer(
                    id = "omt-primary-fill",
                    filter = fieldEquals("class", "primary"),
                    color = p.primaryFill,
                    widthExpr = zoomWidth(8 to 1.0, 13 to 4.4, 16 to 11.0),
                    minZoom = 8
                )
            )
            .put(
                omtRoadLayer(
                    id = "omt-highway-fill",
                    filter = fieldIn("class", "motorway", "trunk"),
                    color = p.highwayFill,
                    widthExpr = zoomWidth(6 to 0.9, 10 to 2.0, 14 to 5.8, 16 to 12.5),
                    minZoom = 6
                )
            )
            .put(
                JSONObject()
                    .put("id", "omt-highway-shields")
                    .put("type", "symbol")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "transportation_name")
                    .put("minzoom", 8)
                    .put("maxzoom", 15)
                    .put(
                        "filter",
                        JSONArray()
                            .put("all")
                            .put(fieldIn("class", "motorway", "trunk", "primary"))
                            .put(JSONArray().put("has").put("ref"))
                    )
                    .put(
                        "layout",
                        JSONObject()
                            .put("symbol-placement", "line")
                            .put("text-field", JSONArray().put("get").put("ref"))
                            .put("text-font", JSONArray().put(FONT_STACK))
                            .put("text-size", 10.5)
                            .put("symbol-spacing", 350)
                    )
                    .put(
                        "paint",
                        JSONObject()
                            .put("text-color", p.shieldText)
                            .put("text-halo-color", p.shieldHalo)
                            .put("text-halo-width", 3.0)
                    )
            )
            .put(
                JSONObject()
                    .put("id", "omt-water-labels")
                    .put("type", "symbol")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "water_name")
                    .put("minzoom", 8)
                    .put(
                        "layout",
                        JSONObject()
                            .put("text-field", omtNameExpr)
                            .put("text-font", JSONArray().put(FONT_STACK))
                            .put("text-size", 11.5)
                            .put("text-max-width", 8)
                    )
                    .put(
                        "paint",
                        JSONObject()
                            .put("text-color", p.waterText)
                            .put("text-halo-color", p.textHalo)
                            .put("text-halo-width", 1.6)
                    )
            )
            .put(
                JSONObject()
                    .put("id", "omt-street-labels")
                    .put("type", "symbol")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "transportation_name")
                    .put("minzoom", 13)
                    .put(
                        "layout",
                        JSONObject()
                            .put("symbol-placement", "line")
                            .put("text-field", omtNameExpr)
                            .put("text-font", JSONArray().put(FONT_STACK))
                            .put("text-size", zoomWidth(13 to 10.5, 16 to 13.0))
                            .put("text-max-width", 8)
                            .put("text-rotation-alignment", "map")
                            .put("text-pitch-alignment", "viewport")
                            .put("text-allow-overlap", false)
                    )
                    .put(
                        "paint",
                        JSONObject()
                            .put("text-color", p.streetText)
                            .put("text-halo-color", p.textHalo)
                            .put("text-halo-width", 1.6)
                    )
            )
            .put(
                JSONObject()
                    .put("id", "omt-poi-labels")
                    .put("type", "symbol")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "poi")
                    .put("minzoom", 13)
                    .put(
                        "layout",
                        JSONObject()
                            .put("text-field", omtNameExpr)
                            .put("text-font", JSONArray().put(FONT_STACK))
                            .put("text-size", 10.5)
                            .put("text-max-width", 9)
                    )
                    .put(
                        "paint",
                        JSONObject()
                            .put(
                                "text-color",
                                JSONArray()
                                    .put("match")
                                    .put(JSONArray().put("get").put("class"))
                                    .put("hospital").put(p.poiHospital)
                                    .put("college").put(p.poiUniversity)
                                    .put("university").put(p.poiUniversity)
                                    .put("school").put(p.poiUniversity)
                                    .put("shop").put(p.poiMall)
                                    .put("railway").put(p.stationText)
                                    .put("bus").put(p.stationText)
                                    .put("parking").put(p.poiParking)
                                    .put(p.poiDefault)
                            )
                            .put("text-halo-color", p.textHalo)
                            .put("text-halo-width", 1.6)
                    )
            )
            .put(
                JSONObject()
                    .put("id", "omt-place-neighbourhood")
                    .put("type", "symbol")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "place")
                    .put("minzoom", 12)
                    .put("filter", fieldIn("class", "suburb", "quarter", "neighbourhood"))
                    .put(
                        "layout",
                        JSONObject()
                            .put("text-field", omtNameExpr)
                            .put("text-font", JSONArray().put(FONT_STACK))
                            .put("text-size", 11.5)
                            .put("text-max-width", 8)
                    )
                    .put(
                        "paint",
                        JSONObject()
                            .put("text-color", p.neighbourhoodText)
                            .put("text-halo-color", p.textHalo)
                            .put("text-halo-width", 1.5)
                    )
            )
            .put(
                JSONObject()
                    .put("id", "omt-place-village")
                    .put("type", "symbol")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "place")
                    .put("minzoom", 10)
                    .put("filter", fieldIn("class", "village", "hamlet"))
                    .put(
                        "layout",
                        JSONObject()
                            .put("text-field", omtNameExpr)
                            .put("text-font", JSONArray().put(FONT_STACK))
                            .put("text-size", 12.0)
                            .put("text-max-width", 8)
                    )
                    .put(
                        "paint",
                        JSONObject()
                            .put("text-color", p.villageText)
                            .put("text-halo-color", p.textHalo)
                            .put("text-halo-width", 1.6)
                    )
            )
            .put(
                JSONObject()
                    .put("id", "omt-place-city")
                    .put("type", "symbol")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "place")
                    .put("minzoom", 6)
                    .put("filter", fieldIn("class", "city", "town"))
                    .put(
                        "layout",
                        JSONObject()
                            .put("text-field", omtNameExpr)
                            .put("text-font", JSONArray().put(FONT_STACK))
                            .put(
                                "text-size",
                                JSONArray()
                                    .put("match")
                                    .put(JSONArray().put("get").put("class"))
                                    .put("city").put(15.0)
                                    .put(13.0)
                            )
                            .put("text-max-width", 9)
                    )
                    .put(
                        "paint",
                        JSONObject()
                            .put("text-color", p.cityText)
                            .put("text-halo-color", p.textHalo)
                            .put("text-halo-width", 2.0)
                    )
            )
    }

    private fun buildProtomapsLayers(p: Palette): JSONArray {
        val pmNameExpr = JSONArray()
            .put("coalesce")
            .put(JSONArray().put("get").put("name:he"))
            .put(JSONArray().put("get").put("name"))
            .put(JSONArray().put("get").put("name:en"))

        return JSONArray()
            .put(backgroundLayer(p))
            .put(
                JSONObject()
                    .put("id", "pm-landuse")
                    .put("type", "fill")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "landuse")
                    .put(
                        "paint",
                        JSONObject()
                            .put(
                                "fill-color",
                                JSONArray()
                                    .put("match")
                                    .put(JSONArray().put("get").put("pmap:kind"))
                                    .put("forest").put(p.forest)
                                    .put("park").put(p.park)
                                    .put("nature_reserve").put(p.park)
                                    .put(p.residential)
                            )
                            .put("fill-opacity", 0.85)
                    )
            )
            .put(
                JSONObject()
                    .put("id", "pm-water")
                    .put("type", "fill")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "water")
                    .put("paint", JSONObject().put("fill-color", p.water))
            )
            .put(
                JSONObject()
                    .put("id", "pm-buildings")
                    .put("type", "fill")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "buildings")
                    .put("minzoom", 13)
                    .put(
                        "paint",
                        JSONObject()
                            .put("fill-color", p.buildingFill)
                            .put("fill-outline-color", p.buildingOutline)
                            .put("fill-opacity", 0.88)
                    )
            )
            .put(
                JSONObject()
                    .put("id", "pm-roads-minor-casing")
                    .put("type", "line")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "roads")
                    .put("minzoom", 11)
                    .put("filter", fieldIn("pmap:kind", "minor_road", "other"))
                    .put("layout", JSONObject().put("line-cap", "round").put("line-join", "round"))
                    .put("paint", JSONObject().put("line-color", p.minorCasing).put("line-width", zoomWidth(11 to 1.4, 13 to 4.2, 16 to 10.5)))
            )
            .put(
                JSONObject()
                    .put("id", "pm-roads-major-casing")
                    .put("type", "line")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "roads")
                    .put("minzoom", 9)
                    .put("filter", fieldEquals("pmap:kind", "major_road"))
                    .put("layout", JSONObject().put("line-cap", "round").put("line-join", "round"))
                    .put("paint", JSONObject().put("line-color", p.majorCasing).put("line-width", zoomWidth(9 to 1.6, 13 to 5.6, 16 to 13.0)))
            )
            .put(
                JSONObject()
                    .put("id", "pm-roads-highway-casing")
                    .put("type", "line")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "roads")
                    .put("minzoom", 6)
                    .put("filter", fieldEquals("pmap:kind", "highway"))
                    .put("layout", JSONObject().put("line-cap", "round").put("line-join", "round"))
                    .put("paint", JSONObject().put("line-color", p.highwayCasing).put("line-width", zoomWidth(6 to 1.5, 10 to 3.2, 14 to 7.8, 16 to 15.5)))
            )
            .put(
                JSONObject()
                    .put("id", "pm-roads-minor-fill")
                    .put("type", "line")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "roads")
                    .put("minzoom", 11)
                    .put("filter", fieldIn("pmap:kind", "minor_road", "other"))
                    .put("layout", JSONObject().put("line-cap", "round").put("line-join", "round"))
                    .put("paint", JSONObject().put("line-color", p.minorFill).put("line-width", zoomWidth(11 to 0.8, 13 to 2.8, 16 to 8.5)))
            )
            .put(
                JSONObject()
                    .put("id", "pm-roads-major-fill")
                    .put("type", "line")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "roads")
                    .put("minzoom", 9)
                    .put("filter", fieldEquals("pmap:kind", "major_road"))
                    .put("layout", JSONObject().put("line-cap", "round").put("line-join", "round"))
                    .put("paint", JSONObject().put("line-color", p.majorFill).put("line-width", zoomWidth(9 to 1.0, 13 to 4.0, 16 to 10.5)))
            )
            .put(
                JSONObject()
                    .put("id", "pm-roads-highway-fill")
                    .put("type", "line")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "roads")
                    .put("minzoom", 6)
                    .put("filter", fieldEquals("pmap:kind", "highway"))
                    .put("layout", JSONObject().put("line-cap", "round").put("line-join", "round"))
                    .put("paint", JSONObject().put("line-color", p.highwayFill).put("line-width", zoomWidth(6 to 0.9, 10 to 2.0, 14 to 5.8, 16 to 12.5)))
            )
            .put(
                JSONObject()
                    .put("id", "pm-street-labels")
                    .put("type", "symbol")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "roads")
                    .put("minzoom", 13)
                    .put(
                        "layout",
                        JSONObject()
                            .put("symbol-placement", "line")
                            .put("text-field", pmNameExpr)
                            .put("text-font", JSONArray().put(FONT_STACK))
                            .put("text-size", zoomWidth(13 to 10.5, 16 to 13.0))
                            .put("text-max-width", 8)
                    )
                    .put(
                        "paint",
                        JSONObject()
                            .put("text-color", p.streetText)
                            .put("text-halo-color", p.textHalo)
                            .put("text-halo-width", 1.5)
                    )
            )
            .put(
                JSONObject()
                    .put("id", "pm-place-labels")
                    .put("type", "symbol")
                    .put("source", SOURCE_ID)
                    .put("source-layer", "places")
                    .put("minzoom", 6)
                    .put(
                        "layout",
                        JSONObject()
                            .put("text-field", pmNameExpr)
                            .put("text-font", JSONArray().put(FONT_STACK))
                            .put("text-size", 13.0)
                            .put("text-max-width", 9)
                    )
                    .put(
                        "paint",
                        JSONObject()
                            .put("text-color", p.cityText)
                            .put("text-halo-color", p.textHalo)
                            .put("text-halo-width", 2.0)
                    )
            )
    }

    private fun omtRoadLayer(
        id: String,
        filter: JSONArray,
        color: String,
        widthExpr: Any,
        minZoom: Int
    ): JSONObject {
        return JSONObject()
            .put("id", id)
            .put("type", "line")
            .put("source", SOURCE_ID)
            .put("source-layer", "transportation")
            .put("minzoom", minZoom)
            .put("filter", filter)
            .put(
                "layout",
                JSONObject()
                    .put("line-cap", "round")
                    .put("line-join", "round")
            )
            .put(
                "paint",
                JSONObject()
                    .put("line-color", color)
                    .put("line-width", widthExpr)
            )
    }

    private fun backgroundLayer(p: Palette): JSONObject {
        return JSONObject()
            .put("id", "map-background")
            .put("type", "background")
            .put(
                "paint",
                JSONObject()
                    .put("background-color", p.background)
            )
    }

    private fun oceanLayer(p: Palette): JSONObject {
        return JSONObject()
            .put("id", "ocean-water")
            .put("type", "fill")
            .put("source", SOURCE_ID)
            .put("source-layer", "ocean")
            .put(
                "paint",
                JSONObject()
                    .put("fill-color", p.water)
            )
    }

    private fun inlandWaterLayer(p: Palette): JSONObject {
        return JSONObject()
            .put("id", "inland-water")
            .put("type", "fill")
            .put("source", SOURCE_ID)
            .put("source-layer", "water")
            .put(
                "paint",
                JSONObject()
                    .put("fill-color", p.water)
            )
    }

    private fun landuseLayer(p: Palette): JSONObject {
        val colorExpr = JSONArray()
            .put("match")
            .put(JSONArray().put("get").put("kind"))
            .put("forest")
            .put(p.forest)
            .put(p.park)

        return JSONObject()
            .put("id", "landuse-green")
            .put("type", "fill")
            .put("source", SOURCE_ID)
            .put("source-layer", "landuse")
            .put(
                "paint",
                JSONObject()
                    .put("fill-color", colorExpr)
                    .put("fill-opacity", 0.9)
            )
    }

    private fun waterwayLayer(p: Palette): JSONObject {
        val widthExpr = zoomWidth(
            9 to 0.9,
            13 to 2.0,
            16 to 3.5
        )

        return JSONObject()
            .put("id", "waterways")
            .put("type", "line")
            .put("source", SOURCE_ID)
            .put("source-layer", "waterway")
            .put(
                "layout",
                JSONObject()
                    .put("line-cap", "round")
                    .put("line-join", "round")
            )
            .put(
                "paint",
                JSONObject()
                    .put("line-color", p.waterway)
                    .put("line-width", widthExpr)
            )
    }

    private fun railwayLayer(p: Palette): JSONObject {
        val colorExpr = JSONArray()
            .put("match")
            .put(JSONArray().put("get").put("kind"))
            .put("light_rail")
            .put(p.lightRail)
            .put("tram")
            .put(p.lightRail)
            .put(p.railway)

        val widthExpr = zoomWidth(
            8 to 0.9,
            13 to 1.8,
            16 to 2.8
        )

        return JSONObject()
            .put("id", "railways")
            .put("type", "line")
            .put("source", SOURCE_ID)
            .put("source-layer", "railway")
            .put(
                "paint",
                JSONObject()
                    .put("line-color", colorExpr)
                    .put("line-width", widthExpr)
                    .put("line-dasharray", JSONArray().put(3).put(2))
                    .put("line-opacity", 0.85)
            )
    }

    private fun walkingPathsLayer(p: Palette): JSONObject {
        return JSONObject()
            .put("id", "walking-paths")
            .put("type", "line")
            .put("source", SOURCE_ID)
            .put("source-layer", "roads")
            .put("minzoom", 13)
            .put("filter", kindEquals("path"))
            .put(
                "layout",
                JSONObject()
                    .put("line-cap", "round")
                    .put("line-join", "round")
            )
            .put(
                "paint",
                JSONObject()
                    .put("line-color", p.walkingPath)
                    .put("line-width", zoomWidth(13 to 1.1, 16 to 2.2))
                    .put("line-dasharray", JSONArray().put(2.0).put(1.8))
                    .put("line-opacity", 0.9)
            )
    }

    private fun serviceRoadsLayer(p: Palette): JSONObject {
        return JSONObject()
            .put("id", "service-roads")
            .put("type", "line")
            .put("source", SOURCE_ID)
            .put("source-layer", "roads")
            .put("minzoom", 13)
            .put("filter", kindEquals("service_road"))
            .put(
                "layout",
                JSONObject()
                    .put("line-cap", "round")
                    .put("line-join", "round")
            )
            .put(
                "paint",
                JSONObject()
                    .put("line-color", p.serviceRoad)
                    .put("line-width", zoomWidth(13 to 1.2, 16 to 3.5))
            )
    }

    private fun minorRoadsCasingLayer(p: Palette): JSONObject {
        return roadLayer(
            id = "minor-roads-casing",
            kind = "minor_road",
            color = p.minorCasing,
            widthExpr = zoomWidth(11 to 1.4, 13 to 4.2, 16 to 10.5),
            minZoom = 11
        )
    }

    private fun minorRoadsFillLayer(p: Palette): JSONObject {
        return roadLayer(
            id = "minor-roads-fill",
            kind = "minor_road",
            color = p.minorFill,
            widthExpr = zoomWidth(11 to 0.8, 13 to 2.8, 16 to 8.5),
            minZoom = 11
        )
    }

    private fun majorRoadsCasingLayer(p: Palette): JSONObject {
        return roadLayer(
            id = "major-roads-casing",
            kind = "major_road",
            color = p.majorCasing,
            widthExpr = zoomWidth(9 to 1.6, 13 to 5.6, 16 to 13.0),
            minZoom = 9
        )
    }

    private fun majorRoadsFillLayer(p: Palette): JSONObject {
        return roadLayer(
            id = "major-roads-fill",
            kind = "major_road",
            color = p.majorFill,
            widthExpr = zoomWidth(9 to 1.0, 13 to 4.0, 16 to 10.5),
            minZoom = 9
        )
    }

    private fun highwaysCasingLayer(p: Palette): JSONObject {
        return roadLayer(
            id = "highways-casing",
            kind = "highway",
            color = p.highwayCasing,
            widthExpr = zoomWidth(6 to 1.5, 10 to 3.2, 14 to 7.8, 16 to 15.5),
            minZoom = 6
        )
    }

    private fun highwaysFillLayer(p: Palette): JSONObject {
        return roadLayer(
            id = "highways-fill",
            kind = "highway",
            color = p.highwayFill,
            widthExpr = zoomWidth(6 to 0.9, 10 to 2.0, 14 to 5.8, 16 to 12.5),
            minZoom = 6
        )
    }

    private fun roadLayer(
        id: String,
        kind: String,
        color: String,
        widthExpr: Any,
        minZoom: Int
    ): JSONObject {
        return JSONObject()
            .put("id", id)
            .put("type", "line")
            .put("source", SOURCE_ID)
            .put("source-layer", "roads")
            .put("minzoom", minZoom)
            .put("filter", kindEquals(kind))
            .put(
                "layout",
                JSONObject()
                    .put("line-cap", "round")
                    .put("line-join", "round")
            )
            .put(
                "paint",
                JSONObject()
                    .put("line-color", color)
                    .put("line-width", widthExpr)
            )
    }

    private fun highwayShieldsLayer(p: Palette): JSONObject {
        val filter = JSONArray()
            .put("all")
            .put(kindEquals("highway"))
            .put(JSONArray().put("has").put("ref"))

        return JSONObject()
            .put("id", "highway-shields")
            .put("type", "symbol")
            .put("source", SOURCE_ID)
            .put("source-layer", "roads")
            .put("minzoom", 8)
            .put("maxzoom", 15)
            .put("filter", filter)
            .put(
                "layout",
                JSONObject()
                    .put("symbol-placement", "line")
                    .put("text-field", JSONArray().put("get").put("ref"))
                    .put("text-font", JSONArray().put(FONT_STACK))
                    .put("text-size", 10.5)
                    .put("symbol-spacing", 350)
            )
            .put(
                "paint",
                JSONObject()
                    .put("text-color", p.shieldText)
                    .put("text-halo-color", p.shieldHalo)
                    .put("text-halo-width", 3.0)
            )
    }

    private fun waterLabelsLayer(p: Palette): JSONObject {
        return JSONObject()
            .put("id", "water-labels")
            .put("type", "symbol")
            .put("source", SOURCE_ID)
            .put("source-layer", "water")
            .put("minzoom", 8)
            .put("filter", JSONArray().put("has").put("name"))
            .put(
                "layout",
                JSONObject()
                    .put("text-field", JSONArray().put("get").put("name"))
                    .put("text-font", JSONArray().put(FONT_STACK))
                    .put("text-size", 11.5)
                    .put("text-max-width", 8)
                    .put("text-allow-overlap", false)
            )
            .put(
                "paint",
                JSONObject()
                    .put("text-color", p.waterText)
                    .put("text-halo-color", p.textHalo)
                    .put("text-halo-width", 1.6)
            )
    }

    private fun waterwayLabelsLayer(p: Palette): JSONObject {
        return JSONObject()
            .put("id", "waterway-labels")
            .put("type", "symbol")
            .put("source", SOURCE_ID)
            .put("source-layer", "waterway")
            .put("minzoom", 12)
            .put("filter", JSONArray().put("has").put("name"))
            .put(
                "layout",
                JSONObject()
                    .put("symbol-placement", "line")
                    .put("text-field", JSONArray().put("get").put("name"))
                    .put("text-font", JSONArray().put(FONT_STACK))
                    .put("text-size", 10.5)
                    .put("text-max-width", 8)
                    .put("text-allow-overlap", false)
            )
            .put(
                "paint",
                JSONObject()
                    .put("text-color", p.waterText)
                    .put("text-halo-color", p.textHalo)
                    .put("text-halo-width", 1.4)
            )
    }

    private fun landuseLabelsLayer(p: Palette): JSONObject {
        return JSONObject()
            .put("id", "landuse-labels")
            .put("type", "symbol")
            .put("source", SOURCE_ID)
            .put("source-layer", "landuse")
            .put("minzoom", 11)
            .put("filter", JSONArray().put("has").put("name"))
            .put(
                "layout",
                JSONObject()
                    .put("text-field", JSONArray().put("get").put("name"))
                    .put("text-font", JSONArray().put(FONT_STACK))
                    .put("text-size", 11.0)
                    .put("text-max-width", 9)
                    .put("text-allow-overlap", false)
            )
            .put(
                "paint",
                JSONObject()
                    .put("text-color", p.landuseText)
                    .put("text-halo-color", p.textHalo)
                    .put("text-halo-width", 1.6)
            )
    }

    private fun streetLabelsLayer(p: Palette): JSONObject {
        val nameExpression = JSONArray()
            .put("coalesce")
            .put(JSONArray().put("get").put("name"))
            .put(JSONArray().put("get").put("name:he"))
            .put(JSONArray().put("get").put("name:en"))

        return JSONObject()
            .put("id", "street-labels")
            .put("type", "symbol")
            .put("source", SOURCE_ID)
            .put("source-layer", "roads")
            .put("minzoom", 13)
            .put(
                "layout",
                JSONObject()
                    .put("symbol-placement", "line")
                    .put("text-field", nameExpression)
                    .put("text-font", JSONArray().put(FONT_STACK))
                    .put("text-size", zoomWidth(13 to 10.5, 16 to 13.0))
                    .put("text-max-width", 8)
                    .put("text-rotation-alignment", "map")
                    .put("text-pitch-alignment", "viewport")
                    .put("text-allow-overlap", false)
                    .put("text-ignore-placement", false)
            )
            .put(
                "paint",
                JSONObject()
                    .put("text-color", p.streetText)
                    .put("text-halo-color", p.textHalo)
                    .put("text-halo-width", 1.5)
            )
    }

    private fun airportLabelsLayer(p: Palette): JSONObject {
        return JSONObject()
            .put("id", "airport-labels")
            .put("type", "symbol")
            .put("source", SOURCE_ID)
            .put("source-layer", "places")
            .put("minzoom", 10)
            .put("filter", kindEquals("airport"))
            .put(
                "layout",
                JSONObject()
                    .put("text-field", JSONArray().put("get").put("name"))
                    .put("text-font", JSONArray().put(FONT_STACK))
                    .put("text-size", 11.5)
                    .put("text-max-width", 9)
                    .put("text-allow-overlap", false)
            )
            .put(
                "paint",
                JSONObject()
                    .put("text-color", p.airportText)
                    .put("text-halo-color", p.textHalo)
                    .put("text-halo-width", 1.8)
            )
    }

    private fun stationLabelsLayer(p: Palette): JSONObject {
        val filter = JSONArray()
            .put("any")
            .put(kindEquals("train_station"))
            .put(kindEquals("bus_station"))

        return JSONObject()
            .put("id", "station-labels")
            .put("type", "symbol")
            .put("source", SOURCE_ID)
            .put("source-layer", "places")
            .put("minzoom", 11)
            .put("filter", filter)
            .put(
                "layout",
                JSONObject()
                    .put("text-field", JSONArray().put("get").put("name"))
                    .put("text-font", JSONArray().put(FONT_STACK))
                    .put("text-size", 11.0)
                    .put("text-max-width", 9)
                    .put("text-allow-overlap", false)
            )
            .put(
                "paint",
                JSONObject()
                    .put("text-color", p.stationText)
                    .put("text-halo-color", p.textHalo)
                    .put("text-halo-width", 1.8)
            )
    }

    private fun tramStopLabelsLayer(p: Palette): JSONObject {
        return JSONObject()
            .put("id", "tram-stop-labels")
            .put("type", "symbol")
            .put("source", SOURCE_ID)
            .put("source-layer", "places")
            .put("minzoom", 13)
            .put("filter", kindEquals("tram_stop"))
            .put(
                "layout",
                JSONObject()
                    .put("text-field", JSONArray().put("get").put("name"))
                    .put("text-font", JSONArray().put(FONT_STACK))
                    .put("text-size", 10.5)
                    .put("text-max-width", 9)
                    .put("text-allow-overlap", false)
            )
            .put(
                "paint",
                JSONObject()
                    .put("text-color", p.tramText)
                    .put("text-halo-color", p.textHalo)
                    .put("text-halo-width", 1.6)
            )
    }

    private fun poiLabelsLayer(p: Palette): JSONObject {
        val filter = JSONArray()
            .put("any")
            .put(kindEquals("hospital"))
            .put(kindEquals("university"))
            .put(kindEquals("mall"))
            .put(kindEquals("parking"))
            .put(kindEquals("poi"))

        val colorExpr = JSONArray()
            .put("match")
            .put(JSONArray().put("get").put("kind"))
            .put("hospital").put(p.poiHospital)
            .put("university").put(p.poiUniversity)
            .put("mall").put(p.poiMall)
            .put("parking").put(p.poiParking)
            .put(p.poiDefault)

        return JSONObject()
            .put("id", "poi-labels")
            .put("type", "symbol")
            .put("source", SOURCE_ID)
            .put("source-layer", "places")
            .put("minzoom", 12)
            .put("filter", filter)
            .put(
                "layout",
                JSONObject()
                    .put("text-field", JSONArray().put("get").put("name"))
                    .put("text-font", JSONArray().put(FONT_STACK))
                    .put("text-size", 10.5)
                    .put("text-max-width", 9)
                    .put("text-allow-overlap", false)
            )
            .put(
                "paint",
                JSONObject()
                    .put("text-color", colorExpr)
                    .put("text-halo-color", p.textHalo)
                    .put("text-halo-width", 1.6)
            )
    }

    private fun neighbourhoodLabelsLayer(p: Palette): JSONObject {
        return JSONObject()
            .put("id", "neighbourhood-labels")
            .put("type", "symbol")
            .put("source", SOURCE_ID)
            .put("source-layer", "places")
            .put("minzoom", 12)
            .put("filter", kindEquals("neighbourhood"))
            .put(
                "layout",
                JSONObject()
                    .put("text-field", JSONArray().put("get").put("name"))
                    .put("text-font", JSONArray().put(FONT_STACK))
                    .put("text-size", 11.5)
                    .put("text-max-width", 8)
            )
            .put(
                "paint",
                JSONObject()
                    .put("text-color", p.neighbourhoodText)
                    .put("text-halo-color", p.textHalo)
                    .put("text-halo-width", 1.5)
            )
    }

    private fun villageLabelsLayer(p: Palette): JSONObject {
        return JSONObject()
            .put("id", "village-labels")
            .put("type", "symbol")
            .put("source", SOURCE_ID)
            .put("source-layer", "places")
            .put("minzoom", 10)
            .put("filter", kindEquals("village"))
            .put(
                "layout",
                JSONObject()
                    .put("text-field", JSONArray().put("get").put("name"))
                    .put("text-font", JSONArray().put(FONT_STACK))
                    .put("text-size", 12.0)
                    .put("text-max-width", 8)
            )
            .put(
                "paint",
                JSONObject()
                    .put("text-color", p.villageText)
                    .put("text-halo-color", p.textHalo)
                    .put("text-halo-width", 1.6)
            )
    }

    private fun cityLabelsLayer(p: Palette): JSONObject {
        val filter = JSONArray()
            .put("any")
            .put(kindEquals("city"))
            .put(kindEquals("town"))

        val sizeExpr = JSONArray()
            .put("match")
            .put(JSONArray().put("get").put("kind"))
            .put("city")
            .put(15.0)
            .put(13.0)

        return JSONObject()
            .put("id", "city-labels")
            .put("type", "symbol")
            .put("source", SOURCE_ID)
            .put("source-layer", "places")
            .put("minzoom", 6)
            .put("filter", filter)
            .put(
                "layout",
                JSONObject()
                    .put("text-field", JSONArray().put("get").put("name"))
                    .put("text-font", JSONArray().put(FONT_STACK))
                    .put("text-size", sizeExpr)
                    .put("text-max-width", 9)
            )
            .put(
                "paint",
                JSONObject()
                    .put("text-color", p.cityText)
                    .put("text-halo-color", p.textHalo)
                    .put("text-halo-width", 2.0)
            )
    }

    private fun kindEquals(kind: String): JSONArray = fieldEquals("kind", kind)

    private fun fieldEquals(field: String, value: String): JSONArray {
        return JSONArray()
            .put("==")
            .put(JSONArray().put("get").put(field))
            .put(value)
    }

    private fun fieldIn(field: String, vararg values: String): JSONArray {
        val valueList = JSONArray()
        for (v in values) {
            valueList.put(v)
        }
        return JSONArray()
            .put("match")
            .put(JSONArray().put("get").put(field))
            .put(valueList)
            .put(true)
            .put(false)
    }

    private fun zoomWidth(vararg stops: Pair<Int, Double>): JSONArray {
        val expr = JSONArray()
            .put("interpolate")
            .put(JSONArray().put("linear"))
            .put(JSONArray().put("zoom"))
        for ((zoom, width) in stops) {
            expr.put(zoom)
            expr.put(width)
        }
        return expr
    }
}
