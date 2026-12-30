package il.co.israeltransit.offline.maps

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import com.google.gson.JsonObject
import il.co.israeltransit.offline.R
import il.co.israeltransit.offline.database.TransitDatabase
import il.co.israeltransit.offline.database.TransitRepository
import org.json.JSONArray
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory.circleColor
import org.maplibre.android.style.layers.PropertyFactory.circleRadius
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeColor
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeWidth
import org.maplibre.android.style.layers.PropertyFactory.iconAllowOverlap
import org.maplibre.android.style.layers.PropertyFactory.iconIgnorePlacement
import org.maplibre.android.style.layers.PropertyFactory.iconImage
import org.maplibre.android.style.layers.PropertyFactory.iconSize
import org.maplibre.android.style.layers.PropertyFactory.textAllowOverlap
import org.maplibre.android.style.layers.PropertyFactory.textAnchor
import org.maplibre.android.style.layers.PropertyFactory.textColor
import org.maplibre.android.style.layers.PropertyFactory.textField
import org.maplibre.android.style.layers.PropertyFactory.textFont
import org.maplibre.android.style.layers.PropertyFactory.textHaloColor
import org.maplibre.android.style.layers.PropertyFactory.textHaloWidth
import org.maplibre.android.style.layers.PropertyFactory.textOffset
import org.maplibre.android.style.layers.PropertyFactory.textSize
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonOptions
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.Point
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

object TransitStopMapLayer {

    private const val SOURCE_ID = "transit-stops-source"
    private const val CLUSTER_LAYER_ID = "transit-stops-clusters"
    private const val CLUSTER_COUNT_LAYER_ID = "transit-stops-cluster-count"
    private const val STOP_LAYER_ID = "transit-stops-individual"
    private const val STOP_LABEL_LAYER_ID = "transit-stops-labels"
    private const val BUS_ICON_ID = "transit-bus-icon"
    private const val RAIL_ICON_ID = "transit-rail-icon"
    private const val LIGHT_RAIL_ICON_ID = "transit-light-rail-icon"
    private const val SAVED_ICON_ID = "transit-saved-icon"
    private const val FONT_STACK = "Noto Sans Regular"

    private const val MAX_CLUSTER_ZOOM = 14
    private const val CLUSTER_RADIUS = 45
    private const val MAX_STOPS_PER_VIEWPORT = 6000

    private const val LATITUDE_PADDING_FACTOR = 0.15
    private const val LONGITUDE_PADDING_FACTOR = 0.15

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val cameraListeners =
        WeakHashMap<MapLibreMap, MapLibreMap.OnCameraIdleListener>()

    private val requestSequences =
        WeakHashMap<MapLibreMap, AtomicLong>()

    private data class ViewBounds(
        val south: Double,
        val north: Double,
        val west: Double,
        val east: Double
    )

    fun install(
        context: Context,
        style: Style,
        map: MapLibreMap,
        onComplete: (Int) -> Unit = {},
        onError: (String) -> Unit = {}
    ) {
        val appContext = context.applicationContext

        try {
            if (!style.isFullyLoaded) {
                return
            }

            if (style.getImage(BUS_ICON_ID) == null) {
                style.addImage(BUS_ICON_ID, createBusStopBitmap(appContext))
            }
            if (style.getImage(RAIL_ICON_ID) == null) {
                style.addImage(RAIL_ICON_ID, createRailStopBitmap(appContext))
            }
            if (style.getImage(LIGHT_RAIL_ICON_ID) == null) {
                style.addImage(LIGHT_RAIL_ICON_ID, createLightRailStopBitmap(appContext))
            }
            if (style.getImage(SAVED_ICON_ID) == null) {
                style.addImage(SAVED_ICON_ID, createSavedStopBitmap(appContext))
            }

            if (style.getSource(SOURCE_ID) == null) {
                installLayers(appContext, style)
            }

            registerCameraListener(
                context = appContext,
                style = style,
                map = map,
                onError = onError
            )

            onComplete(0)

            refreshViewport(
                context = appContext,
                style = style,
                map = map,
                onError = onError
            )

            mainHandler.postDelayed({
                if (style.isFullyLoaded) {
                    refreshViewport(
                        context = appContext,
                        style = style,
                        map = map,
                        onError = onError
                    )
                }
            }, 400L)
        } catch (exception: Exception) {
            onError(exception.message ?: appContext.getString(R.string.map_stops_layer_install_failed))
        }
    }

    private fun createCircleBaseBitmap(
        context: Context,
        fillHex: String
    ): Triple<Bitmap, Canvas, Float> {
        val density = context.resources.displayMetrics.density
        val size = (24 * density).toInt().coerceAtLeast(44)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        val radius = size / 2f
        paint.color = Color.parseColor(fillHex)
        canvas.drawCircle(radius, radius, radius - 1.5f * density, paint)

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2f * density
        paint.color = Color.WHITE
        canvas.drawCircle(radius, radius, radius - 1.5f * density, paint)

        return Triple(bitmap, canvas, density)
    }

    private fun createBusStopBitmap(context: Context): Bitmap {
        val (bitmap, canvas, density) = createCircleBaseBitmap(context, "#1769AA")
        val size = bitmap.width
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        canvas.drawRoundRect(
            size * 0.28f, size * 0.24f, size * 0.72f, size * 0.72f,
            2.5f * density, 2.5f * density, paint
        )

        paint.color = Color.parseColor("#1769AA")
        canvas.drawRoundRect(
            size * 0.34f, size * 0.30f, size * 0.66f, size * 0.46f,
            1.2f * density, 1.2f * density, paint
        )

        paint.color = Color.WHITE
        canvas.drawCircle(size * 0.37f, size * 0.76f, 1.8f * density, paint)
        canvas.drawCircle(size * 0.63f, size * 0.76f, 1.8f * density, paint)

        return bitmap
    }

    private fun createRailStopBitmap(context: Context): Bitmap {
        val (bitmap, canvas, density) = createCircleBaseBitmap(context, "#01579B")
        val size = bitmap.width
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        // גוף קטר רכבת
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        canvas.drawRoundRect(
            size * 0.30f, size * 0.20f, size * 0.70f, size * 0.68f,
            3f * density, 3f * density, paint
        )

        // חלון קדמי
        paint.color = Color.parseColor("#01579B")
        canvas.drawRoundRect(
            size * 0.35f, size * 0.27f, size * 0.65f, size * 0.43f,
            1.2f * density, 1.2f * density, paint
        )

        // פנסים
        paint.color = Color.parseColor("#01579B")
        canvas.drawCircle(size * 0.38f, size * 0.57f, 1.5f * density, paint)
        canvas.drawCircle(size * 0.62f, size * 0.57f, 1.5f * density, paint)

        // פסי מסילה מתחת לקטר
        paint.color = Color.WHITE
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.6f * density
        paint.strokeCap = Paint.Cap.ROUND
        canvas.drawLine(size * 0.37f, size * 0.69f, size * 0.28f, size * 0.80f, paint)
        canvas.drawLine(size * 0.63f, size * 0.69f, size * 0.72f, size * 0.80f, paint)

        return bitmap
    }

    private fun createLightRailStopBitmap(context: Context): Bitmap {
        val (bitmap, canvas, density) = createCircleBaseBitmap(context, "#7E57C2")
        val size = bitmap.width
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        // פנטוגרף עליון של רק"ל
        paint.color = Color.WHITE
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.4f * density
        paint.strokeCap = Paint.Cap.ROUND
        canvas.drawLine(size * 0.40f, size * 0.17f, size * 0.60f, size * 0.17f, paint)
        canvas.drawLine(size * 0.50f, size * 0.17f, size * 0.50f, size * 0.25f, paint)

        // גוף הקרונית
        paint.style = Paint.Style.FILL
        canvas.drawRoundRect(
            size * 0.30f, size * 0.25f, size * 0.70f, size * 0.72f,
            3f * density, 3f * density, paint
        )

        // שמשה
        paint.color = Color.parseColor("#7E57C2")
        canvas.drawRoundRect(
            size * 0.35f, size * 0.31f, size * 0.65f, size * 0.49f,
            1.2f * density, 1.2f * density, paint
        )

        // גלגלים
        paint.color = Color.WHITE
        canvas.drawCircle(size * 0.39f, size * 0.77f, 1.7f * density, paint)
        canvas.drawCircle(size * 0.61f, size * 0.77f, 1.7f * density, paint)

        return bitmap
    }

    private fun createSavedStopBitmap(context: Context): Bitmap {
        val (bitmap, canvas, _) = createCircleBaseBitmap(context, "#D97706")
        val size = bitmap.width
        val cx = size / 2f
        val cy = size / 2f
        val outerR = size * 0.28f
        val innerR = size * 0.12f

        val path = Path()
        for (i in 0 until 10) {
            val angle = -PI / 2.0 + i * (PI / 5.0)
            val r = if (i % 2 == 0) outerR else innerR
            val x = cx + (r * cos(angle)).toFloat()
            val y = cy + (r * sin(angle)).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }
        canvas.drawPath(path, paint)

        return bitmap
    }

    private fun registerCameraListener(
        context: Context,
        style: Style,
        map: MapLibreMap,
        onError: (String) -> Unit
    ) {
        synchronized(cameraListeners) {
            if (cameraListeners.containsKey(map)) {
                return
            }

            val mapReference = WeakReference(map)
            val styleReference = WeakReference(style)
            val listener = object : MapLibreMap.OnCameraIdleListener {
                override fun onCameraIdle() {
                    val currentMap = mapReference.get() ?: return
                    val currentStyle = styleReference.get() ?: return
                    if (!currentStyle.isFullyLoaded) return
                    refreshViewport(
                        context = context,
                        style = currentStyle,
                        map = currentMap,
                        onError = onError
                    )
                }
            }

            cameraListeners[map] = listener
            map.addOnCameraIdleListener(listener)
        }
    }

    private fun getRequestSequence(map: MapLibreMap): AtomicLong {
        synchronized(requestSequences) {
            return requestSequences.getOrPut(map) { AtomicLong(0) }
        }
    }

    private fun refreshViewport(
        context: Context,
        style: Style,
        map: MapLibreMap,
        onError: (String) -> Unit
    ) {
        if (!style.isFullyLoaded) return

        val bounds = try {
            val visibleBounds = map.projection.visibleRegion.latLngBounds
            val target = map.cameraPosition.target

            if (visibleBounds.latitudeNorth == visibleBounds.latitudeSouth ||
                visibleBounds.latitudeNorth == 0.0
            ) {
                val lat = target?.latitude ?: 31.7683
                val lon = target?.longitude ?: 35.2137
                ViewBounds(
                    south = lat - 0.08,
                    north = lat + 0.08,
                    west = lon - 0.08,
                    east = lon + 0.08
                )
            } else {
                createPaddedBounds(
                    doubleArrayOf(
                        visibleBounds.latitudeNorth,
                        visibleBounds.longitudeEast,
                        visibleBounds.latitudeSouth,
                        visibleBounds.longitudeWest
                    )
                )
            }
        } catch (_: Exception) {
            val target = map.cameraPosition.target
            val lat = target?.latitude ?: 31.7683
            val lon = target?.longitude ?: 35.2137
            ViewBounds(lat - 0.08, lat + 0.08, lon - 0.08, lon + 0.08)
        }

        val sequence = getRequestSequence(map)
        val requestId = sequence.incrementAndGet()

        executor.execute {
            try {
                val features = loadStopFeatures(
                    context = context,
                    bounds = bounds,
                    sequence = sequence,
                    requestId = requestId
                ) ?: return@execute

                if (sequence.get() != requestId) return@execute

                val collection = FeatureCollection.fromFeatures(features.toTypedArray())

                mainHandler.post {
                    if (sequence.get() != requestId) return@post
                    if (!style.isFullyLoaded) return@post
                    try {
                        val source = style.getSource(SOURCE_ID) as? GeoJsonSource
                            ?: return@post
                        source.setGeoJson(collection)
                    } catch (exception: Exception) {
                        if (sequence.get() == requestId) {
                            onError(exception.message ?: context.getString(R.string.map_stops_layer_update_failed))
                        }
                    }
                }
            } catch (exception: Exception) {
                if (sequence.get() == requestId) {
                    mainHandler.post {
                        if (sequence.get() == requestId) {
                            onError(exception.message ?: context.getString(R.string.map_stops_layer_load_failed))
                        }
                    }
                }
            }
        }
    }

    private fun createPaddedBounds(coordinates: DoubleArray): ViewBounds {
        val north = coordinates[0]
        val east = coordinates[1]
        val south = coordinates[2]
        val west = coordinates[3]

        val latitudeSpan = abs(north - south).coerceAtLeast(0.02)
        val latitudePadding = latitudeSpan * LATITUDE_PADDING_FACTOR

        val paddedNorth = (maxOf(north, south) + latitudePadding).coerceAtMost(90.0)
        val paddedSouth = (minOf(north, south) - latitudePadding).coerceAtLeast(-90.0)

        val longitudeSpan = if (east >= west) east - west else east + 360.0 - west
        val effectiveSpan = longitudeSpan.coerceAtLeast(0.02)
        val padding = effectiveSpan * LONGITUDE_PADDING_FACTOR
        val paddedSpan = min(360.0, effectiveSpan + padding * 2.0)

        val center = west + effectiveSpan / 2.0
        val resultWest = center - paddedSpan / 2.0
        val resultEast = center + paddedSpan / 2.0

        return ViewBounds(
            south = paddedSouth,
            north = paddedNorth,
            west = resultWest,
            east = resultEast
        )
    }

    private fun loadSavedStopIds(context: Context): Set<String> {
        return try {
            val json = context.getSharedPreferences("saved_transit_stops", Context.MODE_PRIVATE)
                .getString("stops", "[]") ?: "[]"
            val array = JSONArray(json)
            HashSet<String>(array.length() * 2).apply {
                for (i in 0 until array.length()) {
                    val sId = array.optJSONObject(i)?.optString("stopId")
                    if (!sId.isNullOrBlank()) add(sId)
                }
            }
        } catch (_: Exception) {
            emptySet()
        }
    }

    private fun loadStopFeatures(
        context: Context,
        bounds: ViewBounds,
        sequence: AtomicLong,
        requestId: Long
    ): List<Feature>? {
        val databaseProvider = TransitDatabase(context)
        val database: SQLiteDatabase = databaseProvider.openReadOnly() ?: return emptyList()

        data class RawStopRow(
            val stopId: String,
            val stopCode: String,
            val stopName: String,
            val latitude: Double,
            val longitude: Double
        )

        val rows = ArrayList<RawStopRow>()
        val stopIds = ArrayList<String>()

        database.use { db ->
            val longitudeCondition = if (bounds.west <= bounds.east) {
                "stop_lon BETWEEN ? AND ?"
            } else {
                "(stop_lon >= ? OR stop_lon <= ?)"
            }

            val sql = """
                SELECT
                    stop_id,
                    COALESCE(NULLIF(stop_code, ''), stop_id) AS real_stop_code,
                    COALESCE(stop_name, '') AS stop_name,
                    stop_lat,
                    stop_lon
                FROM stops
                WHERE
                    stop_lat BETWEEN ? AND ?
                    AND $longitudeCondition
                    AND stop_lat IS NOT NULL
                    AND stop_lon IS NOT NULL
                LIMIT $MAX_STOPS_PER_VIEWPORT
            """.trimIndent()

            val arguments = arrayOf(
                bounds.south.toString(),
                bounds.north.toString(),
                bounds.west.toString(),
                bounds.east.toString()
            )

            db.rawQuery(sql, arguments).use { cursor ->
                val stopIdCol = cursor.getColumnIndexOrThrow("stop_id")
                val stopCodeCol = cursor.getColumnIndexOrThrow("real_stop_code")
                val stopNameCol = cursor.getColumnIndexOrThrow("stop_name")
                val latCol = cursor.getColumnIndexOrThrow("stop_lat")
                val lonCol = cursor.getColumnIndexOrThrow("stop_lon")

                while (cursor.moveToNext()) {
                    if (sequence.get() != requestId) return null

                    if (cursor.isNull(latCol) || cursor.isNull(lonCol)) continue

                    val latitude = cursor.getDouble(latCol)
                    val longitude = cursor.getDouble(lonCol)

                    if (!latitude.isFinite() || !longitude.isFinite()) continue
                    if (latitude == 0.0 && longitude == 0.0) continue
                    if (latitude !in -90.0..90.0 || longitude !in -180.0..180.0) continue

                    val stopId = cursor.getString(stopIdCol) ?: continue
                    val stopCode = cursor.getString(stopCodeCol) ?: stopId
                    val stopName = cursor.getString(stopNameCol) ?: ""

                    rows.add(RawStopRow(stopId, stopCode, stopName, latitude, longitude))
                    stopIds.add(stopId)
                }
            }
        }

        if (rows.isEmpty()) return emptyList()
        if (sequence.get() != requestId) return null

        val repository = TransitRepository(databaseProvider)
        val kindsMap = repository.getTransportKindsForStopIds(stopIds)
        val savedIds = loadSavedStopIds(context)

        val features = ArrayList<Feature>(rows.size)
        for (row in rows) {
            if (sequence.get() != requestId) return null
            val iconId = when {
                row.stopId in savedIds -> SAVED_ICON_ID
                kindsMap[row.stopId] == TransitRepository.StopTransportKind.RAIL -> RAIL_ICON_ID
                kindsMap[row.stopId] == TransitRepository.StopTransportKind.LIGHT_RAIL -> LIGHT_RAIL_ICON_ID
                else -> BUS_ICON_ID
            }
            val properties = JsonObject().apply {
                addProperty("stop_id", row.stopId)
                addProperty("stop_code", row.stopCode)
                addProperty("stop_name", row.stopName)
                addProperty("stop_icon", iconId)
            }
            features.add(
                Feature.fromGeometry(
                    Point.fromLngLat(row.longitude, row.latitude),
                    properties
                )
            )
        }

        return features
    }

    private fun installLayers(context: Context, style: Style) {
        check(style.getSource(SOURCE_ID) == null) {
            context.getString(R.string.map_stops_source_already_exists)
        }

        val options = GeoJsonOptions()
            .withCluster(true)
            .withClusterRadius(CLUSTER_RADIUS)
            .withClusterMaxZoom(MAX_CLUSTER_ZOOM)

        style.addSource(
            GeoJsonSource(
                SOURCE_ID,
                FeatureCollection.fromFeatures(emptyArray<Feature>()),
                options
            )
        )

        // שכבת אשכולות תחנות כשמרוחקים
        val clusterLayer = CircleLayer(
            CLUSTER_LAYER_ID,
            SOURCE_ID
        ).withFilter(
            Expression.has("point_count")
        ).withProperties(
            circleColor("#245B85"),
            circleRadius(18f),
            circleStrokeColor("#FFFFFF"),
            circleStrokeWidth(2.5f)
        )
        clusterLayer.setMinZoom(13.8f)
        style.addLayer(clusterLayer)

        val clusterCountLayer = SymbolLayer(
            CLUSTER_COUNT_LAYER_ID,
            SOURCE_ID
        ).withFilter(
            Expression.has("point_count")
        ).withProperties(
            textField(Expression.get("point_count_abbreviated")),
            textFont(arrayOf(FONT_STACK)),
            textSize(11f),
            textColor("#FFFFFF"),
            textHaloColor("#245B85"),
            textHaloWidth(0.5f)
        )
        clusterCountLayer.setMinZoom(13.8f)
        style.addLayer(clusterCountLayer)

        // שכבת אייקון תחנות בודדות (מופרדת מהטקסט כדי שהאייקון יוצג תמיד בכל מצב)
        val individualStopsLayer = SymbolLayer(
            STOP_LAYER_ID,
            SOURCE_ID
        ).withFilter(
            Expression.not(Expression.has("point_count"))
        ).withProperties(
            iconImage(Expression.get("stop_icon")),
            iconSize(0.95f),
            iconAllowOverlap(true),
            iconIgnorePlacement(true)
        )
        individualStopsLayer.setMinZoom(13.8f)
        style.addLayer(individualStopsLayer)

        // שכבת שמות התחנות (נפרדת ומוצגת בזום קרוב)
        val stopLabelsLayer = SymbolLayer(
            STOP_LABEL_LAYER_ID,
            SOURCE_ID
        ).withFilter(
            Expression.not(Expression.has("point_count"))
        ).withProperties(
            textField(Expression.get("stop_name")),
            textFont(arrayOf(FONT_STACK)),
            textSize(10.5f),
            textColor("#1A2B4C"),
            textHaloColor("#FFFFFF"),
            textHaloWidth(1.8f),
            textAnchor(Property.TEXT_ANCHOR_TOP),
            textOffset(arrayOf(0f, 1.15f)),
            textAllowOverlap(false)
        )
        stopLabelsLayer.setMinZoom(14.5f)
        style.addLayer(stopLabelsLayer)
    }
}
