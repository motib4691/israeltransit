package il.co.israeltransit.offline.maps

import androidx.compose.ui.res.stringResource
import il.co.israeltransit.offline.R

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import il.co.israeltransit.offline.TransitSettings
import il.co.israeltransit.offline.database.TransitRepository
import il.co.israeltransit.offline.ui.OperatorTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val FALLBACK_CITY_COORDS = mapOf(
    "ירושלים" to (31.7683 to 35.2137),
    "תלאביביפו" to (32.0853 to 34.7818),
    "תלאביב" to (32.0853 to 34.7818),
    "חיפה" to (32.7940 to 34.9896),
    "ראשוןלציון" to (31.9730 to 34.7925),
    "פתחתקווה" to (32.0840 to 34.8878),
    "אשדוד" to (31.8044 to 34.6553),
    "נתניה" to (32.3215 to 34.8532),
    "בניברק" to (32.0833 to 34.8333),
    "בארשבע" to (31.2530 to 34.7915),
    "חולון" to (32.0158 to 34.7874),
    "רמתגן" to (32.0684 to 34.8248),
    "אשקלון" to (31.6688 to 34.5743),
    "רחובות" to (31.8928 to 34.8113),
    "בתים" to (32.0167 to 34.7500),
    "ביתשמש" to (31.7470 to 34.9881),
    "כפרסבא" to (32.1750 to 34.9069),
    "הרצליה" to (32.1663 to 34.8432),
    "חדרה" to (32.4340 to 34.9197),
    "מודיעיןמכביםרעות" to (31.8903 to 35.0104),
    "רעננה" to (32.1848 to 34.8708),
    "הודהשרון" to (32.1500 to 34.8833),
    "רמתהשרון" to (32.1461 to 34.8394),
    "גבעתיים" to (32.0722 to 34.8125),
    "ראשהעין" to (32.0956 to 34.9566),
    "לוד" to (31.9514 to 34.8953),
    "רמלה" to (31.9292 to 34.8656),
    "יבנה" to (31.8781 to 34.7398),
    "נסציונה" to (31.9308 to 34.7987),
    "מודיעיןעילית" to (31.9328 to 35.0442),
    "ביתרעילית" to (31.6978 to 35.1158),
    "אלעד" to (32.0522 to 34.9511),
    "מעלהאדומים" to (31.7753 to 35.2981),
    "נצרת" to (32.6996 to 35.3035),
    "נוףהגליל" to (32.7081 to 35.3247),
    "עפולה" to (32.6075 to 35.2897),
    "טבריה" to (32.7922 to 35.5312),
    "צפת" to (32.9646 to 35.4960),
    "כרמיאל" to (32.9136 to 35.2961),
    "עכו" to (32.9278 to 35.0839),
    "נהריה" to (33.0058 to 35.0942),
    "קרייתשמונה" to (33.2073 to 35.5721),
    "קרייתגת" to (31.6100 to 34.7642),
    "קרייתאתא" to (32.8058 to 35.1044),
    "קרייתמוצקין" to (32.8381 to 35.0772),
    "קרייתביאליק" to (32.8275 to 35.0858),
    "קרייתים" to (32.8492 to 35.0689),
    "נתיבות" to (31.4222 to 34.5889),
    "אופקים" to (31.3144 to 34.6203),
    "שדרות" to (31.5250 to 34.5969),
    "דימונה" to (31.0694 to 35.0333),
    "ערד" to (31.2589 to 35.2128),
    "אילת" to (29.5577 to 34.9519)
)

@Composable
fun OfflineMapScreen(
    onBack: () -> Unit,
    onOpenStopDetails: ((TransitRepository.TransitStop) -> Unit)? = null,
    onPlanRouteFrom: ((TransitRepository.TransitStop) -> Unit)? = null,
    onPlanRouteTo: ((TransitRepository.TransitStop) -> Unit)? = null,
    onPlanRouteWithEndpoints: ((TransitRepository.TransitStop, TransitRepository.TransitStop) -> Unit)? = null
) {
    val context = LocalContext.current
    val mapStorage = remember(context) { OfflineMapStorage(context) }
    val addressRepository = remember(context) { AddressSearchRepository(context) }
    val homeCity = remember(context) { TransitSettings(context).homeCity.trim() }

    var mapErrorMessage by remember { mutableStateOf<String?>(null) }
    var initialLat by remember { mutableDoubleStateOf(31.7683) }
    var initialLon by remember { mutableDoubleStateOf(35.2137) }
    var initialZoom by remember { mutableDoubleStateOf(12.0) }
    var isResolvingHomeCity by remember(homeCity) { mutableStateOf(homeCity.isNotEmpty()) }

    LaunchedEffect(homeCity) {
        if (homeCity.isEmpty()) {
            initialLat = 31.7683
            initialLon = 35.2137
            initialZoom = 12.0
            isResolvingHomeCity = false
            return@LaunchedEffect
        }

        val resolved = withContext(Dispatchers.IO) {
            val normHome = OperatorTheme.normalizeHebrew(homeCity)
            val cities = addressRepository.getCitiesWithCoordinates(2000)
            val dbMatch = cities.firstOrNull {
                OperatorTheme.normalizeHebrew(it.title) == normHome
            } ?: cities.firstOrNull {
                TransitRepository.citiesMatch(it.title, homeCity)
            }

            if (dbMatch != null) {
                Triple(dbMatch.latitude, dbMatch.longitude, 13.0)
            } else {
                val fallback = FALLBACK_CITY_COORDS[normHome]
                if (fallback != null) {
                    Triple(fallback.first, fallback.second, 13.0)
                } else {
                    null
                }
            }
        }

        if (resolved != null) {
            initialLat = resolved.first
            initialLon = resolved.second
            initialZoom = resolved.third
        }
        isResolvingHomeCity = false
    }

    if (!mapStorage.isMapAvailable()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Card(
                modifier = Modifier.padding(24.dp),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(20.dp)
                ) {
                    Text(
                        text = stringResource(R.string.ui_1ea81d),
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.ui_d15082),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    Button(onClick = onBack, shape = RoundedCornerShape(20.dp)) {
                        Text(stringResource(R.string.ui_55a91f))
                    }
                }
            }
        }
        return
    }

    if (isResolvingHomeCity) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }

    Box(modifier = Modifier.fillMaxSize()) {
        TransitMapScreen(
            pmtilesFile = mapStorage.getActiveMapFile(),
            modifier = Modifier.fillMaxSize(),
            initialLatitude = initialLat,
            initialLongitude = initialLon,
            initialZoom = initialZoom,
            onPlanRouteFrom = onPlanRouteFrom,
            onPlanRouteTo = onPlanRouteTo,
            onPlanRouteWithEndpoints = onPlanRouteWithEndpoints,
            onOpenStopDetails = onOpenStopDetails,
            onBack = onBack,
            showSearchBar = true,
            onError = { error ->
                mapErrorMessage = error
            }
        )

        mapErrorMessage?.let { errorMsg ->
            Card(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(16.dp),
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer
                )
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = errorMsg,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = { mapErrorMessage = null }) {
                        Text(stringResource(R.string.ui_39d88b))
                    }
                }
            }
        }
    }
}
