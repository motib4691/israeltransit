package il.co.israeltransit.offline

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import il.co.israeltransit.offline.database.TransitDatabase
import il.co.israeltransit.offline.database.TransitRepository
import il.co.israeltransit.offline.maps.OfflineMapScreen
import il.co.israeltransit.offline.routing.FareCalculator
import il.co.israeltransit.offline.ui.components.AnimatedSplashScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

sealed class AppScreen {
    data object Home : AppScreen()
    data class StopSearch(val initialStop: TransitRepository.TransitStop? = null) : AppScreen()
    data class LineSearch(
        val initialLineNumber: String? = null,
        val initialRouteId: String? = null
    ) : AppScreen()
    data class RoutePlanner(
        val initialOrigin: TransitRepository.TransitStop? = null,
        val initialDestination: TransitRepository.TransitStop? = null,
        val focusDestination: Boolean = false
    ) : AppScreen()
    data object SavedStops : AppScreen()
    data object OfflineMap : AppScreen()
    data object UpdateData : AppScreen()
    data object Settings : AppScreen()
}

private fun stopToJson(stop: TransitRepository.TransitStop): JSONObject {
    return JSONObject().apply {
        put("stopId", stop.stopId)
        put("name", stop.name)
        if (stop.latitude != null) put("lat", stop.latitude)
        if (stop.longitude != null) put("lon", stop.longitude)
        put("stopCode", stop.stopCode)
        if (stop.customName != null) put("customName", stop.customName)
        put("kind", stop.transportKind.name)
    }
}

private fun jsonToStop(obj: JSONObject?): TransitRepository.TransitStop? {
    if (obj == null) return null
    val stopId = obj.optString("stopId")
    if (stopId.isEmpty()) return null
    val kindName = obj.optString("kind", TransitRepository.StopTransportKind.BUS.name)
    val kind = try {
        TransitRepository.StopTransportKind.valueOf(kindName)
    } catch (_: Exception) {
        TransitRepository.StopTransportKind.BUS
    }
    return TransitRepository.TransitStop(
        stopId = stopId,
        name = obj.optString("name"),
        latitude = if (obj.has("lat") && !obj.isNull("lat")) obj.getDouble("lat") else null,
        longitude = if (obj.has("lon") && !obj.isNull("lon")) obj.getDouble("lon") else null,
        stopCode = obj.optString("stopCode", stopId),
        customName = if (obj.has("customName") && !obj.isNull("customName")) obj.optString("customName") else null,
        transportKind = kind
    )
}

private fun appScreenToJson(screen: AppScreen): JSONObject {
    return JSONObject().apply {
        when (screen) {
            is AppScreen.Home -> put("type", "Home")
            is AppScreen.StopSearch -> {
                put("type", "StopSearch")
                screen.initialStop?.let { put("stop", stopToJson(it)) }
            }
            is AppScreen.LineSearch -> {
                put("type", "LineSearch")
                screen.initialLineNumber?.let { put("lineNumber", it) }
                screen.initialRouteId?.let { put("routeId", it) }
            }
            is AppScreen.RoutePlanner -> {
                put("type", "RoutePlanner")
                screen.initialOrigin?.let { put("origin", stopToJson(it)) }
                screen.initialDestination?.let { put("destination", stopToJson(it)) }
                put("focusDest", screen.focusDestination)
            }
            is AppScreen.SavedStops -> put("type", "SavedStops")
            is AppScreen.OfflineMap -> put("type", "OfflineMap")
            is AppScreen.UpdateData -> put("type", "UpdateData")
            is AppScreen.Settings -> put("type", "Settings")
        }
    }
}

private fun jsonToAppScreen(obj: JSONObject): AppScreen {
    return when (obj.optString("type")) {
        "StopSearch" -> AppScreen.StopSearch(
            initialStop = jsonToStop(obj.optJSONObject("stop"))
        )
        "LineSearch" -> AppScreen.LineSearch(
            initialLineNumber = if (obj.has("lineNumber") && !obj.isNull("lineNumber")) obj.optString("lineNumber") else null,
            initialRouteId = if (obj.has("routeId") && !obj.isNull("routeId")) obj.optString("routeId") else null
        )
        "RoutePlanner" -> AppScreen.RoutePlanner(
            initialOrigin = jsonToStop(obj.optJSONObject("origin")),
            initialDestination = jsonToStop(obj.optJSONObject("destination")),
            focusDestination = obj.optBoolean("focusDest", false)
        )
        "SavedStops" -> AppScreen.SavedStops
        "OfflineMap" -> AppScreen.OfflineMap
        "UpdateData" -> AppScreen.UpdateData
        "Settings" -> AppScreen.Settings
        else -> AppScreen.Home
    }
}

private val AppScreenBackStackSaver = Saver<SnapshotStateList<AppScreen>, String>(
    save = { list ->
        val arr = JSONArray()
        list.forEach { arr.put(appScreenToJson(it)) }
        arr.toString()
    },
    restore = { raw ->
        val restored = mutableStateListOf<AppScreen>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                restored.add(jsonToAppScreen(obj))
            }
        } catch (_: Exception) {
        }
        if (restored.isEmpty()) restored.add(AppScreen.Home)
        restored
    }
)

data class IncomingImportRequest(
    val uri: Uri,
    val displayName: String?,
    val token: Long = System.nanoTime()
)

class MainActivity : ComponentActivity() {

    private var incomingImportState by mutableStateOf<IncomingImportRequest?>(null)

    override fun attachBaseContext(newBase: Context) {
        applyOverrideConfiguration(TransitSettings.createLanguageOverrideConfiguration(newBase))
        super.attachBaseContext(newBase)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        TransitSettings.applyLanguageToApplication(this)
        TransitSettings.applyLanguageToResources(resources, TransitSettings.getSavedLanguage(this))
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            extractIncomingImport(intent)?.let { incomingImportState = it }
        }
        setContent {
            TransitApp(
                incomingImport = incomingImportState,
                onConsumeIncomingImport = { incomingImportState = null },
                onLanguageChanged = { recreate() }
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        extractIncomingImport(intent)?.let { incomingImportState = it }
    }

    private fun extractIncomingImport(intent: Intent?): IncomingImportRequest? {
        if (intent == null) return null
        val uri: Uri? = when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
            }
            else -> null
        }
        if (uri == null) return null
        val displayName = resolveDisplayName(this, uri)
        return IncomingImportRequest(uri = uri, displayName = displayName)
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String? {
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) {
                    val name = c.getString(0)?.trim()
                    if (!name.isNullOrEmpty()) return name
                }
            }
        } catch (_: Exception) {
        }
        return uri.lastPathSegment
    }
}

@Composable
fun TransitApp(
    incomingImport: IncomingImportRequest? = null,
    onConsumeIncomingImport: () -> Unit = {},
    onLanguageChanged: () -> Unit = {}
) {
    val context = LocalContext.current
    var settingsVersion by remember { mutableIntStateOf(0) }
    val settings = remember(context, settingsVersion) { TransitSettings(context) }
    val initialLanguage = remember { settings.appLanguage }
    val database = remember(context) { TransitDatabase(context) }

    LaunchedEffect(settings.appLanguage) {
        if (settings.appLanguage != initialLanguage) {
            onLanguageChanged()
        }
    }

    val isDark = when (settings.themeMode) {
        AppThemeMode.SYSTEM -> isSystemInDarkTheme()
        AppThemeMode.LIGHT -> false
        AppThemeMode.DARK -> true
    }

    val colorTheme = settings.colorTheme
    val secondaryColor = settings.resolveSecondaryColor()
    val highContrast = settings.highContrastMode
    val resolvedBackground = settings.resolveBackgroundColor(isDark)

    val baseColorScheme = if (isDark) {
        darkColorScheme(
            primary = colorTheme.primary,
            secondary = secondaryColor,
            background = resolvedBackground,
            surface = colorTheme.surfaceDark,
            surfaceVariant = colorTheme.accentSoftDark
        )
    } else {
        lightColorScheme(
            primary = colorTheme.primary,
            secondary = secondaryColor,
            background = resolvedBackground,
            surface = Color(0xFFFFFFFF),
            surfaceVariant = colorTheme.accentSoftLight
        )
    }

    val colorScheme = if (highContrast) {
        if (isDark) {
            baseColorScheme.copy(
                background = Color(0xFF000000),
                surface = Color(0xFF0E131C),
                onBackground = Color.White,
                onSurface = Color.White,
                outline = Color(0xFFCBD5E1)
            )
        } else {
            baseColorScheme.copy(
                background = Color(0xFFFFFFFF),
                surface = Color(0xFFFFFFFF),
                onBackground = Color(0xFF090D14),
                onSurface = Color(0xFF090D14),
                outline = Color(0xFF334155)
            )
        }
    } else {
        baseColorScheme
    }

    val backStack = rememberSaveable(saver = AppScreenBackStackSaver) {
        mutableStateListOf<AppScreen>(AppScreen.Home)
    }
    val currentScreen = backStack.lastOrNull() ?: AppScreen.Home
    val stateHolder = rememberSaveableStateHolder()

    var activeImportUri by rememberSaveable { mutableStateOf<Uri?>(null) }
    var activeImportName by rememberSaveable { mutableStateOf<String?>(null) }

    fun screenStateKey(index: Int, screen: AppScreen): String =
        "${index}_${screen.javaClass.name}"

    fun navigateTo(screen: AppScreen) {
        backStack.add(screen)
    }

    // כפתור אנדרואיד חוזר מסך אחד אחורה
    fun navigateBack() {
        if (backStack.size > 1) {
            val poppedIndex = backStack.lastIndex
            val poppedScreen = backStack.removeAt(poppedIndex)
            stateHolder.removeState(screenStateKey(poppedIndex, poppedScreen))
        }
    }

    // כפתור מובנה במסך מחזיר ישירות למסך הבית
    fun navigateHome() {
        while (backStack.size > 1) {
            val poppedIndex = backStack.lastIndex
            val poppedScreen = backStack.removeAt(poppedIndex)
            stateHolder.removeState(screenStateKey(poppedIndex, poppedScreen))
        }
    }

    LaunchedEffect(incomingImport?.token) {
        if (incomingImport != null) {
            activeImportUri = incomingImport.uri
            activeImportName = incomingImport.displayName
            onConsumeIncomingImport()
            if (backStack.lastOrNull() != AppScreen.UpdateData) {
                navigateTo(AppScreen.UpdateData)
            }
        }
    }

    LaunchedEffect(currentScreen) {
        FareCalculator.ensureLoaded(database)
    }
    BackHandler(enabled = backStack.size > 1) {
        navigateBack()
    }

    // ניהול מצב טעינת האפליקציה והצגת מסך הפתיחה המונפש
    var isAppReady by rememberSaveable { mutableStateOf(false) }

    // בדיקת פקיעת תוקף מאגר הנתונים והתראת החלפת שעון קיץ / חורף ברקע
    var expiredAlert by remember { mutableStateOf<DataExpiredAlert?>(null) }
    var clockAlert by remember { mutableStateOf<ClockChangeAlert?>(null) }
    var startupAlertsChecked by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!startupAlertsChecked) {
            startupAlertsChecked = true
            val (maxDateInt, lastUpdateMillis) = withContext(Dispatchers.IO) {
                FareCalculator.ensureLoaded(database)
                database.getMaxServiceDateInt() to database.getLastUpdateDate()
            }
            expiredAlert = settings.checkDatabaseExpiredAlert(maxDateInt)
            clockAlert = settings.checkClockChangeAlert(lastUpdateMillis)
        }
        isAppReady = true
    }

    val currentDensity = LocalDensity.current
    val effectiveFontScale = settings.fontScale.scale ?: currentDensity.fontScale
    val customDensity = remember(currentDensity.density, effectiveFontScale) {
        Density(density = currentDensity.density, fontScale = effectiveFontScale)
    }
    val layoutDirection = if (settings.appLanguage == AppLanguage.ENGLISH) {
        LayoutDirection.Ltr
    } else {
        LayoutDirection.Rtl
    }
    val localizedContext = remember(context, settings.appLanguage) {
        TransitSettings.wrapContextWithAppLanguage(context, settings.appLanguage)
    }

    CompositionLocalProvider(
        LocalLayoutDirection provides layoutDirection,
        LocalDensity provides customDensity,
        LocalResources provides localizedContext.resources,
        LocalConfiguration provides localizedContext.resources.configuration
    ) {
        MaterialTheme(colorScheme = colorScheme) {
            if (isAppReady) {
                val activeExpiredAlert = expiredAlert
                if (activeExpiredAlert != null && currentScreen != AppScreen.UpdateData) {
                    AlertDialog(
                        onDismissRequest = { expiredAlert = null },
                        title = {
                            Text(
                                text = stringResource(R.string.db_expired_title),
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                        },
                        text = {
                            Text(
                                text = stringResource(R.string.db_expired_message, activeExpiredAlert.formattedEndDate),
                                style = MaterialTheme.typography.bodyMedium
                            )
                        },
                        confirmButton = {
                            Button(
                                onClick = {
                                    expiredAlert = null
                                    navigateTo(AppScreen.UpdateData)
                                },
                                shape = RoundedCornerShape(20.dp)
                            ) {
                                Text(stringResource(R.string.ui_089fec))
                            }
                        },
                        dismissButton = {
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                TextButton(
                                    onClick = {
                                        settings.dismissDatabaseExpiredAlert(activeExpiredAlert.endDateInt)
                                        expiredAlert = null
                                    }
                                ) {
                                    Text(stringResource(R.string.ui_d54503))
                                }
                                TextButton(
                                    onClick = { expiredAlert = null }
                                ) {
                                    Text(stringResource(R.string.ui_602b2e))
                                }
                            }
                        }
                    )
                } else if (clockAlert != null && currentScreen != AppScreen.UpdateData) {
                    val alert = clockAlert!!
                    AlertDialog(
                        onDismissRequest = { clockAlert = null },
                        title = {
                            Text(
                                text = alert.title,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                        },
                        text = {
                            Text(
                                text = alert.message,
                                style = MaterialTheme.typography.bodyMedium
                            )
                        },
                        confirmButton = {
                            Button(
                                onClick = {
                                    clockAlert = null
                                    navigateTo(AppScreen.UpdateData)
                                },
                                shape = RoundedCornerShape(20.dp)
                            ) {
                                Text(stringResource(R.string.ui_089fec))
                            }
                        },
                        dismissButton = {
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                TextButton(
                                    onClick = {
                                        settings.dismissedClockChangeId = alert.transitionId
                                        clockAlert = null
                                    }
                                ) {
                                    Text(stringResource(R.string.ui_d54503))
                                }
                                TextButton(
                                    onClick = { clockAlert = null }
                                ) {
                                    Text(stringResource(R.string.ui_602b2e))
                                }
                            }
                        }
                    )
                }
            }

            Box(modifier = Modifier.fillMaxSize()) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    val currentKey = screenStateKey(backStack.lastIndex.coerceAtLeast(0), currentScreen)
                    stateHolder.SaveableStateProvider(currentKey) {
                        when (val screen = currentScreen) {
                            is AppScreen.Home -> HomeScreen(onNavigate = { navigateTo(it) })

                            is AppScreen.StopSearch -> StopSearchScreen(
                                initialStop = screen.initialStop,
                                onBack = { navigateHome() },
                                onNavigateToLine = { routeId, lineNumber ->
                                    navigateTo(
                                        AppScreen.LineSearch(
                                            initialLineNumber = lineNumber,
                                            initialRouteId = routeId
                                        )
                                    )
                                },
                                onPlanRouteFrom = { stop ->
                                    navigateTo(
                                        AppScreen.RoutePlanner(
                                            initialOrigin = stop,
                                            initialDestination = null,
                                            focusDestination = true
                                        )
                                    )
                                },
                                onPlanRouteTo = { stop ->
                                    navigateTo(
                                        AppScreen.RoutePlanner(
                                            initialOrigin = null,
                                            initialDestination = stop,
                                            focusDestination = false
                                        )
                                    )
                                }
                            )

                            is AppScreen.LineSearch -> LineSearchScreen(
                                initialLine = screen.initialLineNumber,
                                initialRouteId = screen.initialRouteId,
                                onBack = { navigateHome() },
                                onNavigateToStop = { stop ->
                                    navigateTo(AppScreen.StopSearch(initialStop = stop))
                                },
                                onPlanRouteFrom = { stop ->
                                    navigateTo(
                                        AppScreen.RoutePlanner(
                                            initialOrigin = stop,
                                            initialDestination = null,
                                            focusDestination = true
                                        )
                                    )
                                },
                                onPlanRouteTo = { stop ->
                                    navigateTo(
                                        AppScreen.RoutePlanner(
                                            initialOrigin = null,
                                            initialDestination = stop,
                                            focusDestination = false
                                        )
                                    )
                                }
                            )

                            is AppScreen.RoutePlanner -> RoutePlannerScreen(
                                onBack = { navigateHome() },
                                initialOrigin = screen.initialOrigin,
                                initialDestination = screen.initialDestination,
                                focusDestinationInitially = screen.focusDestination,
                                onNavigateToLine = { routeId, lineNumber ->
                                    navigateTo(
                                        AppScreen.LineSearch(
                                            initialLineNumber = lineNumber,
                                            initialRouteId = routeId
                                        )
                                    )
                                }
                            )

                            is AppScreen.SavedStops -> SavedStopsScreen(
                                onBack = { navigateHome() },
                                onPlanRouteFrom = { stop ->
                                    navigateTo(
                                        AppScreen.RoutePlanner(
                                            initialOrigin = stop,
                                            initialDestination = null,
                                            focusDestination = true
                                        )
                                    )
                                },
                                onPlanRouteTo = { stop ->
                                    navigateTo(
                                        AppScreen.RoutePlanner(
                                            initialOrigin = null,
                                            initialDestination = stop,
                                            focusDestination = false
                                        )
                                    )
                                }
                            )

                            is AppScreen.OfflineMap -> OfflineMapScreen(
                                onBack = { navigateHome() },
                                onOpenStopDetails = { stop ->
                                    navigateTo(AppScreen.StopSearch(initialStop = stop))
                                },
                                onPlanRouteFrom = { stop ->
                                    navigateTo(
                                        AppScreen.RoutePlanner(
                                            initialOrigin = stop,
                                            initialDestination = null,
                                            focusDestination = true
                                        )
                                    )
                                },
                                onPlanRouteTo = { stop ->
                                    navigateTo(
                                        AppScreen.RoutePlanner(
                                            initialOrigin = null,
                                            initialDestination = stop,
                                            focusDestination = false
                                        )
                                    )
                                },
                                onPlanRouteWithEndpoints = { origin, destination ->
                                    navigateTo(
                                        AppScreen.RoutePlanner(
                                            initialOrigin = origin,
                                            initialDestination = destination,
                                            focusDestination = false
                                        )
                                    )
                                }
                            )

                            is AppScreen.UpdateData -> UpdateDataScreen(
                                onBack = { navigateHome() },
                                incomingImportUri = activeImportUri,
                                incomingImportName = activeImportName,
                                onClearIncomingImport = {
                                    activeImportUri = null
                                    activeImportName = null
                                }
                            )

                            is AppScreen.Settings -> SettingsScreen(
                                onBack = { navigateHome() },
                                onSettingsChanged = { settingsVersion++ }
                            )
                        }
                    }
                }

                // מסך פתיחה מונפש שנסגר מיד כשהאפליקציה מוכנה
                AnimatedSplashScreen(
                    isAppReady = isAppReady,
                    durationMillis = 2200
                )
            }
        }
    }
}

private data class HomeMenuItemData(
    val title: String,
    val description: String,
    val screen: AppScreen,
    val iconSymbol: String,
    val badgeColor: Color? = null
)

@Composable
private fun HomeScreen(onNavigate: (AppScreen) -> Unit) {
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val dirArrow = if (isRtl) "←" else "→"
    val items = listOf(
        HomeMenuItemData(stringResource(R.string.ui_b2c126), stringResource(R.string.ui_ebb785), AppScreen.RoutePlanner(), "🧭"),
        HomeMenuItemData(stringResource(R.string.ui_44a8a7), stringResource(R.string.ui_12c6c3), AppScreen.LineSearch(), "🚌"),
        HomeMenuItemData(stringResource(R.string.ui_07ae91), stringResource(R.string.ui_dcb4a0), AppScreen.StopSearch(), "🚏"),
        HomeMenuItemData(stringResource(R.string.ui_1fa750), stringResource(R.string.ui_8a09f4), AppScreen.OfflineMap, "🗺️"),
        HomeMenuItemData(stringResource(R.string.ui_95c036), stringResource(R.string.ui_83c566), AppScreen.SavedStops, "⭐"),
        HomeMenuItemData(stringResource(R.string.ui_089fec), stringResource(R.string.ui_831c6b), AppScreen.UpdateData, "🔄"),
        HomeMenuItemData(stringResource(R.string.ui_089b78), stringResource(R.string.ui_df1144), AppScreen.Settings, "⚙️")
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.08f),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "IsraelOfflineTransit",
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.ui_674858),
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Spacer(modifier = Modifier.height(18.dp))

        items.forEach { item ->
            Card(
                onClick = { onNavigate(item.screen) },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 5.dp)
                    .border(
                        width = 1.dp,
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                        shape = RoundedCornerShape(16.dp)
                    ),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                        modifier = Modifier.size(46.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(text = item.iconSymbol, fontSize = 24.sp)
                        }
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = item.title,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = item.description,
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.08f),
                        modifier = Modifier.size(30.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = dirArrow,
                                fontSize = 15.sp,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }
    }
}
