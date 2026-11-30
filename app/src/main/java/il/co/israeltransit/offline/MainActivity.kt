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
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import il.co.israeltransit.offline.database.TransitDatabase
import il.co.israeltransit.offline.database.TransitRepository
import il.co.israeltransit.offline.maps.OfflineMapScreen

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

data class IncomingImportRequest(
    val uri: Uri,
    val displayName: String?,
    val token: Long = System.nanoTime()
)

class MainActivity : ComponentActivity() {

    private var incomingImportState by mutableStateOf<IncomingImportRequest?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            extractIncomingImport(intent)?.let { incomingImportState = it }
        }
        setContent {
            TransitApp(
                incomingImport = incomingImportState,
                onConsumeIncomingImport = { incomingImportState = null }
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
    onConsumeIncomingImport: () -> Unit = {}
) {
    val context = LocalContext.current
    var settingsVersion by remember { mutableIntStateOf(0) }
    val settings = remember(context, settingsVersion) { TransitSettings(context) }
    val database = remember(context) { TransitDatabase(context) }

    val isDark = when (settings.themeMode) {
        AppThemeMode.SYSTEM -> isSystemInDarkTheme()
        AppThemeMode.LIGHT -> false
        AppThemeMode.DARK -> true
    }

    val colorTheme = settings.colorTheme
    val secondaryColor = settings.resolveSecondaryColor()
    val highContrast = settings.highContrastMode

    val colorScheme = if (isDark) {
        darkColorScheme(
            primary = colorTheme.primary,
            secondary = secondaryColor,
            background = if (highContrast) Color(0xFF000000) else colorTheme.backgroundDark,
            surface = if (highContrast) Color(0xFF0E131C) else colorTheme.surfaceDark,
            surfaceVariant = colorTheme.accentSoftDark,
            onBackground = if (highContrast) Color.White else Color.Unspecified,
            onSurface = if (highContrast) Color.White else Color.Unspecified,
            outline = if (highContrast) Color(0xFFCBD5E1) else Color.Unspecified
        )
    } else {
        lightColorScheme(
            primary = colorTheme.primary,
            secondary = secondaryColor,
            background = if (highContrast) Color(0xFFFFFFFF) else colorTheme.backgroundLight,
            surface = Color(0xFFFFFFFF),
            surfaceVariant = colorTheme.accentSoftLight,
            onBackground = if (highContrast) Color(0xFF090D14) else Color.Unspecified,
            onSurface = if (highContrast) Color(0xFF090D14) else Color.Unspecified,
            outline = if (highContrast) Color(0xFF334155) else Color.Unspecified
        )
    }

    val backStack = remember { mutableStateListOf<AppScreen>(AppScreen.Home) }
    val currentScreen = backStack.lastOrNull() ?: AppScreen.Home
    val stateHolder = rememberSaveableStateHolder()

    var activeImportUri by remember { mutableStateOf<Uri?>(null) }
    var activeImportName by remember { mutableStateOf<String?>(null) }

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

    BackHandler(enabled = backStack.size > 1) {
        navigateBack()
    }

    // בדיקת התראת החלפת שעון קיץ / חורף
    var clockAlert by remember {
        mutableStateOf(settings.checkClockChangeAlert(database.getLastUpdateDate()))
    }

    val currentDensity = LocalDensity.current
    val effectiveFontScale = settings.fontScale.scale ?: currentDensity.fontScale
    val customDensity = remember(currentDensity.density, effectiveFontScale) {
        Density(density = currentDensity.density, fontScale = effectiveFontScale)
    }

    CompositionLocalProvider(
        LocalLayoutDirection provides LayoutDirection.Rtl,
        LocalDensity provides customDensity
    ) {
        MaterialTheme(colorScheme = colorScheme) {
            clockAlert?.let { alert ->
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
                            focusDestinationInitially = screen.focusDestination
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
                                text = "←",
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
