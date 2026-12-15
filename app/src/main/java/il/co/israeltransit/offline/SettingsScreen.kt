
package il.co.israeltransit.offline

import android.app.Activity
import android.content.Intent
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import il.co.israeltransit.offline.maps.AddressSearchRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private data class CreditEntry(
    val title: String,
    val license: String,
    val description: String
)

private val APP_CREDITS_AND_LICENSES = listOf(
    CreditEntry(
        title = "© OpenStreetMap contributors",
        license = "רישיון: Open Database License (ODbL 1.0)",
        description = "נתוני המפה, גבולות הים והמים, הפארקים, השבילים, שמות הרחובות, הכתובות ורשת ההליכה בישראל מבוססים על נתוני OpenStreetMap."
    ),
    CreditEntry(
        title = "משרד התחבורה בישראל (GTFS)",
        license = "מאגר מידע ממשלתי פתוח",
        description = "רשימת התחנות, הקווים, המסלולים ולוחות הזמנים מבוססים על קובצי ה-GTFS הפתוחים של משרד התחבורה."
    ),
    CreditEntry(
        title = "סמלי מפעילי התחבורה הציבורית בישראל",
        license = "סימנים מסחריים של החברות הרלוונטיות",
        description = "סמלי המפעילים המוצגים באפליקציה (כגון אגד, דן, מטרופולין, קווים, רכבת ישראל ואחרים, במידה ושולבו במשאבי היישום) הם סימנים מסחריים של חברות התחבורה המתאימות ומשמשים לצורך זיהוי אינפורמטיבי של המפעיל בלבד."
    ),
    CreditEntry(
        title = "MapLibre Native Android",
        license = "רישיון: BSD 2-Clause License",
        description = "מנוע תצוגת המפה הווקטורית הלא-מקוונת (Copyright © MapLibre contributors)."
    ),
    CreditEntry(
        title = "Protomaps / PMTiles & Tilemaker",
        license = "רישיון: BSD 3-Clause / FTWPL",
        description = "פורמט האריחים הווקטוריים הלא-מקוונים PMTiles (Copyright © Protomaps) וכלי יצירת האריחים Tilemaker."
    ),
    CreditEntry(
        title = "GraphHopper Routing Engine",
        license = "רישיון: Apache License 2.0",
        description = "מנוע חישוב מסלולי ההליכה והפקת הוראות הפנייה (Copyright © GraphHopper GmbH)."
    ),
    CreditEntry(
        title = "Google Noto Sans & Basemaps Fonts",
        license = "רישיון: SIL Open Font License (OFL) 1.1",
        description = "גופני הטקסט להצגת שמות ערים, רחובות ותחנות בעברית ובאנגלית על גבי המפה."
    ),
    CreditEntry(
        title = "AndroidX, Jetpack Compose, Kotlin & תלויות תשתית",
        license = "רישיון: Apache License 2.0 / MIT / BSD",
        description = "כולל Jetpack Compose, Material 3, AndroidX, Kotlin, Kotlinx Coroutines, JTS Topology Suite, Gson, HPPC, Jackson ו-SLF4J."
    )
)

private val FALLBACK_ISRAEL_CITIES = listOf(
    "ירושלים", "תל אביב - יפו", "חיפה", "ראשון לציון", "פתח תקווה", "אשדוד",
    "נתניה", "בני ברק", "באר שבע", "חולון", "רמת גן", "אשקלון", "רחובות",
    "בת ים", "בית שמש", "כפר סבא", "הרצליה", "חדרה", "מודיעין-מכבים-רעות",
    "רעננה", "הוד השרון", "רמת השרון", "גבעתיים", "ראש העין", "לוד", "רמלה",
    "יבנה", "נס ציונה", "מודיעין עילית", "ביתר עילית", "אלעד", "מעלה אדומים",
    "נצרת", "נוף הגליל", "עפולה", "טבריה", "צפת", "כרמיאל", "עכו", "נהריה",
    "קריית שמונה", "קריית גת", "קריית אתא", "קריית מוצקין", "קריית ביאליק", "קריית ים",
    "נתיבות", "אופקים", "שדרות", "דימונה", "ערד", "אילת", "עראבה", "טמרה", "שפרעם",
    "אום אל-פחם", "רהט", "טייבה", "קלנסווה", "באקה אל-גרבייה", "מבשרת ציון", "גבעת שמואל",
    "יהוד-מונוסון", "אור יהודה", "קריית אונו", "נשר", "מגדל העמק", "יקנעם עילית", "אריאל"
)

@Composable
private fun <T> CompactSegmentedBar(
    items: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
            verticalAlignment = Alignment.CenterVertically
        ) {
            items.forEachIndexed { index, (value, label) ->
                val isSelected = value == selected
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .defaultMinSize(minHeight = 40.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            if (isSelected) MaterialTheme.colorScheme.primary
                            else Color.Transparent
                        )
                        .clickable { onSelect(value) }
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = label,
                        fontSize = 11.5.sp,
                        lineHeight = 14.sp,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                        color = if (isSelected) MaterialTheme.colorScheme.onPrimary
                        else MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (index < items.lastIndex) {
                    VerticalDivider(
                        modifier = Modifier
                            .fillMaxHeight()
                            .padding(vertical = 8.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                    )
                }
            }
        }
    }
}

@Composable
private fun <T> CompactSegmentedTwoRowGrid(
    items: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier
) {
    val rows = items.chunked(2)
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f))
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            rows.forEachIndexed { rowIdx, rowItems ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    rowItems.forEachIndexed { colIdx, (value, label) ->
                        val isSelected = value == selected
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .defaultMinSize(minHeight = 38.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(
                                    if (isSelected) MaterialTheme.colorScheme.primary
                                    else Color.Transparent
                                )
                                .clickable { onSelect(value) }
                                .padding(horizontal = 6.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = label,
                                fontSize = 12.sp,
                                lineHeight = 14.sp,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                color = if (isSelected) MaterialTheme.colorScheme.onPrimary
                                else MaterialTheme.colorScheme.onSurface,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        if (colIdx < rowItems.lastIndex) {
                            VerticalDivider(
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .padding(vertical = 6.dp),
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                            )
                        }
                    }
                }
                if (rowIdx < rows.lastIndex) {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                    )
                }
            }
        }
    }
}

@Composable
private fun CompactFontScaleSegmentedBar(
    selected: AppFontScale,
    onSelect: (AppFontScale) -> Unit,
    modifier: Modifier = Modifier
) {
    val defaultOption = AppFontScale.DEVICE_DEFAULT
    val customSizes = listOf(
        AppFontScale.SMALL,
        AppFontScale.NORMAL,
        AppFontScale.LARGE,
        AppFontScale.EXTRA_LARGE
    )

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f))
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            val isDefaultSelected = selected == defaultOption
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 38.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(
                        if (isDefaultSelected) MaterialTheme.colorScheme.primary
                        else Color.Transparent
                    )
                    .clickable { onSelect(defaultOption) }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = defaultOption.title,
                    fontSize = 12.sp,
                    lineHeight = 14.sp,
                    fontWeight = if (isDefaultSelected) FontWeight.Bold else FontWeight.Medium,
                    color = if (isDefaultSelected) MaterialTheme.colorScheme.onPrimary
                    else MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            HorizontalDivider(
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min),
                verticalAlignment = Alignment.CenterVertically
            ) {
                customSizes.forEachIndexed { index, scaleItem ->
                    val isSelected = selected == scaleItem
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .defaultMinSize(minHeight = 40.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(
                                if (isSelected) MaterialTheme.colorScheme.primary
                                else Color.Transparent
                            )
                            .clickable { onSelect(scaleItem) }
                            .padding(horizontal = 4.dp, vertical = 6.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = scaleItem.title,
                            fontSize = 11.sp,
                            lineHeight = 13.sp,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                            color = if (isSelected) MaterialTheme.colorScheme.onPrimary
                            else MaterialTheme.colorScheme.onSurface,
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    if (index < customSizes.lastIndex) {
                        VerticalDivider(
                            modifier = Modifier
                                .fillMaxHeight()
                                .padding(vertical = 6.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StandardSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        colors = SwitchDefaults.colors(
            uncheckedThumbColor = MaterialTheme.colorScheme.outline,
            uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant,
            uncheckedBorderColor = MaterialTheme.colorScheme.outline
        )
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    onSettingsChanged: () -> Unit
) {
    val context = LocalContext.current
    val settings = remember(context) { TransitSettings(context) }
    val addressRepository = remember(context) { AddressSearchRepository(context) }

    var maxTransfers by remember { mutableIntStateOf(settings.maxTransfers) }
    var minTransferMinutes by remember { mutableIntStateOf(settings.minTransferMinutes) }
    var maxTransferWaitMinutes by remember { mutableIntStateOf(settings.maxTransferWaitMinutes) }
    var allowWalkingTransfers by remember { mutableStateOf(settings.allowWalkingTransfers) }
    var transitMode by remember { mutableStateOf(settings.transitModePreference) }
    var routeSortPreference by remember { mutableStateOf(settings.routeSortPreference) }

    var homeCity by remember { mutableStateOf(settings.homeCity) }
    var alightAlertEnabled by remember { mutableStateOf(settings.alightVibrationEnabled) }
    var alightAlertType by remember { mutableStateOf(settings.alightAlertType) }
    var alightRingtoneUri by remember { mutableStateOf(settings.alightAlertRingtoneUri) }
    var alightRingtoneTitle by remember { mutableStateOf(settings.alightAlertRingtoneTitle) }

    var themeMode by remember { mutableStateOf(settings.themeMode) }
    var colorTheme by remember { mutableStateOf(settings.colorTheme) }
    var backgroundColor by remember { mutableStateOf(settings.backgroundColor) }
    var fontScale by remember { mutableStateOf(settings.fontScale) }
    var highContrastMode by remember { mutableStateOf(settings.highContrastMode) }
    var densityMode by remember { mutableStateOf(settings.densityMode) }

    var transferSliderValue by remember { mutableFloatStateOf(maxTransfers.toFloat()) }
    var bufferSliderValue by remember { mutableFloatStateOf(minTransferMinutes.toFloat()) }

    val maxWaitOptions = remember(minTransferMinutes) {
        val minAllowed = minTransferMinutes.coerceAtLeast(10)
        listOf(0) + (10..90 step 5).filter { it >= minAllowed }
    }
    var maxWaitIndexSlider by remember(maxWaitOptions) {
        val idx = maxWaitOptions.indexOf(maxTransferWaitMinutes).let {
            if (it >= 0) it else if (maxTransferWaitMinutes <= 0) 0 else 1
        }
        mutableFloatStateOf(idx.toFloat())
    }

    var showLicensesDialog by remember { mutableStateOf(false) }
    var showCityPickerDialog by remember { mutableStateOf(false) }
    var citySearchQuery by remember { mutableStateOf("") }
    var availableCities by remember { mutableStateOf(FALLBACK_ISRAEL_CITIES) }

    val ringtonePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val data = result.data ?: return@rememberLauncherForActivityResult
            val pickedUri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                data.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                data.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
            }
            if (pickedUri != null) {
                val title = try {
                    RingtoneManager.getRingtone(context, pickedUri)?.getTitle(context)?.takeIf { it.isNotBlank() }
                } catch (_: Exception) {
                    null
                } ?: "צליל התראה מותאם"
                alightRingtoneUri = pickedUri.toString()
                alightRingtoneTitle = title
                settings.alightAlertRingtoneUri = alightRingtoneUri
                settings.alightAlertRingtoneTitle = alightRingtoneTitle
                onSettingsChanged()
            }
        }
    }

    LaunchedEffect(showCityPickerDialog) {
        if (showCityPickerDialog) {
            val dbCities = withContext(Dispatchers.IO) {
                addressRepository.getAvailableCities(300)
            }
            if (dbCities.isNotEmpty()) {
                availableCities = (dbCities + FALLBACK_ISRAEL_CITIES).distinct()
            }
        }
    }

    if (showCityPickerDialog) {
        val filteredCities = remember(availableCities, citySearchQuery) {
            val q = citySearchQuery.trim()
            if (q.isEmpty()) availableCities
            else availableCities.filter { it.contains(q, ignoreCase = true) }
        }

        AlertDialog(
            onDismissRequest = { showCityPickerDialog = false },
            title = {
                Text(
                    text = "בחירת עיר מגורים",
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
                        value = citySearchQuery,
                        onValueChange = { citySearchQuery = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("הקלד שם עיר או יישוב...") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        trailingIcon = {
                            if (citySearchQuery.isNotEmpty()) {
                                IconButton(onClick = { citySearchQuery = "" }) { Text("✕") }
                            }
                        }
                    )

                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp)
                    ) {
                        item {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (homeCity.isBlank()) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                                else MaterialTheme.colorScheme.surface,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        homeCity = ""
                                        settings.homeCity = ""
                                        onSettingsChanged()
                                        showCityPickerDialog = false
                                    }
                            ) {
                                Text(
                                    text = "ללא עיר מועדפת (ברירת מחדל)",
                                    fontWeight = if (homeCity.isBlank()) FontWeight.Bold else FontWeight.Normal,
                                    color = if (homeCity.isBlank()) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                                )
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                        }

                        items(filteredCities) { city ->
                            val selected = homeCity == city
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                                else MaterialTheme.colorScheme.surface,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        homeCity = city
                                        settings.homeCity = city
                                        onSettingsChanged()
                                        showCityPickerDialog = false
                                    }
                            ) {
                                Text(
                                    text = city,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                                )
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showCityPickerDialog = false }) {
                    Text(stringResource(R.string.ui_39d88b))
                }
            }
        )
    }

    if (showLicensesDialog) {
        AlertDialog(
            onDismissRequest = { showLicensesDialog = false },
            title = {
                Text(
                    text = stringResource(R.string.ui_e655fe),
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
            },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    APP_CREDITS_AND_LICENSES.forEachIndexed { index, item ->
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = item.title,
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = item.license,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = item.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (index < APP_CREDITS_AND_LICENSES.lastIndex) {
                            HorizontalDivider(
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showLicensesDialog = false }) {
                    Text(stringResource(R.string.ui_39d88b))
                }
            }
        )
    }

    val cardBorder = BorderStroke(
        width = if (highContrastMode) 1.5.dp else 1.dp,
        color = MaterialTheme.colorScheme.primary.copy(alpha = if (highContrastMode) 0.40f else 0.14f)
    )

    val isDarkNow = when (themeMode) {
        AppThemeMode.SYSTEM -> isSystemInDarkTheme()
        AppThemeMode.LIGHT -> false
        AppThemeMode.DARK -> true
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.ui_089b78),
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )

            OutlinedButton(
                onClick = onBack,
                shape = RoundedCornerShape(20.dp)
            ) {
                Text(stringResource(R.string.ui_b95e2a))
            }
        }

        // 1. כרטיס תכנון מסלול והעדפות
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = cardBorder,
            elevation = CardDefaults.cardElevation(2.dp)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = stringResource(R.string.ui_8600ec),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )

                Text(
                    text = stringResource(R.string.ui_5df3e9),
                    fontWeight = FontWeight.Medium,
                    fontSize = 13.sp
                )

                CompactSegmentedBar(
                    items = listOf(
                        TransitModePreference.ALL to "כל האמצעים",
                        TransitModePreference.PREFER_TRAIN to "העדפת רכבת",
                        TransitModePreference.BUS_ONLY to "אוטובוסים בלבד"
                    ),
                    selected = transitMode,
                    onSelect = { mode ->
                        transitMode = mode
                        settings.transitModePreference = mode
                        onSettingsChanged()
                    }
                )

                Text(
                    text = stringResource(R.string.ui_d406f3),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                Text(
                    text = "סדר הצגת תוצאות המסלול",
                    fontWeight = FontWeight.Medium,
                    fontSize = 13.sp
                )

                CompactSegmentedTwoRowGrid(
                    items = RouteSortPreference.entries.map { it to it.title },
                    selected = routeSortPreference,
                    onSelect = { pref ->
                        routeSortPreference = pref
                        settings.routeSortPreference = pref
                        onSettingsChanged()
                    }
                )

                Text(
                    text = routeSortPreference.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                // כמות החלפות
                Text(
                    text = stringResource(R.string.ui_4b719f),
                    fontWeight = FontWeight.Medium
                )

                Text(
                    text = if (maxTransfers == 0) stringResource(R.string.ui_0b906f)
                    else stringResource(R.string.ui_661afb, maxTransfers),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.secondary,
                    fontWeight = FontWeight.Bold
                )

                Slider(
                    value = transferSliderValue,
                    onValueChange = {
                        transferSliderValue = it
                        maxTransfers = it.roundToInt()
                    },
                    onValueChangeFinished = {
                        val rounded = transferSliderValue.roundToInt()
                        maxTransfers = rounded
                        settings.maxTransfers = rounded
                        onSettingsChanged()
                    },
                    valueRange = 0f..5f,
                    steps = 4
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(stringResource(R.string.ui_11c0f3), style = MaterialTheme.typography.bodySmall)
                    Text("1", style = MaterialTheme.typography.bodySmall)
                    Text("2", style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.ui_91a886), style = MaterialTheme.typography.bodySmall)
                    Text("4", style = MaterialTheme.typography.bodySmall)
                    Text("5", style = MaterialTheme.typography.bodySmall)
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                // הליכה בין תחנות בהחלפה
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.ui_425171),
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            text = if (allowWalkingTransfers)
                                stringResource(R.string.ui_867737)
                            else
                                stringResource(R.string.ui_f96aca),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    StandardSwitch(
                        checked = allowWalkingTransfers,
                        onCheckedChange = {
                            allowWalkingTransfers = it
                            settings.allowWalkingTransfers = it
                            onSettingsChanged()
                        }
                    )
                }
            }
        }

        // 2. חלונית נפרדת לזמני המתנה בהחלפה (מינימום + מקסימום מאוחד ללא מתג נפרד)
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = cardBorder,
            elevation = CardDefaults.cardElevation(2.dp)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "זמני המתנה בהחלפה",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )

                Text(
                    text = stringResource(R.string.ui_e2a82e),
                    fontWeight = FontWeight.Medium
                )

                Text(
                    text = stringResource(R.string.ui_18ea1b, minTransferMinutes),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.secondary,
                    fontWeight = FontWeight.Bold
                )

                Slider(
                    value = bufferSliderValue,
                    onValueChange = {
                        bufferSliderValue = it
                        val rounded = it.roundToInt()
                        minTransferMinutes = rounded
                        if (maxTransferWaitMinutes > 0 && maxTransferWaitMinutes < rounded.coerceAtLeast(10)) {
                            maxTransferWaitMinutes = rounded.coerceAtLeast(10)
                        }
                    },
                    onValueChangeFinished = {
                        val rounded = bufferSliderValue.roundToInt()
                        minTransferMinutes = rounded
                        settings.minTransferMinutes = rounded
                        if (maxTransferWaitMinutes > 0 && maxTransferWaitMinutes < rounded.coerceAtLeast(10)) {
                            val clampedMax = rounded.coerceAtLeast(10)
                            maxTransferWaitMinutes = clampedMax
                            settings.maxTransferWaitMinutes = clampedMax
                        }
                        onSettingsChanged()
                    },
                    valueRange = 1f..15f,
                    steps = 13
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(stringResource(R.string.ui_1d6e83), style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.ui_3f0e55), style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.ui_ec48db), style = MaterialTheme.typography.bodySmall)
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                Text(
                    text = stringResource(R.string.ui_f43594),
                    fontWeight = FontWeight.Medium
                )

                Text(
                    text = if (maxTransferWaitMinutes <= 0)
                        stringResource(R.string.ui_ff80a9)
                    else
                        stringResource(R.string.ui_dda155, maxTransferWaitMinutes),
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (maxTransferWaitMinutes <= 0) MaterialTheme.colorScheme.outline
                    else MaterialTheme.colorScheme.secondary,
                    fontWeight = FontWeight.Bold
                )

                Slider(
                    value = maxWaitIndexSlider.coerceIn(0f, maxWaitOptions.lastIndex.toFloat()),
                    onValueChange = { rawIdx ->
                        val idx = rawIdx.roundToInt().coerceIn(0, maxWaitOptions.lastIndex)
                        maxWaitIndexSlider = idx.toFloat()
                        maxTransferWaitMinutes = maxWaitOptions[idx]
                    },
                    onValueChangeFinished = {
                        val idx = maxWaitIndexSlider.roundToInt().coerceIn(0, maxWaitOptions.lastIndex)
                        val chosen = maxWaitOptions[idx]
                        maxTransferWaitMinutes = chosen
                        settings.maxTransferWaitMinutes = chosen
                        onSettingsChanged()
                    },
                    valueRange = 0f..maxWaitOptions.lastIndex.toFloat(),
                    steps = (maxWaitOptions.size - 2).coerceAtLeast(0)
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(stringResource(R.string.ui_67d0cd), style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.ui_44d5d6), style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.ui_49b5bc), style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.ui_456123), style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        // 3. כרטיס אזור מגורים
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = cardBorder,
            elevation = CardDefaults.cardElevation(2.dp)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = stringResource(R.string.ui_b21096),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )

                Text(
                    text = stringResource(R.string.ui_579255),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.08f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.ui_ac72b6),
                                fontSize = 11.5.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = homeCity.ifBlank { stringResource(R.string.ui_7da512) },
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.5.sp,
                                color = if (homeCity.isNotBlank()) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                            )
                        }

                        if (homeCity.isNotBlank()) {
                            TextButton(
                                onClick = {
                                    homeCity = ""
                                    settings.homeCity = ""
                                    onSettingsChanged()
                                }
                            ) {
                                Text(stringResource(R.string.ui_732779), fontSize = 12.sp)
                            }
                        }
                    }
                }

                FilledTonalButton(
                    onClick = {
                        citySearchQuery = ""
                        showCityPickerDialog = true
                    },
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (homeCity.isBlank()) stringResource(R.string.ui_30f5f0) else stringResource(R.string.ui_dc6b6d))
                }
            }
        }

        // 4. כרטיס התראות בנסיעה (הפעלה + סוג התראה + בחירת צליל מובנה מהמכשיר)
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = cardBorder,
            elevation = CardDefaults.cardElevation(2.dp)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = stringResource(R.string.ui_9f819d),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.ui_eb46df),
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            text = stringResource(R.string.ui_45087b),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    StandardSwitch(
                        checked = alightAlertEnabled,
                        onCheckedChange = {
                            alightAlertEnabled = it
                            settings.alightVibrationEnabled = it
                            onSettingsChanged()
                        }
                    )
                }

                AnimatedVisibility(visible = alightAlertEnabled) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                        Text(
                            text = stringResource(R.string.ui_491bca),
                            fontWeight = FontWeight.Medium,
                            fontSize = 13.sp
                        )

                        CompactSegmentedBar(
                            items = AlightAlertType.entries.map { it to it.title },
                            selected = alightAlertType,
                            onSelect = { chosenType ->
                                alightAlertType = chosenType
                                settings.alightAlertType = chosenType
                                onSettingsChanged()
                            }
                        )

                        AnimatedVisibility(visible = alightAlertType != AlightAlertType.VIBRATE) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = stringResource(R.string.ui_726c0a, alightRingtoneTitle),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                FilledTonalButton(
                                    onClick = {
                                        val intent = Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
                                            putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_NOTIFICATION)
                                            putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, "בחר צליל התראה")
                                            putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
                                            putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
                                            val existingUri = alightRingtoneUri.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
                                                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                                            putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, existingUri)
                                        }
                                        ringtonePickerLauncher.launch(intent)
                                    },
                                    shape = RoundedCornerShape(20.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(stringResource(R.string.ui_4ef391), fontSize = 12.5.sp)
                                }
                            }
                        }

                        Text(
                            text = stringResource(R.string.ui_d3fbe1),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.outline
                        )
                    }
                }
            }
        }

        // 5. כרטיס עיצוב ומראה
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = cardBorder,
            elevation = CardDefaults.cardElevation(2.dp)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = stringResource(R.string.ui_d9af15),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )

                Text(
                    text = stringResource(R.string.ui_6add95),
                    fontWeight = FontWeight.Medium,
                    fontSize = 13.sp
                )

                CompactSegmentedBar(
                    items = listOf(
                        AppThemeMode.SYSTEM to stringResource(R.string.ui_01db4c),
                        AppThemeMode.LIGHT to stringResource(R.string.ui_6f05e2),
                        AppThemeMode.DARK to stringResource(R.string.ui_923ee5)
                    ),
                    selected = themeMode,
                    onSelect = { mode ->
                        themeMode = mode
                        settings.themeMode = mode
                        onSettingsChanged()
                    }
                )

                Text(
                    text = stringResource(R.string.ui_999ae2),
                    fontWeight = FontWeight.Medium,
                    fontSize = 13.sp
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    AppColorTheme.entries.forEach { theme ->
                        val isSelected = colorTheme == theme
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier
                                .weight(1f)
                                .clickable {
                                    colorTheme = theme
                                    settings.colorTheme = theme
                                    onSettingsChanged()
                                }
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(CircleShape)
                                    .background(theme.primary)
                                    .border(
                                        width = if (isSelected) 3.dp else 1.dp,
                                        color = if (isSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outlineVariant,
                                        shape = CircleShape
                                    )
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = theme.title,
                                fontSize = 11.sp,
                                lineHeight = 13.sp,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                // צבע רקע כללי של האפליקציה (מחוץ לכרטיסיות)
                Text(
                    text = stringResource(R.string.ui_31e9e9),
                    fontWeight = FontWeight.Medium,
                    fontSize = 13.sp
                )

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    AppBackgroundColor.entries.chunked(4).forEach { rowItems ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            rowItems.forEach { bg ->
                                val isSelected = backgroundColor == bg
                                val swatchColor = if (isDarkNow) {
                                    bg.darkColor ?: colorTheme.backgroundDark
                                } else {
                                    bg.lightColor ?: colorTheme.backgroundLight
                                }
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    modifier = Modifier
                                        .weight(1f)
                                        .clickable {
                                            backgroundColor = bg
                                            settings.backgroundColor = bg
                                            onSettingsChanged()
                                        }
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(38.dp)
                                            .clip(CircleShape)
                                            .background(swatchColor)
                                            .border(
                                                width = if (isSelected) 3.dp else 1.dp,
                                                color = if (isSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outlineVariant,
                                                shape = CircleShape
                                            )
                                    )
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = bg.title,
                                        fontSize = 11.sp,
                                        lineHeight = 13.sp,
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                        textAlign = TextAlign.Center
                                    )
                                }
                            }
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                // בחירת גודל טקסט (ברירת מחדל = גודל המכשיר)
                Text(
                    text = stringResource(R.string.ui_9e3401),
                    fontWeight = FontWeight.Medium,
                    fontSize = 13.sp
                )

                CompactFontScaleSegmentedBar(
                    selected = fontScale,
                    onSelect = { scaleItem ->
                        fontScale = scaleItem
                        settings.fontScale = scaleItem
                        onSettingsChanged()
                    }
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                // צפיפות תצוגה
                Text(
                    text = stringResource(R.string.ui_4f490b),
                    fontWeight = FontWeight.Medium,
                    fontSize = 13.sp
                )

                CompactSegmentedBar(
                    items = AppDensityMode.entries.map { it to it.title },
                    selected = densityMode,
                    onSelect = { mode ->
                        densityMode = mode
                        settings.densityMode = mode
                        onSettingsChanged()
                    }
                )

                // ניגודיות גבוהה לקריאה בשמש
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.ui_a54d53),
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            text = stringResource(R.string.ui_4f8da6),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    StandardSwitch(
                        checked = highContrastMode,
                        onCheckedChange = {
                            highContrastMode = it
                            settings.highContrastMode = it
                            onSettingsChanged()
                        }
                    )
                }
            }
        }

        // 6. כרטיס אודות ורישיונות
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = cardBorder,
            elevation = CardDefaults.cardElevation(2.dp)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = stringResource(R.string.ui_e180b7),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = stringResource(R.string.ui_9f38e4),
                    fontWeight = FontWeight.Medium,
                    fontSize = 13.sp
                )
                Text(
                    text = stringResource(R.string.ui_45eaf1),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FilledTonalButton(
                    onClick = { showLicensesDialog = true },
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(R.string.ui_e8d640), fontSize = 12.sp)
                }
            }
        }

        OutlinedButton(
            onClick = onBack,
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(stringResource(R.string.ui_55a91f))
        }
    }
}