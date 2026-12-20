package il.co.israeltransit.offline

import android.app.Activity
import android.content.Intent
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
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
import androidx.compose.ui.res.pluralStringResource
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
    @StringRes val titleRes: Int,
    @StringRes val licenseRes: Int,
    @StringRes val descriptionRes: Int
)

private val APP_CREDITS_AND_LICENSES = listOf(
    CreditEntry(
        titleRes = R.string.credit_osm_title,
        licenseRes = R.string.credit_osm_license,
        descriptionRes = R.string.credit_osm_desc
    ),
    CreditEntry(
        titleRes = R.string.credit_gtfs_title,
        licenseRes = R.string.credit_gtfs_license,
        descriptionRes = R.string.credit_gtfs_desc
    ),
    CreditEntry(
        titleRes = R.string.credit_operators_title,
        licenseRes = R.string.credit_operators_license,
        descriptionRes = R.string.credit_operators_desc
    ),
    CreditEntry(
        titleRes = R.string.credit_maplibre_title,
        licenseRes = R.string.credit_maplibre_license,
        descriptionRes = R.string.credit_maplibre_desc
    ),
    CreditEntry(
        titleRes = R.string.credit_pmtiles_title,
        licenseRes = R.string.credit_pmtiles_license,
        descriptionRes = R.string.credit_pmtiles_desc
    ),
    CreditEntry(
        titleRes = R.string.credit_graphhopper_title,
        licenseRes = R.string.credit_graphhopper_license,
        descriptionRes = R.string.credit_graphhopper_desc
    ),
    CreditEntry(
        titleRes = R.string.credit_fonts_title,
        licenseRes = R.string.credit_fonts_license,
        descriptionRes = R.string.credit_fonts_desc
    ),
    CreditEntry(
        titleRes = R.string.credit_androidx_title,
        licenseRes = R.string.credit_androidx_license,
        descriptionRes = R.string.credit_androidx_desc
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

private fun normalizeCityLookupKey(name: String): String {
    return name.replace("[\"'״׳\\-–\\s]".toRegex(), "").trim().lowercase()
}

private val ISRAEL_CITY_ENGLISH_BY_NORM = mapOf(
    "ירושלים" to "Jerusalem",
    "תלאביביפו" to "Tel Aviv-Yafo",
    "תלאביב" to "Tel Aviv",
    "חיפה" to "Haifa",
    "ראשוןלציון" to "Rishon LeZion",
    "פתחתקווה" to "Petah Tikva",
    "פתחתקוה" to "Petah Tikva",
    "אשדוד" to "Ashdod",
    "נתניה" to "Netanya",
    "בניברק" to "Bnei Brak",
    "בארשבע" to "Be'er Sheva",
    "חולון" to "Holon",
    "רמתגן" to "Ramat Gan",
    "אשקלון" to "Ashkelon",
    "רחובות" to "Rehovot",
    "בתים" to "Bat Yam",
    "ביתשמש" to "Beit Shemesh",
    "כפרסבא" to "Kfar Saba",
    "הרצליה" to "Herzliya",
    "חדרה" to "Hadera",
    "מודיעיןמכביםרעות" to "Modi'in-Maccabim-Re'ut",
    "מודיעין" to "Modi'in",
    "רעננה" to "Ra'anana",
    "הודהשרון" to "Hod HaSharon",
    "רמתהשרון" to "Ramat HaSharon",
    "גבעתיים" to "Givatayim",
    "ראשהעין" to "Rosh HaAyin",
    "לוד" to "Lod",
    "רמלה" to "Ramla",
    "יבנה" to "Yavne",
    "נסציונה" to "Ness Ziona",
    "מודיעיןעילית" to "Modi'in Illit",
    "ביתרעילית" to "Beitar Illit",
    "אלעד" to "El'ad",
    "מעלהאדומים" to "Ma'ale Adumim",
    "נצרת" to "Nazareth",
    "נוףהגליל" to "Nof HaGalil",
    "נצרתעילית" to "Nof HaGalil",
    "עפולה" to "Afula",
    "טבריה" to "Tiberias",
    "צפת" to "Safed",
    "כרמיאל" to "Karmiel",
    "עכו" to "Acre (Akko)",
    "נהריה" to "Nahariya",
    "קרייתשמונה" to "Kiryat Shmona",
    "קריתשמונה" to "Kiryat Shmona",
    "קרייתגת" to "Kiryat Gat",
    "קריתגת" to "Kiryat Gat",
    "קרייתאתא" to "Kiryat Ata",
    "קריתאתא" to "Kiryat Ata",
    "קרייתמוצקין" to "Kiryat Motzkin",
    "קריתמוצקין" to "Kiryat Motzkin",
    "קרייתביאליק" to "Kiryat Bialik",
    "קריתביאליק" to "Kiryat Bialik",
    "קרייתים" to "Kiryat Yam",
    "קריתים" to "Kiryat Yam",
    "נתיבות" to "Netivot",
    "אופקים" to "Ofakim",
    "שדרות" to "Sderot",
    "דימונה" to "Dimona",
    "ערד" to "Arad",
    "אילת" to "Eilat",
    "עראבה" to "Arraba",
    "טמרה" to "Tamra",
    "שפרעם" to "Shefar'am",
    "אוםאלפחם" to "Umm al-Fahm",
    "רהט" to "Rahat",
    "טייבה" to "Tayibe",
    "קלנסווה" to "Qalansawe",
    "באקהאלגרבייה" to "Baqa al-Gharbiyye",
    "מבשרתציון" to "Mevaseret Zion",
    "גבעתשמואל" to "Giv'at Shmuel",
    "יהודמונוסון" to "Yehud-Monosson",
    "יהוד" to "Yehud",
    "אוריהודה" to "Or Yehuda",
    "קרייתאונו" to "Kiryat Ono",
    "קריתאונו" to "Kiryat Ono",
    "נשר" to "Nesher",
    "מגדלהעמק" to "Migdal HaEmek",
    "יקנעםעילית" to "Yokneam Illit",
    "אריאל" to "Ariel",
    "ביתשאן" to "Beit She'an",
    "מעלותתרשיחא" to "Ma'alot-Tarshiha",
    "טירתכרמל" to "Tirat Carmel",
    "אורעקיבא" to "Or Akiva",
    "קרייתמלאכי" to "Kiryat Malakhi",
    "קריתמלאכי" to "Kiryat Malakhi",
    "שוהם" to "Shoham",
    "גדרה" to "Gedera",
    "גניתקווה" to "Ganei Tikva",
    "בנימינהגבעתעדה" to "Binyamina-Giv'at Ada",
    "זכרוןיעקב" to "Zikhron Ya'akov",
    "קדימהצורן" to "Kadima-Zoran",
    "ירוחם" to "Yeruham",
    "מצפהרמון" to "Mitzpe Ramon"
)

private fun formatCityForDisplay(city: String, isEnglish: Boolean): String {
    if (!isEnglish) return city
    val englishName = ISRAEL_CITY_ENGLISH_BY_NORM[normalizeCityLookupKey(city)]
    return if (englishName != null) "$englishName ($city)" else city
}

private fun cityMatchesQuery(city: String, query: String): Boolean {
    if (city.contains(query, ignoreCase = true)) return true
    val englishName = ISRAEL_CITY_ENGLISH_BY_NORM[normalizeCityLookupKey(city)] ?: return false
    return englishName.contains(query, ignoreCase = true)
}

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
                    text = stringResource(defaultOption.titleRes),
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
                            text = stringResource(scaleItem.titleRes),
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

    var appLanguage by remember { mutableStateOf(settings.appLanguage) }
    val isEnglish = appLanguage == AppLanguage.ENGLISH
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
                } ?: context.getString(R.string.settings_custom_alert_sound)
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
            else availableCities.filter { cityMatchesQuery(it, q) }
        }

        AlertDialog(
            onDismissRequest = { showCityPickerDialog = false },
            title = {
                Text(
                    text = stringResource(R.string.settings_pick_home_city_title),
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
                        placeholder = { Text(stringResource(R.string.settings_pick_home_city_placeholder)) },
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
                                    text = stringResource(R.string.settings_no_preferred_city),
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
                                    text = formatCityForDisplay(city, isEnglish),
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
                                text = stringResource(item.titleRes),
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = stringResource(item.licenseRes),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = stringResource(item.descriptionRes),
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

        // 0. כרטיס בחירת שפה (נפרד ובעיצוב תואם לשאר הבוררים)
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
                    text = stringResource(R.string.settings_language_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )

                Text(
                    text = stringResource(R.string.settings_language_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                CompactSegmentedBar(
                    items = AppLanguage.entries.map { it to stringResource(it.titleRes) },
                    selected = appLanguage,
                    onSelect = { lang ->
                        appLanguage = lang
                        settings.appLanguage = lang
                        onSettingsChanged()
                    }
                )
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
                        TransitModePreference.ALL to stringResource(R.string.settings_transit_mode_all),
                        TransitModePreference.PREFER_TRAIN to stringResource(R.string.settings_transit_mode_prefer_train),
                        TransitModePreference.BUS_ONLY to stringResource(R.string.settings_transit_mode_bus_only)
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
                    text = stringResource(R.string.settings_route_sort_order),
                    fontWeight = FontWeight.Medium,
                    fontSize = 13.sp
                )

                CompactSegmentedTwoRowGrid(
                    items = RouteSortPreference.entries.map { it to stringResource(it.titleRes) },
                    selected = routeSortPreference,
                    onSelect = { pref ->
                        routeSortPreference = pref
                        settings.routeSortPreference = pref
                        onSettingsChanged()
                    }
                )

                Text(
                    text = stringResource(routeSortPreference.descriptionRes),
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
                    else pluralStringResource(R.plurals.settings_max_transfers_up_to, maxTransfers, maxTransfers),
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
                    text = stringResource(R.string.settings_transfer_wait_times_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )

                Text(
                    text = stringResource(R.string.ui_e2a82e),
                    fontWeight = FontWeight.Medium
                )

                Text(
                    text = pluralStringResource(
                        R.plurals.settings_min_transfer_wait_minutes,
                        minTransferMinutes,
                        minTransferMinutes
                    ),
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
                        val minWaitStep = ((rounded.coerceAtLeast(10) + 4) / 5) * 5
                        if (maxTransferWaitMinutes > 0 && maxTransferWaitMinutes < minWaitStep) {
                            maxTransferWaitMinutes = minWaitStep
                        }
                    },
                    onValueChangeFinished = {
                        val rounded = bufferSliderValue.roundToInt()
                        minTransferMinutes = rounded
                        settings.minTransferMinutes = rounded
                        val minWaitStep = ((rounded.coerceAtLeast(10) + 4) / 5) * 5
                        if (maxTransferWaitMinutes > 0 && maxTransferWaitMinutes < minWaitStep) {
                            maxTransferWaitMinutes = minWaitStep
                            settings.maxTransferWaitMinutes = minWaitStep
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
                    text = stringResource(R.string.settings_max_transfer_wait_label),
                    fontWeight = FontWeight.Medium
                )

                Text(
                    text = if (maxTransferWaitMinutes <= 0)
                        stringResource(R.string.settings_max_transfer_wait_off)
                    else
                        stringResource(R.string.settings_max_transfer_wait_up_to, maxTransferWaitMinutes),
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
                    Text(stringResource(R.string.settings_off), style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.settings_30_min), style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.settings_60_min), style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.settings_90_min), style = MaterialTheme.typography.bodySmall)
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
                    text = stringResource(R.string.settings_home_city_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )

                Text(
                    text = stringResource(R.string.settings_home_city_desc),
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
                                text = stringResource(R.string.settings_current_home_city),
                                fontSize = 11.5.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = if (homeCity.isBlank()) {
                                    stringResource(R.string.settings_no_home_city_selected)
                                } else {
                                    formatCityForDisplay(homeCity, isEnglish)
                                },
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
                                Text(stringResource(R.string.common_clear), fontSize = 12.sp)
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
                    Text(
                        if (homeCity.isBlank()) stringResource(R.string.settings_choose_home_city)
                        else stringResource(R.string.settings_change_home_city)
                    )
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
                    text = stringResource(R.string.settings_trip_alerts_title),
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
                            text = stringResource(R.string.settings_alight_alert_title),
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            text = stringResource(R.string.settings_alight_alert_desc),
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
                            text = stringResource(R.string.settings_alert_type_label),
                            fontWeight = FontWeight.Medium,
                            fontSize = 13.sp
                        )

                        CompactSegmentedBar(
                            items = AlightAlertType.entries.map { it to stringResource(it.titleRes) },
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
                                    text = stringResource(R.string.settings_selected_ringtone, alightRingtoneTitle),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                FilledTonalButton(
                                    onClick = {
                                        val intent = Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
                                            putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_NOTIFICATION)
                                            putExtra(
                                                RingtoneManager.EXTRA_RINGTONE_TITLE,
                                                context.getString(R.string.settings_choose_ringtone_dialog_title)
                                            )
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
                                    Text(stringResource(R.string.settings_choose_ringtone_btn), fontSize = 12.5.sp)
                                }
                            }
                        }

                        Text(
                            text = stringResource(R.string.settings_alert_future_note),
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
                                text = stringResource(theme.titleRes),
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
                    text = stringResource(R.string.settings_app_background_color_label),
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
                                        text = stringResource(bg.titleRes),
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
                    text = stringResource(R.string.settings_font_scale_label),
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
                    text = stringResource(R.string.settings_density_label),
                    fontWeight = FontWeight.Medium,
                    fontSize = 13.sp
                )

                CompactSegmentedBar(
                    items = AppDensityMode.entries.map { it to stringResource(it.titleRes) },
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
                            text = stringResource(R.string.settings_high_contrast_title),
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            text = stringResource(R.string.settings_high_contrast_desc),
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
