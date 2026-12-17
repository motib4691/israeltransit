package il.co.israeltransit.offline.maps

import android.Manifest
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import il.co.israeltransit.offline.R
import il.co.israeltransit.offline.database.TransitDatabase
import il.co.israeltransit.offline.database.TransitRepository
import il.co.israeltransit.offline.ui.OperatorTheme
import il.co.israeltransit.offline.ui.RouteFromButton
import il.co.israeltransit.offline.ui.RouteToButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.PropertyFactory.circleColor
import org.maplibre.android.style.layers.PropertyFactory.circleRadius
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeColor
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeWidth
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.Point
import java.io.File
import java.util.Locale
import kotlin.math.abs

private const val STOP_LAYER_ID = "transit-stops-individual"
private const val PICKED_PIN_SOURCE_ID = "transit-picked-pin-source"
private const val PICKED_PIN_LAYER_ID = "transit-picked-pin-layer"
private const val ORIGIN_PIN_SOURCE_ID = "transit-origin-pin-source"
private const val ORIGIN_PIN_LAYER_ID = "transit-origin-pin-layer"

private data class SelectedTransitStop(
    val id: String,
    val name: String,
    val stopCode: String = id,
    val latitude: Double? = null,
    val longitude: Double? = null
)

private data class PickedMapLocation(
    val title: String,
    val subtitle: String,
    val latitude: Double,
    val longitude: Double
)

private data class QuickCityItem(
    val name: String,
    val lat: Double,
    val lon: Double
)

private val QUICK_CITIES = listOf(
    QuickCityItem("ירושלים", 31.7683, 35.2137),
    QuickCityItem("תל אביב - יפו", 32.0853, 34.7818),
    QuickCityItem("חיפה", 32.7940, 34.9896),
    QuickCityItem("ראשון לציון", 31.9730, 34.7925),
    QuickCityItem("פתח תקווה", 32.0840, 34.8878),
    QuickCityItem("אשדוד", 31.8044, 34.6553),
    QuickCityItem("נתניה", 32.3215, 34.8532),
    QuickCityItem("בני ברק", 32.0833, 34.8333),
    QuickCityItem("באר שבע", 31.2530, 34.7915),
    QuickCityItem("חולון", 32.0158, 34.7874),
    QuickCityItem("רמת גן", 32.0684, 34.8248),
    QuickCityItem("אשקלון", 31.6688, 34.5743),
    QuickCityItem("רחובות", 31.8928, 34.8113),
    QuickCityItem("בת ים", 32.0167, 34.7500),
    QuickCityItem("בית שמש", 31.7470, 34.9881),
    QuickCityItem("כפר סבא", 32.1750, 34.9069),
    QuickCityItem("הרצליה", 32.1663, 34.8432),
    QuickCityItem("חדרה", 32.4340, 34.9197),
    QuickCityItem("מודיעין-מכבים-רעות", 31.8903, 35.0104),
    QuickCityItem("רעננה", 32.1848, 34.8708),
    QuickCityItem("הוד השרון", 32.1500, 34.8833),
    QuickCityItem("רמת השרון", 32.1461, 34.8394),
    QuickCityItem("גבעתיים", 32.0722, 34.8125),
    QuickCityItem("ראש העין", 32.0956, 34.9566),
    QuickCityItem("לוד", 31.9514, 34.8953),
    QuickCityItem("רמלה", 31.9292, 34.8656),
    QuickCityItem("יבנה", 31.8781, 34.7398),
    QuickCityItem("נס ציונה", 31.9308, 34.7987),
    QuickCityItem("מודיעין עילית", 31.9328, 35.0442),
    QuickCityItem("ביתר עילית", 31.6978, 35.1158),
    QuickCityItem("אלעד", 32.0522, 34.9511),
    QuickCityItem("מעלה אדומים", 31.7753, 35.2981),
    QuickCityItem("נצרת", 32.6996, 35.3035),
    QuickCityItem("נוף הגליל", 32.7081, 35.3247),
    QuickCityItem("עפולה", 32.6075, 35.2897),
    QuickCityItem("טבריה", 32.7922, 35.5312),
    QuickCityItem("צפת", 32.9646, 35.4960),
    QuickCityItem("כרמיאל", 32.9136, 35.2961),
    QuickCityItem("עכו", 32.9278, 35.0839),
    QuickCityItem("נהריה", 33.0058, 35.0942),
    QuickCityItem("קריית שמונה", 33.2073, 35.5721),
    QuickCityItem("קריית גת", 31.6100, 34.7642),
    QuickCityItem("נתיבות", 31.4222, 34.5889),
    QuickCityItem("אופקים", 31.3144, 34.6203),
    QuickCityItem("שדרות", 31.5250, 34.5969),
    QuickCityItem("דימונה", 31.0694, 35.0333),
    QuickCityItem("ערד", 31.2589, 35.2128),
    QuickCityItem("אילת", 29.5577, 34.9519)
)

@Composable
private fun CompassNeedleIcon(
    bearingDegrees: Float,
    modifier: Modifier = Modifier
) {
    Canvas(
        modifier = modifier
            .size(26.dp)
            .graphicsLayer { rotationZ = -bearingDegrees }
    ) {
        val cx = size.width / 2f
        val cy = size.height / 2f
        val halfW = size.width * 0.19f
        val tipOffset = size.height * 0.42f

        val northPath = Path().apply {
            moveTo(cx, cy - tipOffset)
            lineTo(cx + halfW, cy)
            lineTo(cx - halfW, cy)
            close()
        }
        drawPath(path = northPath, color = Color(0xFFD32F2F))

        val southPath = Path().apply {
            moveTo(cx, cy + tipOffset)
            lineTo(cx + halfW, cy)
            lineTo(cx - halfW, cy)
            close()
        }
        drawPath(path = southPath, color = Color(0xFF455A64))
    }
}

@Composable
private fun MapHomeIconGraphic(
    tint: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(20.dp)) {
        val w = size.width
        val h = size.height
        val strokeWidth = (w * 0.10f).coerceAtLeast(2f)

        val roofPath = Path().apply {
            moveTo(w * 0.12f, h * 0.48f)
            lineTo(w * 0.50f, h * 0.14f)
            lineTo(w * 0.88f, h * 0.48f)
        }
        drawPath(
            path = roofPath,
            color = tint,
            style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )

        val bodyPath = Path().apply {
            moveTo(w * 0.24f, h * 0.44f)
            lineTo(w * 0.24f, h * 0.86f)
            lineTo(w * 0.43f, h * 0.86f)
            lineTo(w * 0.43f, h * 0.60f)
            lineTo(w * 0.57f, h * 0.60f)
            lineTo(w * 0.57f, h * 0.86f)
            lineTo(w * 0.76f, h * 0.86f)
            lineTo(w * 0.76f, h * 0.44f)
        }
        drawPath(
            path = bodyPath,
            color = tint,
            style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TransitMapScreen(
    pmtilesFile: File,
    modifier: Modifier = Modifier,
    initialLatitude: Double = 31.7683,
    initialLongitude: Double = 35.2137,
    initialZoom: Double = 12.0,
    onPlanRouteFrom: ((TransitRepository.TransitStop) -> Unit)? = null,
    onPlanRouteTo: ((TransitRepository.TransitStop) -> Unit)? = null,
    onPlanRouteWithEndpoints: ((TransitRepository.TransitStop, TransitRepository.TransitStop) -> Unit)? = null,
    onOpenStopDetails: ((TransitRepository.TransitStop) -> Unit)? = null,
    onBack: (() -> Unit)? = null,
    showSearchBar: Boolean = true,
    topBannerMessage: String? = null,
    onError: (String) -> Unit = {}
) {
    val context = LocalContext.current
    val applicationContext = context.applicationContext
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val searchFocusRequester = remember { FocusRequester() }
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    fun bidi(text: String): String = if (isRtl || text.isBlank()) text else "\u2068$text\u2069"

    val database = remember(applicationContext) {
        TransitDatabase(applicationContext)
    }
    val transitRepository = remember(database) {
        TransitRepository(database)
    }
    val stopDetailsRepository = remember(applicationContext) {
        TransitStopDetailsRepository(applicationContext)
    }
    val addressRepository = remember(applicationContext) {
        AddressSearchRepository(applicationContext)
    }
    val locationControl = remember(applicationContext) {
        TransitMyLocationControl(applicationContext)
    }

    val coroutineScope = rememberCoroutineScope()
    val hasTransitDb = remember { database.isDatabaseAvailable() }

    var activeMap by remember {
        mutableStateOf<MapLibreMap?>(null)
    }

    var mapBearing by remember {
        mutableFloatStateOf(0f)
    }

    var selectedStop by remember {
        mutableStateOf<SelectedTransitStop?>(null)
    }

    var showStopActions by remember {
        mutableStateOf(false)
    }

    var selectedLines by remember {
        mutableStateOf<List<TransitStopLine>>(emptyList())
    }

    var isLoadingLines by remember {
        mutableStateOf(false)
    }

    var linesError by remember {
        mutableStateOf<String?>(null)
    }

    var pickedLocation by remember {
        mutableStateOf<PickedMapLocation?>(null)
    }

    var pendingOrigin by remember {
        mutableStateOf<TransitRepository.TransitStop?>(null)
    }

    var isSuggestionsOpen by remember {
        mutableStateOf(false)
    }

    var searchQuery by remember {
        mutableStateOf("")
    }

    var addressResults by remember {
        mutableStateOf<List<AddressSearchRepository.AddressResult>>(emptyList())
    }

    var stopResults by remember {
        mutableStateOf<List<TransitRepository.TransitStop>>(emptyList())
    }

    var isSearching by remember {
        mutableStateOf(false)
    }

    var showCityJumpDialog by remember {
        mutableStateOf(false)
    }

    var cityDialogQuery by remember {
        mutableStateOf("")
    }

    var allJumpCities by remember {
        mutableStateOf(QUICK_CITIES)
    }

    var dbCitiesLoaded by remember {
        mutableStateOf(false)
    }

    val compactUniqueLineNumbers = remember(selectedLines) {
        selectedLines
            .map { it.lineNumber.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .sortedWith(
                compareBy<String>(
                    { it.filter(Char::isDigit).toIntOrNull() ?: Int.MAX_VALUE },
                    { it }
                )
            )
    }

    fun updateMapPin(
        sourceId: String,
        layerId: String,
        colorHex: String,
        latitude: Double?,
        longitude: Double?
    ) {
        val map = activeMap ?: return
        map.getStyle { style ->
            if (!style.isFullyLoaded) return@getStyle
            try {
                val collection = if (latitude != null && longitude != null) {
                    FeatureCollection.fromFeatures(
                        arrayOf(Feature.fromGeometry(Point.fromLngLat(longitude, latitude)))
                    )
                } else {
                    FeatureCollection.fromFeatures(emptyArray<Feature>())
                }

                val existing = style.getSource(sourceId) as? GeoJsonSource
                if (existing != null) {
                    existing.setGeoJson(collection)
                } else {
                    style.addSource(GeoJsonSource(sourceId, collection))
                }

                if (style.getLayer(layerId) == null) {
                    style.addLayer(
                        CircleLayer(layerId, sourceId).withProperties(
                            circleColor(colorHex),
                            circleRadius(9f),
                            circleStrokeColor("#FFFFFF"),
                            circleStrokeWidth(3f)
                        )
                    )
                }
            } catch (_: Exception) {
            }
        }
    }

    fun updatePickedPinOnMap(latitude: Double?, longitude: Double?) {
        updateMapPin(PICKED_PIN_SOURCE_ID, PICKED_PIN_LAYER_ID, "#D32F2F", latitude, longitude)
    }

    fun updateOriginPinOnMap(latitude: Double?, longitude: Double?) {
        updateMapPin(ORIGIN_PIN_SOURCE_ID, ORIGIN_PIN_LAYER_ID, "#2E7D32", latitude, longitude)
    }

    fun animateCameraTo(lat: Double, lon: Double, zoom: Double) {
        activeMap?.animateCamera(
            CameraUpdateFactory.newCameraPosition(
                CameraPosition.Builder()
                    .target(LatLng(lat, lon))
                    .zoom(zoom)
                    .build()
            ),
            900
        )
    }

    fun resetNorthBearing() {
        val map = activeMap ?: return
        val pos = map.cameraPosition
        map.animateCamera(
            CameraUpdateFactory.newCameraPosition(
                CameraPosition.Builder()
                    .target(pos.target)
                    .zoom(pos.zoom)
                    .tilt(pos.tilt)
                    .bearing(0.0)
                    .build()
            ),
            450
        )
    }

    fun handleRouteFromAction(stop: TransitRepository.TransitStop) {
        if (onPlanRouteWithEndpoints != null) {
            pendingOrigin = stop
            updateOriginPinOnMap(stop.latitude, stop.longitude)
            selectedStop = null
            showStopActions = false
            pickedLocation = null
            updatePickedPinOnMap(null, null)
            Toast.makeText(
                context,
                context.getString(R.string.map_origin_set_toast, bidi(stop.name)),
                Toast.LENGTH_SHORT
            ).show()
        } else {
            onPlanRouteFrom?.invoke(stop)
        }
    }

    fun handleRouteToAction(stop: TransitRepository.TransitStop) {
        val origin = pendingOrigin
        if (origin != null && onPlanRouteWithEndpoints != null) {
            pendingOrigin = null
            updateOriginPinOnMap(null, null)
            onPlanRouteWithEndpoints(origin, stop)
        } else {
            onPlanRouteTo?.invoke(stop)
        }
    }

    fun selectStopAndLoadLines(stop: SelectedTransitStop) {
        pickedLocation = null
        updatePickedPinOnMap(null, null)

        selectedStop = stop
        showStopActions = false
        selectedLines = emptyList()
        linesError = null
        isLoadingLines = true

        coroutineScope.launch {
            try {
                val lines = withContext(Dispatchers.IO) {
                    stopDetailsRepository.getLinesForStop(stop.id)
                }
                if (selectedStop?.id == stop.id) {
                    selectedLines = lines
                }
            } catch (exception: Exception) {
                if (selectedStop?.id == stop.id) {
                    linesError = exception.message ?: context.getString(R.string.map_cannot_load_stop_lines)
                }
            } finally {
                if (selectedStop?.id == stop.id) {
                    isLoadingLines = false
                }
            }
        }
    }

    BackHandler(enabled = showCityJumpDialog || isSuggestionsOpen) {
        if (showCityJumpDialog) {
            showCityJumpDialog = false
        } else if (isSuggestionsOpen) {
            isSuggestionsOpen = false
            focusManager.clearFocus()
            keyboardController?.hide()
        }
    }

    LaunchedEffect(showCityJumpDialog) {
        if (showCityJumpDialog && !dbCitiesLoaded) {
            val dbCities = withTimeoutOrNull(2500L) {
                withContext(Dispatchers.IO) {
                    addressRepository.getCitiesWithCoordinates(2000)
                }
            }
            if (!dbCities.isNullOrEmpty()) {
                val seenNorms = HashSet<String>(QUICK_CITIES.size + dbCities.size)
                for (qCity in QUICK_CITIES) {
                    val norm = OperatorTheme.normalizeHebrew(qCity.name)
                    seenNorms.add(norm)
                    if (norm == "תלאביביפו") seenNorms.add("תלאביב")
                }
                val merged = ArrayList<QuickCityItem>(QUICK_CITIES.size + dbCities.size)
                merged.addAll(QUICK_CITIES)
                for (dbCity in dbCities) {
                    val norm = OperatorTheme.normalizeHebrew(dbCity.title)
                    if (seenNorms.add(norm)) {
                        merged.add(QuickCityItem(dbCity.title, dbCity.latitude, dbCity.longitude))
                    }
                }
                allJumpCities = merged
                dbCitiesLoaded = true
            }
        }
    }

    LaunchedEffect(searchQuery) {
        val q = searchQuery.trim()
        if (q.isEmpty()) {
            addressResults = emptyList()
            stopResults = emptyList()
            isSearching = false
            isSuggestionsOpen = false
        } else {
            delay(180)
            isSearching = true
            val (addrs, stops) = withContext(Dispatchers.IO) {
                addressRepository.search(q, 20) to transitRepository.searchStops(q, 15)
            }
            addressResults = addrs
            stopResults = stops
            isSearching = false
        }
    }

    fun moveToLocation() {
        val map = activeMap
        if (map == null) {
            Toast.makeText(context, context.getString(R.string.map_still_loading_toast), Toast.LENGTH_SHORT).show()
            return
        }

        coroutineScope.launch {
            locationControl.moveToCurrentLocation(map)
                .onFailure { exception ->
                    Toast.makeText(
                        context,
                        exception.message ?: context.getString(R.string.map_cannot_get_device_location),
                        Toast.LENGTH_LONG
                    ).show()
                }
        }
    }

    val locationPermissionLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { permissions ->
            val granted =
                permissions[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                    permissions[Manifest.permission.ACCESS_COARSE_LOCATION] == true

            if (granted) {
                moveToLocation()
            } else {
                Toast.makeText(
                    context,
                    context.getString(R.string.map_location_permission_denied_toast),
                    Toast.LENGTH_LONG
                ).show()
            }
        }

    val mapReadyCallback = remember(
        context,
        pmtilesFile.absolutePath,
        onError
    ) {
        { map: MapLibreMap ->
            activeMap = map
            mapBearing = map.cameraPosition.bearing.toFloat()

            map.addOnCameraMoveListener {
                mapBearing = map.cameraPosition.bearing.toFloat()
            }

            map.getStyle { style ->
                val clickListener =
                    MapLibreMap.OnMapClickListener { coordinate ->
                        if (isSuggestionsOpen) {
                            isSuggestionsOpen = false
                            focusManager.clearFocus()
                            keyboardController?.hide()
                            return@OnMapClickListener true
                        }
                        focusManager.clearFocus()
                        keyboardController?.hide()

                        val screenPoint = map.projection.toScreenLocation(coordinate)

                        if (
                            TransitMapClusterController.handleClusterTap(
                                map = map,
                                style = style,
                                screenPoint = screenPoint
                            )
                        ) {
                            return@OnMapClickListener true
                        }

                        val features = map.queryRenderedFeatures(
                            screenPoint,
                            STOP_LAYER_ID
                        )

                        val feature = features.firstOrNull()

                        if (feature == null) {
                            selectedStop = null
                            showStopActions = false
                            selectedLines = emptyList()
                            linesError = null
                            isLoadingLines = false
                            pickedLocation = null
                            updatePickedPinOnMap(null, null)
                            false
                        } else {
                            val properties = feature.properties()

                            val stopId = properties
                                ?.get("stop_id")
                                ?.takeIf { !it.isJsonNull }
                                ?.asString ?: ""

                            val stopCode = properties
                                ?.get("stop_code")
                                ?.takeIf { !it.isJsonNull }
                                ?.asString ?: stopId

                            val stopName = properties
                                ?.get("stop_name")
                                ?.takeIf { !it.isJsonNull }
                                ?.asString
                                ?.takeIf { it.isNotBlank() }
                                ?: context.getString(R.string.map_unnamed_stop)

                            val geometry = feature.geometry() as? Point

                            if (stopId.isNotBlank()) {
                                selectStopAndLoadLines(
                                    SelectedTransitStop(
                                        id = stopId,
                                        name = stopName,
                                        stopCode = stopCode,
                                        latitude = geometry?.latitude(),
                                        longitude = geometry?.longitude()
                                    )
                                )
                                true
                            } else {
                                false
                            }
                        }
                    }

                val longClickListener =
                    MapLibreMap.OnMapLongClickListener { coordinate ->
                        isSuggestionsOpen = false
                        focusManager.clearFocus()
                        keyboardController?.hide()
                        selectedStop = null
                        showStopActions = false
                        selectedLines = emptyList()
                        linesError = null
                        isLoadingLines = false

                        val lat = coordinate.latitude
                        val lon = coordinate.longitude
                        val coordsLabel = String.format(
                            Locale.US,
                            "%.5f, %.5f",
                            lat,
                            lon
                        )

                        val currentPendingOrigin = pendingOrigin
                        if (currentPendingOrigin != null && onPlanRouteWithEndpoints != null) {
                            // הלחיצה הבאה אחרי בחירת המוצא מוגדרת אוטומטית כיעד ומעבירה לחישוב המסלול
                            coroutineScope.launch {
                                val nearestLabel = withContext(Dispatchers.IO) {
                                    addressRepository.findNearestPlaceLabel(lat, lon)
                                }
                                val destName = nearestLabel?.takeIf { it.isNotBlank() }
                                    ?: context.getString(R.string.map_destination_coords_label, coordsLabel)
                                val destStop = TransitRepository.TransitStop(
                                    stopId = "coord:$lat,$lon",
                                    name = destName,
                                    latitude = lat,
                                    longitude = lon,
                                    stopCode = ""
                                )
                                pendingOrigin = null
                                updateOriginPinOnMap(null, null)
                                onPlanRouteWithEndpoints(currentPendingOrigin, destStop)
                            }
                            return@OnMapLongClickListener true
                        }

                        updatePickedPinOnMap(lat, lon)
                        pickedLocation = PickedMapLocation(
                            title = context.getString(R.string.map_picked_point_title),
                            subtitle = coordsLabel,
                            latitude = lat,
                            longitude = lon
                        )

                        coroutineScope.launch {
                            val nearestLabel = withContext(Dispatchers.IO) {
                                addressRepository.findNearestPlaceLabel(lat, lon)
                            }
                            if (
                                pickedLocation?.latitude == lat &&
                                pickedLocation?.longitude == lon &&
                                !nearestLabel.isNullOrBlank()
                            ) {
                                pickedLocation = pickedLocation?.copy(
                                    title = nearestLabel
                                )
                            }
                        }
                        true
                    }

                map.addOnMapClickListener(clickListener)
                map.addOnMapLongClickListener(longClickListener)

                TransitStopMapLayer.install(
                    context = applicationContext,
                    style = style,
                    map = map,
                    onComplete = {},
                    onError = onError
                )
            }
        }
    }

    if (showCityJumpDialog) {
        val filteredCities = remember(allJumpCities, cityDialogQuery) {
            val q = cityDialogQuery.trim()
            if (q.isEmpty()) {
                allJumpCities
            } else {
                val normQ = OperatorTheme.normalizeHebrew(q)
                allJumpCities.filter {
                    it.name.contains(q, ignoreCase = true) ||
                        OperatorTheme.normalizeHebrew(it.name).contains(normQ)
                }
            }
        }

        AlertDialog(
            onDismissRequest = { showCityJumpDialog = false },
            title = {
                Text(
                    text = stringResource(R.string.map_jump_to_city_title),
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
            },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = cityDialogQuery,
                        onValueChange = { cityDialogQuery = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text(stringResource(R.string.map_search_city_placeholder)) },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        trailingIcon = {
                            if (cityDialogQuery.isNotEmpty()) {
                                IconButton(onClick = { cityDialogQuery = "" }) {
                                    Text("✕")
                                }
                            }
                        }
                    )

                    if (filteredCities.isEmpty()) {
                        Text(
                            text = stringResource(R.string.map_no_matching_cities),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(8.dp)
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 300.dp)
                        ) {
                            items(filteredCities) { city ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            showCityJumpDialog = false
                                            cityDialogQuery = ""
                                            animateCameraTo(city.lat, city.lon, 13.5)
                                        }
                                        .padding(vertical = 10.dp, horizontal = 6.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "🏙️ ${city.name}",
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Medium,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Text(
                                        text = stringResource(R.string.ui_f25f78),
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                                HorizontalDivider(
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showCityJumpDialog = false }) {
                    Text(stringResource(R.string.ui_39d88b))
                }
            }
        )
    }

    Box(
        modifier = modifier.fillMaxSize()
    ) {
        OfflineMapView(
            pmtilesFile = pmtilesFile,
            modifier = Modifier.fillMaxSize(),
            initialLatitude = initialLatitude,
            initialLongitude = initialLongitude,
            initialZoom = initialZoom,
            onMapReady = mapReadyCallback,
            onMapError = onError
        )

        // פקדי מצפן, זום ומיקום צפים בצד המסך (מתחת לשכבת הצעות החיפוש כדי שלא יסתירו תוצאות)
        Column(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(end = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            AnimatedVisibility(visible = abs(mapBearing) > 1.5f) {
                FilledTonalIconButton(
                    onClick = { resetNorthBearing() },
                    enabled = activeMap != null,
                    modifier = Modifier.size(48.dp),
                    shape = CircleShape
                ) {
                    CompassNeedleIcon(bearingDegrees = mapBearing)
                }
            }

            TransitMapControls(map = activeMap)

            FilledTonalIconButton(
                onClick = {
                    if (!locationControl.hasLocationProvider()) {
                        Toast.makeText(
                            context,
                            context.getString(R.string.map_location_services_unavailable_toast),
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        val fineGranted = ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.ACCESS_FINE_LOCATION
                        ) == PackageManager.PERMISSION_GRANTED

                        val coarseGranted = ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.ACCESS_COARSE_LOCATION
                        ) == PackageManager.PERMISSION_GRANTED

                        if (fineGranted || coarseGranted) {
                            moveToLocation()
                        } else {
                            locationPermissionLauncher.launch(
                                arrayOf(
                                    Manifest.permission.ACCESS_FINE_LOCATION,
                                    Manifest.permission.ACCESS_COARSE_LOCATION
                                )
                            )
                        }
                    }
                },
                modifier = Modifier.size(48.dp),
                shape = CircleShape
            ) {
                Text("📍", fontSize = 20.sp)
            }
        }

        // שורת חיפוש ישירה, כפתור מעבר לעיר וכפתור בית בראש המפה
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .padding(horizontal = 12.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (showSearchBar) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Surface(
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(28.dp),
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                        shadowElevation = 6.dp,
                        border = BorderStroke(
                            1.dp,
                            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                        )
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "🔍",
                                fontSize = 15.sp
                            )

                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable {
                                        searchFocusRequester.requestFocus()
                                        keyboardController?.show()
                                        if (searchQuery.isNotBlank()) {
                                            isSuggestionsOpen = true
                                        }
                                    }
                                    .padding(vertical = 8.dp),
                                contentAlignment = Alignment.CenterStart
                            ) {
                                if (searchQuery.isEmpty()) {
                                    Text(
                                        text = stringResource(R.string.map_search_bar_placeholder),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        fontSize = 14.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                BasicTextField(
                                    value = searchQuery,
                                    onValueChange = { newValue ->
                                        searchQuery = newValue
                                        isSuggestionsOpen = newValue.isNotBlank()
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .focusRequester(searchFocusRequester)
                                        .onFocusChanged { focusState ->
                                            if (focusState.isFocused && searchQuery.isNotBlank()) {
                                                isSuggestionsOpen = true
                                            }
                                        },
                                    singleLine = true,
                                    textStyle = TextStyle(
                                        fontSize = 14.sp,
                                        color = MaterialTheme.colorScheme.onSurface
                                    ),
                                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                    keyboardActions = KeyboardActions(
                                        onSearch = {
                                            keyboardController?.hide()
                                        }
                                    )
                                )
                            }

                            if (searchQuery.isNotEmpty()) {
                                IconButton(
                                    onClick = {
                                        searchQuery = ""
                                        addressResults = emptyList()
                                        stopResults = emptyList()
                                        isSuggestionsOpen = false
                                        focusManager.clearFocus()
                                        keyboardController?.hide()
                                    },
                                    modifier = Modifier.size(30.dp)
                                ) {
                                    Text("✕", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }

                            Surface(
                                shape = RoundedCornerShape(20.dp),
                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                                border = BorderStroke(
                                    1.dp,
                                    MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)
                                ),
                                modifier = Modifier.clickable {
                                    isSuggestionsOpen = false
                                    focusManager.clearFocus()
                                    keyboardController?.hide()
                                    cityDialogQuery = ""
                                    showCityJumpDialog = true
                                }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text("🏙️", fontSize = 14.sp)
                                    Text(
                                        text = stringResource(R.string.map_cities_btn),
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.primary,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                        }
                    }

                    if (onBack != null) {
                        Surface(
                            onClick = onBack,
                            modifier = Modifier.size(42.dp),
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                            shadowElevation = 6.dp,
                            border = BorderStroke(
                                1.dp,
                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                            )
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                MapHomeIconGraphic(tint = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            } else if (onBack != null) {
                FilledTonalButton(
                    onClick = onBack,
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.align(Alignment.Start)
                ) {
                    Text(stringResource(R.string.ui_b95e2a))
                }
            }

            // באנר מצב בחירת יעד כשמוצא כבר נבחר על המפה
            if (!isSuggestionsOpen && pendingOrigin != null) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.96f),
                    shadowElevation = 4.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.map_pending_origin_label, bidi(pendingOrigin!!.name)),
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = stringResource(R.string.ui_07e02e),
                                fontSize = 11.5.sp,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (onPlanRouteFrom != null) {
                                TextButton(
                                    onClick = {
                                        val orig = pendingOrigin
                                        pendingOrigin = null
                                        updateOriginPinOnMap(null, null)
                                        if (orig != null) onPlanRouteFrom(orig)
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp)
                                ) {
                                    Text(stringResource(R.string.ui_a13723), fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                            IconButton(
                                onClick = {
                                    pendingOrigin = null
                                    updateOriginPinOnMap(null, null)
                                },
                                modifier = Modifier.size(30.dp)
                            ) {
                                Text("✕", fontSize = 13.sp, color = MaterialTheme.colorScheme.onPrimaryContainer)
                            }
                        }
                    }
                }
            } else if (!isSuggestionsOpen && !topBannerMessage.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                    shadowElevation = 3.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = topBannerMessage,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                    )
                }
            }

            // הצעות חיפוש בזמן אמת (נפתחות מתחת לשדה החיפוש רק לאחר התחלת הקלדה)
            AnimatedVisibility(visible = showSearchBar && isSuggestionsOpen && searchQuery.isNotBlank()) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surface
                    ),
                    elevation = CardDefaults.cardElevation(8.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (isSearching) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(8.dp),
                                horizontalArrangement = Arrangement.Center
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(24.dp))
                            }
                        } else if (addressResults.isEmpty() && stopResults.isEmpty()) {
                            Text(
                                text = stringResource(R.string.ui_e468e6),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(8.dp)
                            )
                        } else {
                            LazyColumn(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 300.dp)
                            ) {
                                if (addressResults.isNotEmpty()) {
                                    item {
                                        Text(
                                            text = stringResource(R.string.ui_614f6c),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.primary,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.padding(vertical = 4.dp)
                                        )
                                    }
                                    items(addressResults) { addr ->
                                        val icon = when (addr.kind) {
                                            AddressSearchRepository.ResultKind.CITY,
                                            AddressSearchRepository.ResultKind.PLACE -> "🏙️"
                                            AddressSearchRepository.ResultKind.STREET -> "🛣️"
                                            AddressSearchRepository.ResultKind.ADDRESS -> "📍"
                                        }
                                        val zoom = when (addr.kind) {
                                            AddressSearchRepository.ResultKind.CITY -> 13.5
                                            AddressSearchRepository.ResultKind.PLACE -> 14.2
                                            AddressSearchRepository.ResultKind.STREET -> 16.0
                                            AddressSearchRepository.ResultKind.ADDRESS -> 17.0
                                        }
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable {
                                                    isSuggestionsOpen = false
                                                    focusManager.clearFocus()
                                                    keyboardController?.hide()
                                                    selectedStop = null
                                                    showStopActions = false
                                                    animateCameraTo(addr.latitude, addr.longitude, zoom)
                                                    if (addr.kind == AddressSearchRepository.ResultKind.STREET ||
                                                        addr.kind == AddressSearchRepository.ResultKind.ADDRESS
                                                    ) {
                                                        updatePickedPinOnMap(addr.latitude, addr.longitude)
                                                        pickedLocation = PickedMapLocation(
                                                            title = addr.title,
                                                            subtitle = addr.subtitle,
                                                            latitude = addr.latitude,
                                                            longitude = addr.longitude
                                                        )
                                                    } else {
                                                        pickedLocation = null
                                                        updatePickedPinOnMap(null, null)
                                                    }
                                                }
                                                .padding(vertical = 9.dp, horizontal = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(icon, fontSize = 18.sp)
                                            Spacer(modifier = Modifier.width(10.dp))
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = addr.title,
                                                    fontWeight = FontWeight.Bold,
                                                    fontSize = 14.sp
                                                )
                                                Text(
                                                    text = addr.subtitle,
                                                    fontSize = 12.sp,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                        HorizontalDivider(
                                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                                        )
                                    }
                                }

                                if (stopResults.isNotEmpty()) {
                                    item {
                                        Text(
                                            text = stringResource(R.string.ui_7de9e7),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.secondary,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.padding(top = 8.dp, bottom = 4.dp)
                                        )
                                    }
                                    items(stopResults) { stop ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable {
                                                    isSuggestionsOpen = false
                                                    focusManager.clearFocus()
                                                    keyboardController?.hide()
                                                    val lat = stop.latitude
                                                    val lon = stop.longitude
                                                    if (lat != null && lon != null) {
                                                        animateCameraTo(lat, lon, 16.0)
                                                    }
                                                    selectStopAndLoadLines(
                                                        SelectedTransitStop(
                                                            id = stop.stopId,
                                                            name = stop.name,
                                                            stopCode = stop.stopCode,
                                                            latitude = lat,
                                                            longitude = lon
                                                        )
                                                    )
                                                }
                                                .padding(vertical = 9.dp, horizontal = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text("🚏", fontSize = 18.sp)
                                            Spacer(modifier = Modifier.width(10.dp))
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = stop.customName?.let { "⭐ $it (${stop.name})" } ?: stop.name,
                                                    fontWeight = FontWeight.Bold,
                                                    fontSize = 14.sp
                                                )
                                                Text(
                                                    text = stringResource(R.string.ui_5d32ff, stop.stopCode),
                                                    fontSize = 12.sp,
                                                    color = MaterialTheme.colorScheme.primary
                                                )
                                            }
                                        }
                                        HorizontalDivider(
                                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (!hasTransitDb && !isSuggestionsOpen) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                    shadowElevation = 2.dp
                ) {
                    Text(
                        text = stringResource(R.string.ui_efad45),
                        fontSize = 11.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            }
        }

        // כרטיסיית תחנה תחתונה: תצוגה ראשונית קומפקטית (רשת מספרים) -> הרחבה ב"לפעולות נוספות"
        selectedStop?.let { stop ->
            val transitStop = TransitRepository.TransitStop(
                stopId = stop.id,
                name = stop.name,
                latitude = stop.latitude,
                longitude = stop.longitude,
                stopCode = stop.stopCode
            )
            val isExpanded = showStopActions || pendingOrigin != null

            Card(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(12.dp),
                shape = RoundedCornerShape(18.dp),
                elevation = CardDefaults.cardElevation(8.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showStopActions = !showStopActions }
                        .padding(if (isExpanded) 16.dp else 12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Top
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stop.name,
                                style = if (isExpanded) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = stringResource(R.string.ui_5d32ff, stop.stopCode),
                                style = if (isExpanded) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.Medium
                            )
                        }

                        TextButton(
                            onClick = {
                                selectedStop = null
                                showStopActions = false
                                selectedLines = emptyList()
                                linesError = null
                                isLoadingLines = false
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text(stringResource(R.string.ui_39d88b))
                        }
                    }

                    if (!isExpanded) {
                        Spacer(modifier = Modifier.height(6.dp))

                        when {
                            isLoadingLines -> {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    CircularProgressIndicator(modifier = Modifier.size(18.dp))
                                    Text(
                                        text = stringResource(R.string.ui_b1ae2a),
                                        modifier = Modifier.padding(start = 8.dp),
                                        fontSize = 12.5.sp
                                    )
                                }
                            }

                            linesError != null -> {
                                Text(
                                    text = linesError ?: "",
                                    color = MaterialTheme.colorScheme.error,
                                    fontSize = 12.5.sp
                                )
                            }

                            compactUniqueLineNumbers.isEmpty() -> {
                                Text(
                                    text = stringResource(R.string.ui_0792d7),
                                    fontSize = 12.5.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            else -> {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 104.dp)
                                        .verticalScroll(rememberScrollState())
                                ) {
                                    FlowRow(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        compactUniqueLineNumbers.forEach { lineNum ->
                                            Surface(
                                                shape = RoundedCornerShape(8.dp),
                                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                                            ) {
                                                Text(
                                                    text = stringResource(R.string.ui_e041ba, lineNum),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    fontWeight = FontWeight.Bold,
                                                    color = MaterialTheme.colorScheme.primary,
                                                    maxLines = 1,
                                                    softWrap = false,
                                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        Text(
                            text = stringResource(R.string.map_more_actions),
                            fontSize = 12.5.sp,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Bold
                        )
                    } else {
                        Text(
                            text = stringResource(R.string.ui_c7815a),
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(top = 8.dp, bottom = 4.dp)
                        )

                        when {
                            isLoadingLines -> {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    CircularProgressIndicator(modifier = Modifier.size(20.dp))
                                    Text(
                                        text = stringResource(R.string.ui_b1ae2a),
                                        modifier = Modifier.padding(start = 10.dp),
                                        fontSize = 13.sp
                                    )
                                }
                            }

                            linesError != null -> {
                                Text(
                                    text = linesError ?: "",
                                    color = MaterialTheme.colorScheme.error,
                                    fontSize = 13.sp
                                )
                            }

                            selectedLines.isEmpty() -> {
                                Text(
                                    text = stringResource(R.string.ui_0792d7),
                                    fontSize = 13.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            else -> {
                                LazyColumn(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 120.dp)
                                ) {
                                    items(
                                        items = selectedLines,
                                        key = { it.routeId }
                                    ) { line ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable { showStopActions = true }
                                                .padding(vertical = 4.dp),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Surface(
                                                shape = RoundedCornerShape(6.dp),
                                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                                            ) {
                                                Text(
                                                    text = stringResource(R.string.ui_e041ba, line.lineNumber),
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    fontWeight = FontWeight.Bold,
                                                    color = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                                )
                                            }

                                            if (line.lineName.isNotBlank()) {
                                                Text(
                                                    text = line.lineName,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            HorizontalDivider(
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                            )

                            if (pendingOrigin != null && onPlanRouteWithEndpoints != null) {
                                Button(
                                    onClick = { handleRouteToAction(transitStop) },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(20.dp)
                                ) {
                                    Text(
                                        stringResource(
                                            R.string.map_set_dest_and_plan_from,
                                            bidi(pendingOrigin!!.name)
                                        )
                                    )
                                }
                            }

                            if (onOpenStopDetails != null) {
                                Button(
                                    onClick = { onOpenStopDetails(transitStop) },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(20.dp)
                                ) {
                                    Text(stringResource(R.string.ui_a45d31))
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                if (onPlanRouteFrom != null || onPlanRouteWithEndpoints != null) {
                                    RouteFromButton(
                                        onClick = { handleRouteFromAction(transitStop) },
                                        modifier = Modifier.weight(1f)
                                    )
                                }

                                if (onPlanRouteTo != null && pendingOrigin == null) {
                                    RouteToButton(
                                        onClick = { handleRouteToAction(transitStop) },
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // כרטיסיית נקודה שנבחרה בלחיצה ארוכה על המפה או מחיפוש כתובת
        if (selectedStop == null) {
            pickedLocation?.let { picked ->
                val pointAsStop = TransitRepository.TransitStop(
                    stopId = "coord:${picked.latitude},${picked.longitude}",
                    name = picked.title,
                    latitude = picked.latitude,
                    longitude = picked.longitude,
                    stopCode = ""
                )

                Card(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(12.dp),
                    shape = RoundedCornerShape(18.dp),
                    elevation = CardDefaults.cardElevation(8.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.Top
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "📍 ${picked.title}",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = picked.subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            TextButton(
                                onClick = {
                                    pickedLocation = null
                                    updatePickedPinOnMap(null, null)
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Text(stringResource(R.string.ui_39d88b))
                            }
                        }

                        if (pendingOrigin != null && onPlanRouteWithEndpoints != null) {
                            Button(
                                onClick = { handleRouteToAction(pointAsStop) },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(20.dp)
                            ) {
                                Text(
                                    stringResource(
                                        R.string.map_set_dest_and_plan_from,
                                        bidi(pendingOrigin!!.name)
                                    )
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (onPlanRouteFrom != null || onPlanRouteWithEndpoints != null) {
                                RouteFromButton(
                                    onClick = { handleRouteFromAction(pointAsStop) },
                                    modifier = Modifier.weight(1f)
                                )
                            }

                            if (onPlanRouteTo != null && pendingOrigin == null) {
                                RouteToButton(
                                    onClick = { handleRouteToAction(pointAsStop) },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
