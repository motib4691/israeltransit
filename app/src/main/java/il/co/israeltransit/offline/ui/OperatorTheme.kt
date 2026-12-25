// app/src/main/java/il/co/israeltransit/offline/ui/OperatorTheme.kt
package il.co.israeltransit.offline.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import il.co.israeltransit.offline.R
import il.co.israeltransit.offline.database.TransitRepository
import java.util.concurrent.ConcurrentHashMap

data class OperatorFilterOption(
    val dbFilter: String,
    @StringRes val labelRes: Int
)

object OperatorTheme {

    const val ICON_ROUTE_FROM = "📍"
    const val ICON_ROUTE_TO = "🏁"

    val COLOR_FROM_PREFIX = Color(0xFF2E7D32)
    val COLOR_TO_PREFIX = Color(0xFFC62828)

    internal val drawableIdCache = ConcurrentHashMap<String, Int>()

    /**
     * רשימת כל מפעילי התחבורה הציבורית בישראל לבחירה מהירה בסינון
     */
    val ALL_OPERATORS = listOf(
        OperatorFilterOption("אגד", R.string.op_egged),
        OperatorFilterOption("דרך אגד", R.string.op_derech_egged),
        OperatorFilterOption("דן", R.string.op_dan),
        OperatorFilterOption("מטרופולין", R.string.op_metropoline),
        OperatorFilterOption("קווים", R.string.op_kavim),
        OperatorFilterOption("אלקטרה אפיקים", R.string.op_electra_afikim),
        OperatorFilterOption("סופרבוס", R.string.op_superbus),
        OperatorFilterOption("תנופה", R.string.op_tnufa),
        OperatorFilterOption("אקסטרה", R.string.op_extra),
        OperatorFilterOption("רכבת ישראל", R.string.op_israel_railways),
        OperatorFilterOption("כפיר", R.string.op_kfir),
        OperatorFilterOption("תבל", R.string.op_dankal),
        OperatorFilterOption("דן בדרום", R.string.op_dan_darom),
        OperatorFilterOption("דן באר שבע", R.string.op_dan_beersheba),
        OperatorFilterOption("בית שמש אקספרס", R.string.op_beit_shemesh_express),
        OperatorFilterOption("נתיב אקספרס", R.string.op_nateev_express),
        OperatorFilterOption("גלים", R.string.op_galim),
        OperatorFilterOption("ש.א.מ", R.string.op_sham_nazareth),
        OperatorFilterOption("נסיעות ותיירות", R.string.op_nazareth_tourism)
    )

    fun getOperatorColor(agencyName: String): Color {
        val name = agencyName.trim()
        return when {
            name.contains("דרך אגד") -> Color(0xFF2E7D32)
            name.contains("אגד") -> Color(0xFF1B5E20)
            name.contains("תבל") || name.contains("דנקל") -> Color(0xFF00695C)
            name.contains("דן בדרום") || name.contains("דן באר שבע") -> Color(0xFF1976D2)
            name.contains("דן") && !name.contains("בדרום") && !name.contains("באר שבע") -> Color(0xFF0D47A1)
            name.contains("קווים") -> Color(0xFF0277BD)
            name.contains("מטרופולין") -> Color(0xFFE65100)
            name.contains("סופרבוס") -> Color(0xFF00838F)
            name.contains("אלקטרה") || name.contains("אפיקים") -> Color(0xFF6A1B9A)
            name.contains("תנופה") -> Color(0xFFF57F17)
            name.contains("אקסטרה") || name.contains("extra", ignoreCase = true) -> Color(0xFFC2185B)
            name.contains("רכבת ישראל") -> Color(0xFF01579B)
            name.contains("כפיר") || name.contains("הקלה בירושלים") -> Color(0xFFB71C1C)
            name.contains("בית שמש") -> Color(0xFF880E4F)
            name.contains("נתיב אקספרס") -> Color(0xFF37474F)
            name.contains("גלים") -> Color(0xFF0097A7)
            name.contains("ש.א.מ") || name.contains("ש.א.מ.") -> Color(0xFF5D4037)
            name.contains("נסיעות ותיירות") -> Color(0xFF455A64)
            name.contains("ג'י-בי") || name.contains("גי בי") || name.contains("גי.בי") || name.contains("gb", ignoreCase = true) -> Color(0xFF512DA8)
            name.contains("כרמלית") -> Color(0xFFD84315)
            name.contains("רכבלית") || name.contains("כבל אקספרס") -> Color(0xFF303F9F)
            name.contains("גולן") -> Color(0xFF33691E)
            else -> Color(0xFF1E5B94)
        }
    }

    fun getOperatorDrawableName(agencyName: String): String? {
        val name = agencyName.trim()
        return when {
            name.contains("דרך אגד") -> "op_derech_egged"
            name.contains("אגד") -> "op_egged"
            name.contains("תבל") || name.contains("דנקל") -> "op_dankal"
            name.contains("דן בדרום") -> "op_dan_darom"
            name.contains("דן באר שבע") -> "op_dan_beersheba"
            name.contains("דן") -> "op_dan"
            name.contains("מטרופולין") -> "op_metropoline"
            name.contains("קווים") -> "op_kavim"
            name.contains("סופרבוס") -> "op_superbus"
            name.contains("אלקטרה") || name.contains("אפיקים") -> "op_electra_afikim"
            name.contains("תנופה") -> "op_tnufa"
            name.contains("אקסטרה") || name.contains("extra", ignoreCase = true) -> "op_extra"
            name.contains("רכבת ישראל") -> "op_rail"
            name.contains("כפיר") || name.contains("הקלה בירושלים") -> "op_kfir"
            name.contains("בית שמש") -> "op_beit_shemesh"
            name.contains("נתיב אקספרס") -> "op_nateev_express"
            name.contains("גלים") -> "op_galim"
            name.contains("ש.א.מ") || name.contains("ש.א.מ.") -> "op_sham_nazareth"
            name.contains("נסיעות ותיירות") -> "op_nazareth_tourism"
            name.contains("ג'י-בי") || name.contains("גי בי") || name.contains("גי.בי") || name.contains("gb", ignoreCase = true) -> "op_gb_tours"
            name.contains("כרמלית") -> "op_carmelit"
            name.contains("רכבלית") || name.contains("כבל אקספרס") -> "op_rakbalit"
            name.contains("גולן") -> "op_golan"
            else -> null
        }
    }

    fun getTransitIcon(routeType: String, agencyName: String): String {
        return when {
            routeType == "2" || agencyName.contains("רכבת ישראל") -> "🚆"
            routeType == "0" || agencyName.contains("כפיר") || agencyName.contains("דנקל") || agencyName.contains("תבל") || agencyName.contains("הקלה") -> "🚊"
            else -> "🚌"
        }
    }

    fun getStopKindSymbol(kind: TransitRepository.StopTransportKind): String {
        return when (kind) {
            TransitRepository.StopTransportKind.RAIL -> "🚆"
            TransitRepository.StopTransportKind.LIGHT_RAIL -> "🚊"
            TransitRepository.StopTransportKind.BUS -> "🚏"
        }
    }

    fun normalizeHebrew(text: String): String {
        if (text.isEmpty()) return ""
        val sb = StringBuilder(text.length)
        for (i in 0 until text.length) {
            val ch = text[i]
            if (ch == '"' || ch == '\'' || ch == '״' || ch == '׳' || ch == '-' || ch == '–' || ch.isWhitespace()) {
                continue
            }
            sb.append(ch.lowercaseChar())
        }
        return sb.toString()
    }

    /**
     * צובע את התווים 'מ-' בירוק ואת 'ל-' באדום (וכן From / To באנגלית) בתחנות העלייה והירידה, ללא שינוי יתר הטקסט.
     */
    fun buildFromToAnnotatedText(text: String): AnnotatedString {
        return buildAnnotatedString {
            var i = 0
            while (i < text.length) {
                val atBoundary = i == 0 ||
                    text[i - 1].isWhitespace() ||
                    text[i - 1] == '(' ||
                    text[i - 1] == '[' ||
                    text[i - 1] == '•' ||
                    text[i - 1] == ','
                if (atBoundary && i + 1 < text.length && text[i + 1] == '-') {
                    when (text[i]) {
                        'מ' -> {
                            withStyle(SpanStyle(color = COLOR_FROM_PREFIX, fontWeight = FontWeight.Bold)) {
                                append("מ-")
                            }
                            i += 2
                            continue
                        }
                        'ל' -> {
                            withStyle(SpanStyle(color = COLOR_TO_PREFIX, fontWeight = FontWeight.Bold)) {
                                append("ל-")
                            }
                            i += 2
                            continue
                        }
                    }
                }
                if (atBoundary && i + 4 < text.length &&
                    text.regionMatches(i, "from", 0, 4, ignoreCase = true) &&
                    (text[i + 4] == ':' || text[i + 4].isWhitespace())
                ) {
                    val tokenLen = if (text[i + 4] == ':') 5 else 4
                    withStyle(SpanStyle(color = COLOR_FROM_PREFIX, fontWeight = FontWeight.Bold)) {
                        append(text.substring(i, i + tokenLen))
                    }
                    i += tokenLen
                    continue
                }
                if (atBoundary && i + 2 < text.length &&
                    text.regionMatches(i, "to", 0, 2, ignoreCase = true) &&
                    (text[i + 2] == ':' || text[i + 2].isWhitespace())
                ) {
                    val tokenLen = if (text[i + 2] == ':') 3 else 2
                    withStyle(SpanStyle(color = COLOR_TO_PREFIX, fontWeight = FontWeight.Bold)) {
                        append(text.substring(i, i + tokenLen))
                    }
                    i += tokenLen
                    continue
                }
                append(text[i])
                i++
            }
        }
    }
}

@Composable
fun WalkingPersonIcon(
    modifier: Modifier = Modifier,
    size: Dp = 22.dp,
    tint: Color = MaterialTheme.colorScheme.secondary
) {
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val stroke = (w * 0.11f).coerceAtLeast(2f)

        // ראש
        drawCircle(
            color = tint,
            radius = w * 0.12f,
            center = Offset(w * 0.54f, h * 0.17f)
        )

        // גוף (מוטה מעט קדימה בכיוון הליכה)
        drawLine(
            color = tint,
            start = Offset(w * 0.52f, h * 0.30f),
            end = Offset(w * 0.45f, h * 0.59f),
            strokeWidth = stroke * 1.15f,
            cap = StrokeCap.Round
        )

        // יד קדמית
        drawLine(
            color = tint,
            start = Offset(w * 0.51f, h * 0.35f),
            end = Offset(w * 0.72f, h * 0.49f),
            strokeWidth = stroke * 0.9f,
            cap = StrokeCap.Round
        )

        // יד אחורית
        drawLine(
            color = tint,
            start = Offset(w * 0.50f, h * 0.35f),
            end = Offset(w * 0.28f, h * 0.52f),
            strokeWidth = stroke * 0.9f,
            cap = StrokeCap.Round
        )

        // רגל קדמית
        drawLine(
            color = tint,
            start = Offset(w * 0.45f, h * 0.59f),
            end = Offset(w * 0.67f, h * 0.89f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )

        // רגל אחורית
        drawLine(
            color = tint,
            start = Offset(w * 0.45f, h * 0.59f),
            end = Offset(w * 0.27f, h * 0.89f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
    }
}

@Composable
fun TransitLineBadge(
    lineNumber: String,
    agencyName: String,
    routeType: String = "3",
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val color = OperatorTheme.getOperatorColor(agencyName)
    val icon = OperatorTheme.getTransitIcon(routeType, agencyName)
    val drawableName = OperatorTheme.getOperatorDrawableName(agencyName)
    val logoResId = remember(drawableName) {
        if (drawableName != null) {
            OperatorTheme.drawableIdCache[drawableName]
                ?: context.resources
                    .getIdentifier(drawableName, "drawable", context.packageName)
                    .also { OperatorTheme.drawableIdCache[drawableName] = it }
        } else {
            0
        }
    }

    Box(
        modifier = modifier
            .border(width = 1.3.dp, color = color, shape = RoundedCornerShape(8.dp))
            .background(color = color.copy(alpha = 0.12f), shape = RoundedCornerShape(8.dp))
            .padding(horizontal = 7.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (logoResId != 0) {
                Image(
                    painter = painterResource(id = logoResId),
                    contentDescription = agencyName,
                    modifier = Modifier.size(15.dp),
                    contentScale = ContentScale.Fit
                )
            } else {
                Text(
                    text = icon,
                    fontSize = 12.sp,
                    maxLines = 1,
                    softWrap = false
                )
            }
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = lineNumber,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp,
                color = color,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

/**
 * כפתור אחיד ומעוצב עבור "מסלול מכאן" בכל רחבי האפליקציה
 */
@Composable
fun RouteFromButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    FilledTonalButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        shape = RoundedCornerShape(20.dp),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
            contentColor = MaterialTheme.colorScheme.primary
        )
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(OperatorTheme.ICON_ROUTE_FROM, fontSize = 13.sp)
            Spacer(modifier = Modifier.width(4.dp))
            Text(stringResource(R.string.ui_55e02c), fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
    }
}

/**
 * כפתור אחיד ומעוצב עבור "מסלול לכאן" בכל רחבי האפליקציה
 */
@Composable
fun RouteToButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    FilledTonalButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        shape = RoundedCornerShape(20.dp),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = MaterialTheme.colorScheme.secondary.copy(alpha = 0.14f),
            contentColor = MaterialTheme.colorScheme.secondary
        )
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(OperatorTheme.ICON_ROUTE_TO, fontSize = 13.sp)
            Spacer(modifier = Modifier.width(4.dp))
            Text(stringResource(R.string.ui_04b2a6), fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
    }
}
