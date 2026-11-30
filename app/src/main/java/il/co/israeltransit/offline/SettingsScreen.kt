package il.co.israeltransit.offline

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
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
    var maxTransferWaitEnabled by remember { mutableStateOf(settings.maxTransferWaitEnabled) }
    var maxTransferWaitMinutes by remember { mutableIntStateOf(settings.maxTransferWaitMinutes) }
    var allowWalkingTransfers by remember { mutableStateOf(settings.allowWalkingTransfers) }
    var transitMode by remember { mutableStateOf(settings.transitModePreference) }
    var routeSortPreference by remember { mutableStateOf(settings.routeSortPreference) }

    var homeCity by remember { mutableStateOf(settings.homeCity) }
    var alightVibration by remember { mutableStateOf(settings.alightVibrationEnabled) }

    var themeMode by remember { mutableStateOf(settings.themeMode) }
    var colorTheme by remember { mutableStateOf(settings.colorTheme) }
    var accentColor by remember { mutableStateOf(settings.accentColor) }
    var fontScale by remember { mutableStateOf(settings.fontScale) }
    var highContrastMode by remember { mutableStateOf(settings.highContrastMode) }
    var densityMode by remember { mutableStateOf(settings.densityMode) }

    var transferSliderValue by remember { mutableFloatStateOf(maxTransfers.toFloat()) }
    var bufferSliderValue by remember { mutableFloatStateOf(minTransferMinutes.toFloat()) }
    var maxWaitSliderValue by remember { mutableFloatStateOf(maxTransferWaitMinutes.toFloat()) }

    var showLicensesDialog by remember { mutableStateOf(false) }
    var showCityPickerDialog by remember { mutableStateOf(false) }
    var citySearchQuery by remember { mutableStateOf("") }
    var availableCities by remember { mutableStateOf(FALLBACK_ISRAEL_CITIES) }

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

        Text(
            text = stringResource(R.string.ui_9bf280),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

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

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        TransitModePreference.ALL to "כל האמצעים",
                        TransitModePreference.PREFER_TRAIN to "העדפת רכבת",
                        TransitModePreference.BUS_ONLY to "אוטובוסים בלבד"
                    ).forEach { (mode, label) ->
                        FilterChip(
                            selected = transitMode == mode,
                            onClick = {
                                transitMode = mode
                                settings.transitModePreference = mode
                                onSettingsChanged()
                            },
                            label = {
                                Text(
                                    text = label,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            },
                            shape = RoundedCornerShape(20.dp)
                        )
                    }
                }

                Text(
                    text = stringResource(R.string.ui_d406f3),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                // סדר הצגת תוצאות המסלול
                Text(
                    text = "סדר הצגת תוצאות המסלול",
                    fontWeight = FontWeight.Medium,
                    fontSize = 13.sp
                )

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    RouteSortPreference.entries.forEach { pref ->
                        FilterChip(
                            selected = routeSortPreference == pref,
                            onClick = {
                                routeSortPreference = pref
                                settings.routeSortPreference = pref
                                onSettingsChanged()
                            },
                            label = {
                                Text(
                                    text = pref.title,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            },
                            shape = RoundedCornerShape(20.dp)
                        )
                    }
                }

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

                // מרווח ביטחון מינימלי להחלפה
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
                        if (maxTransferWaitMinutes < rounded.coerceAtLeast(10)) {
                            maxTransferWaitMinutes = rounded.coerceAtLeast(10)
                            maxWaitSliderValue = maxTransferWaitMinutes.toFloat()
                        }
                    },
                    onValueChangeFinished = {
                        val rounded = bufferSliderValue.roundToInt()
                        minTransferMinutes = rounded
                        settings.minTransferMinutes = rounded
                        if (settings.maxTransferWaitMinutes < rounded.coerceAtLeast(10)) {
                            val clampedMax = rounded.coerceAtLeast(10)
                            maxTransferWaitMinutes = clampedMax
                            maxWaitSliderValue = clampedMax.toFloat()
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

                // זמן המתנה מקסימלי אופציונלי בהחלפה (באותו עיצוב של המינימום)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "הגבלת זמן המתנה מקסימלי בהחלפה",
                            fontWeight = FontWeight.Medium,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            text = if (maxTransferWaitEnabled)
                                "מסננים החלפות עם המתנה ארוכה מדי"
                            else
                                "כבוי (אופציונלי — ללא הגבלת מקסימום)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    Switch(
                        checked = maxTransferWaitEnabled,
                        onCheckedChange = {
                            maxTransferWaitEnabled = it
                            settings.maxTransferWaitEnabled = it
                            onSettingsChanged()
                        }
                    )
                }

                AnimatedVisibility(visible = maxTransferWaitEnabled) {
                    val minAllowedMax = minTransferMinutes.coerceAtLeast(10)
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "מקסימום זמן המתנה בהחלפה:",
                            fontWeight = FontWeight.Medium
                        )

                        Text(
                            text = "עד $maxTransferWaitMinutes דקות המתנה",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.secondary,
                            fontWeight = FontWeight.Bold
                        )

                        Slider(
                            value = maxWaitSliderValue.coerceIn(minAllowedMax.toFloat(), 90f),
                            onValueChange = {
                                maxWaitSliderValue = it
                                maxTransferWaitMinutes = it.roundToInt().coerceIn(minAllowedMax, 90)
                            },
                            onValueChangeFinished = {
                                val rounded = maxWaitSliderValue.roundToInt().coerceIn(minAllowedMax, 90)
                                maxTransferWaitMinutes = rounded
                                maxWaitSliderValue = rounded.toFloat()
                                settings.maxTransferWaitMinutes = rounded
                                onSettingsChanged()
                            },
                            valueRange = minAllowedMax.toFloat()..90f,
                            steps = ((90 - minAllowedMax) / 5 - 1).coerceAtLeast(0)
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("$minAllowedMax דקות", style = MaterialTheme.typography.bodySmall)
                            Text("45 דקות", style = MaterialTheme.typography.bodySmall)
                            Text("90 דקות", style = MaterialTheme.typography.bodySmall)
                        }
                    }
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

                    Switch(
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

        // 2. כרטיס אזור מגורים (מוצב מיד אחרי תכנון מסלול והעדפות)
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
                    text = "אזור מגורים",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )

                Text(
                    text = "בחירת עיר מגורים מקדמת את התחנות, הרחובות והקווים מהעיר שלך לראש רשימת תוצאות החיפוש, מבלי להסתיר אף תוצאה אחרת.",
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
                                text = "עיר מגורים נוכחית:",
                                fontSize = 11.5.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = homeCity.ifBlank { "לא נבחרה עיר מגורים" },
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
                                Text("נקה", fontSize = 12.sp)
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
                    Text(if (homeCity.isBlank()) "בחר עיר מגורים" else "שנה עיר מגורים")
                }
            }
        }

        // 3. כרטיס התראות בנסיעה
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
                    text = "התראות בנסיעה",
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
                            text = stringResource(R.string.ui_f8e200),
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            text = stringResource(R.string.ui_7c3a2d),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    Switch(
                        checked = alightVibration,
                        onCheckedChange = {
                            alightVibration = it
                            settings.alightVibrationEnabled = it
                            onSettingsChanged()
                        }
                    )
                }
            }
        }

        // 4. כרטיס עיצוב ומראה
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

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        AppThemeMode.SYSTEM to stringResource(R.string.ui_01db4c),
                        AppThemeMode.LIGHT to stringResource(R.string.ui_6f05e2),
                        AppThemeMode.DARK to stringResource(R.string.ui_923ee5)
                    ).forEach { (mode, label) ->
                        FilterChip(
                            selected = themeMode == mode,
                            onClick = {
                                themeMode = mode
                                settings.themeMode = mode
                                onSettingsChanged()
                            },
                            label = {
                                Text(
                                    text = label,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            },
                            shape = RoundedCornerShape(20.dp)
                        )
                    }
                }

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
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                            )
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                // הפרדת צבע הדגשות וכיתובים משני מצבע הממשק הראשי
                Text(
                    text = "צבע הדגשות וכיתובים (משני)",
                    fontWeight = FontWeight.Medium,
                    fontSize = 13.sp
                )

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    AppAccentColor.entries.forEach { accent ->
                        val swatch = accent.color ?: colorTheme.secondary
                        FilterChip(
                            selected = accentColor == accent,
                            onClick = {
                                accentColor = accent
                                settings.accentColor = accent
                                onSettingsChanged()
                            },
                            leadingIcon = {
                                Box(
                                    modifier = Modifier
                                        .size(12.dp)
                                        .clip(CircleShape)
                                        .background(swatch)
                                )
                            },
                            label = {
                                Text(
                                    text = accent.title,
                                    fontSize = 11.5.sp,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            },
                            shape = RoundedCornerShape(20.dp)
                        )
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                // בחירת גודל טקסט (ברירת מחדל = גודל המכשיר)
                Text(
                    text = "גודל טקסט",
                    fontWeight = FontWeight.Medium,
                    fontSize = 13.sp
                )

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    AppFontScale.entries.forEach { scaleItem ->
                        FilterChip(
                            selected = fontScale == scaleItem,
                            onClick = {
                                fontScale = scaleItem
                                settings.fontScale = scaleItem
                                onSettingsChanged()
                            },
                            label = {
                                Text(
                                    text = scaleItem.title,
                                    fontSize = 11.5.sp,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            },
                            shape = RoundedCornerShape(20.dp)
                        )
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                // צפיפות תצוגה
                Text(
                    text = "צפיפות תצוגה בכרטיסיות",
                    fontWeight = FontWeight.Medium,
                    fontSize = 13.sp
                )

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    AppDensityMode.entries.forEach { mode ->
                        FilterChip(
                            selected = densityMode == mode,
                            onClick = {
                                densityMode = mode
                                settings.densityMode = mode
                                onSettingsChanged()
                            },
                            label = {
                                Text(
                                    text = mode.title,
                                    fontSize = 11.5.sp,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            },
                            shape = RoundedCornerShape(20.dp)
                        )
                    }
                }

                // ניגודיות גבוהה לקריאה בשמש
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "מצב ניגודיות גבוהה",
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            text = "מחדד מסגרות וניגודיות לקריאה נוחה באור יום חזק",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    Switch(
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

        // 5. כרטיס אודות ורישיונות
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
