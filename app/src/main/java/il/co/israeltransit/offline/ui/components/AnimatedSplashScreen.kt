package il.co.israeltransit.offline.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.dp
import kotlin.math.min

/**
 * מסך פתיחה מונפש עבור israeltransit.
 * מצייר את כל הסמל ב-Canvas טהור ללא קובצי תמונה חיצוניים.
 *
 * @param isAppReady כאשר הופך ל-true, המסך יופסק מיד (בניהול הקומפוזיציה העוטפת).
 * @param durationMillis משך האנימציה הכולל במילישניות (ברירת מחדל: 2.2 שניות).
 */
@Composable
fun AnimatedSplashScreen(
    isAppReady: Boolean,
    modifier: Modifier = Modifier,
    durationMillis: Int = 2200
) {
    // אם האפליקציה כבר מוכנה, לא מציירים כלום כדי לא לעכב את המשתמש
    if (isAppReady) return

    val progress = remember { Animatable(0f) }

    LaunchedEffect(Unit) {
        progress.animateTo(
            targetValue = 1f,
            animationSpec = tween(
                durationMillis = durationMillis,
                easing = FastOutSlowInEasing
            )
        )
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xFF061325)),
        contentAlignment = Alignment.Center
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth(0.75f)
                .aspectRatio(1f)
                .padding(16.dp)
        ) {
            val t = progress.value
            val s = min(size.width, size.height)
            val cx = size.width / 2f
            val cy = size.height / 2f

            // הקטנת הפרופורציה של האיור הפנימי ל-86% כדי לשמור מרווח נקי מהמסגרת החיצונית
            scale(scale = 0.86f, pivot = Offset(cx, cy)) {
                drawRoutePaths(s, t)
                drawOfflineWifi(s, t)
                drawBusIcon(s, t)
                drawTrainIcon(s, t)
                drawLocationPins(s, t)
            }

            // המסגרת החיצונית המצוירת בסיום
            drawOuterFrame(s, t)
        }
    }
}

/**
 * מצייר חלק יחסי (0f..1f) מתוך נתיב וקטורי (אפקט "נחש").
 */
private fun DrawScope.drawPartialPath(
    fullPath: Path,
    fraction: Float,
    color: Color,
    strokeWidth: Float,
    cap: StrokeCap = StrokeCap.Round,
    join: StrokeJoin = StrokeJoin.Round
) {
    if (fraction <= 0f) return
    val clamped = fraction.coerceIn(0f, 1f)
    val measure = PathMeasure()
    measure.setPath(fullPath, false)
    val outPath = Path()
    measure.getSegment(0f, measure.length * clamped, outPath, true)
    drawPath(
        path = outPath,
        color = color,
        style = Stroke(width = strokeWidth, cap = cap, join = join)
    )
}

/**
 * מצייר את קווי המסלולים (כחול, ירוק, כתום) לפי הניסיון הקודם.
 */
private fun DrawScope.drawRoutePaths(s: Float, t: Float) {
    val linePhase = (t / 0.65f).coerceIn(0f, 1f)
    val strokeW = s * 0.036f

    val blue = Color(0xFF19A7FF)
    val green = Color(0xFF42D64A)
    val orange = Color(0xFFFF9800)

    // --- שמאל למעלה (כחול): התפצלות בצורת T + קו צד שמאלי ---
    val topLeftT = Path().apply {
        moveTo(s * 0.46f, s * 0.13f)
        lineTo(s * 0.27f, s * 0.13f)
        quadraticBezierTo(s * 0.23f, s * 0.13f, s * 0.23f, s * 0.17f)
        lineTo(s * 0.23f, s * 0.25f)
        quadraticBezierTo(s * 0.23f, s * 0.29f, s * 0.18f, s * 0.29f)
        lineTo(s * 0.14f, s * 0.29f)
    }
    drawPartialPath(topLeftT, linePhase, blue, strokeW)

    val topLeftEdge = Path().apply {
        moveTo(s * 0.11f, s * 0.24f)
        quadraticBezierTo(s * 0.09f, s * 0.30f, s * 0.09f, s * 0.38f)
    }
    drawPartialPath(topLeftEdge, linePhase, blue, strokeW * 0.9f)

    // --- ימין למעלה (ירוק): עטיפת הסיכה הימנית-עליונה ---
    val topRightGreen = Path().apply {
        moveTo(s * 0.50f, s * 0.24f)
        lineTo(s * 0.50f, s * 0.17f)
        quadraticBezierTo(s * 0.50f, s * 0.13f, s * 0.55f, s * 0.13f)
        lineTo(s * 0.72f, s * 0.13f)
    }
    drawPartialPath(topRightGreen, linePhase, green, strokeW)

    val topRightCurve = Path().apply {
        moveTo(s * 0.74f, s * 0.29f)
        lineTo(s * 0.85f, s * 0.29f)
        quadraticBezierTo(s * 0.90f, s * 0.29f, s * 0.90f, s * 0.35f)
        lineTo(s * 0.90f, s * 0.42f)
        quadraticBezierTo(s * 0.90f, s * 0.46f, s * 0.83f, s * 0.46f)
        lineTo(s * 0.72f, s * 0.46f)
    }
    drawPartialPath(topRightCurve, linePhase, green, strokeW * 0.95f)

    // --- שמאל למטה (ירוק): לולאה רחבה עוטפת סיכה + שלוחה ימנית ---
    val bottomLeftLoop = Path().apply {
        moveTo(s * 0.29f, s * 0.68f)
        quadraticBezierTo(s * 0.29f, s * 0.64f, s * 0.22f, s * 0.64f)
        lineTo(s * 0.14f, s * 0.64f)
        quadraticBezierTo(s * 0.09f, s * 0.64f, s * 0.09f, s * 0.70f)
        lineTo(s * 0.09f, s * 0.85f)
        quadraticBezierTo(s * 0.09f, s * 0.90f, s * 0.15f, s * 0.90f)
        lineTo(s * 0.27f, s * 0.90f)
        quadraticBezierTo(s * 0.32f, s * 0.90f, s * 0.32f, s * 0.84f)
        lineTo(s * 0.32f, s * 0.76f)
    }
    drawPartialPath(bottomLeftLoop, linePhase, green, strokeW)

    val bottomLeftBranch = Path().apply {
        moveTo(s * 0.32f, s * 0.76f)
        lineTo(s * 0.37f, s * 0.76f)
        quadraticBezierTo(s * 0.42f, s * 0.76f, s * 0.42f, s * 0.82f)
        lineTo(s * 0.42f, s * 0.89f)
    }
    drawPartialPath(bottomLeftBranch, linePhase, green, strokeW * 0.9f)

    // --- ימין למטה (כתום): מסגרת מסביב לרכבת ---
    val bottomRightOrange = Path().apply {
        moveTo(s * 0.56f, s * 0.53f)
        lineTo(s * 0.69f, s * 0.53f)
        quadraticBezierTo(s * 0.88f, s * 0.53f, s * 0.88f, s * 0.72f)
        lineTo(s * 0.88f, s * 0.84f)
        quadraticBezierTo(s * 0.88f, s * 0.90f, s * 0.82f, s * 0.90f)
        lineTo(s * 0.56f, s * 0.90f)
        quadraticBezierTo(s * 0.50f, s * 0.90f, s * 0.50f, s * 0.84f)
        lineTo(s * 0.50f, s * 0.60f)
    }
    drawPartialPath(bottomRightOrange, linePhase, orange, strokeW)
}

/**
 * סמל ה-Wi-Fi החסום (אופליין) במרכז.
 */
private fun DrawScope.drawOfflineWifi(s: Float, t: Float) {
    val wifiPhase = ((t - 0.30f) / 0.40f).coerceIn(0f, 1f)
    if (wifiPhase <= 0f) return

    val blue = Color(0xFF19A7FF).copy(alpha = wifiPhase)
    val cx = s * 0.50f
    val cy = s * 0.58f
    val strokeW = s * 0.044f

    // 3 קשתות
    val radii = listOf(s * 0.14f, s * 0.23f, s * 0.32f)
    radii.forEach { r ->
        drawArc(
            color = blue,
            startAngle = -140f,
            sweepAngle = 100f * wifiPhase,
            useCenter = false,
            topLeft = Offset(cx - r, cy - r),
            size = Size(r * 2f, r * 2f),
            style = Stroke(width = strokeW, cap = StrokeCap.Round)
        )
    }

    // הנקודה למטה
    drawCircle(
        color = blue,
        radius = s * 0.045f * wifiPhase,
        center = Offset(cx, cy)
    )

    // קו האלכסון (חוסם)
    val slashPhase = ((t - 0.45f) / 0.25f).coerceIn(0f, 1f)
    if (slashPhase > 0f) {
        val start = Offset(s * 0.32f, s * 0.64f)
        val end = Offset(
            start.x + (s * 0.72f - start.x) * slashPhase,
            start.y + (s * 0.25f - start.y) * slashPhase
        )
        drawLine(
            color = Color(0xFF061325),
            start = start,
            end = end,
            strokeWidth = s * 0.068f,
            cap = StrokeCap.Round
        )
        drawLine(
            color = Color(0xFF29B6F6),
            start = start,
            end = end,
            strokeWidth = s * 0.036f,
            cap = StrokeCap.Round
        )
    }
}

/**
 * ציור האוטובוס בצד שמאל.
 */
private fun DrawScope.drawBusIcon(s: Float, t: Float) {
    val p = ((t - 0.35f) / 0.30f).coerceIn(0f, 1f)
    if (p <= 0f) return

    val cx = s * 0.19f
    val cy = s * 0.51f
    val w = s * 0.18f
    val h = s * 0.17f
    val busColor = Color(0xFF00D2FF).copy(alpha = p)
    val darkBg = Color(0xFF061325)

    scale(scale = 0.6f + 0.4f * p, pivot = Offset(cx, cy)) {
        // גוף האוטובוס
        drawRoundRect(
            color = busColor,
            topLeft = Offset(cx - w / 2f, cy - h / 2f),
            size = Size(w, h),
            cornerRadius = CornerRadius(s * 0.03f, s * 0.03f)
        )
        // מראות צד
        drawRoundRect(
            color = busColor,
            topLeft = Offset(cx - w / 2f - s * 0.02f, cy - h * 0.22f),
            size = Size(s * 0.018f, s * 0.055f),
            cornerRadius = CornerRadius(4f, 4f)
        )
        drawRoundRect(
            color = busColor,
            topLeft = Offset(cx + w / 2f + s * 0.002f, cy - h * 0.22f),
            size = Size(s * 0.018f, s * 0.055f),
            cornerRadius = CornerRadius(4f, 4f)
        )
        // שמשה קדמית
        drawRoundRect(
            color = darkBg,
            topLeft = Offset(cx - w * 0.38f, cy - h * 0.32f),
            size = Size(w * 0.76f, h * 0.40f),
            cornerRadius = CornerRadius(s * 0.015f, s * 0.015f)
        )
        // פנסים
        drawCircle(color = darkBg, radius = s * 0.016f, center = Offset(cx - w * 0.27f, cy + h * 0.25f))
        drawCircle(color = darkBg, radius = s * 0.016f, center = Offset(cx + w * 0.27f, cy + h * 0.25f))
    }
}

/**
 * ציור הרכבת בצד ימין למטה.
 */
private fun DrawScope.drawTrainIcon(s: Float, t: Float) {
    val p = ((t - 0.40f) / 0.30f).coerceIn(0f, 1f)
    if (p <= 0f) return

    val cx = s * 0.70f
    val cy = s * 0.70f
    val w = s * 0.16f
    val h = s * 0.18f
    val trainColor = Color(0xFFFFA726).copy(alpha = p)
    val darkBg = Color(0xFF061325)

    scale(scale = 0.6f + 0.4f * p, pivot = Offset(cx, cy)) {
        // מסילה מתחת לרכבת
        drawLine(
            color = trainColor,
            start = Offset(cx - w * 0.3f, cy + h * 0.55f),
            end = Offset(cx - w * 0.55f, cy + h * 0.90f),
            strokeWidth = s * 0.018f,
            cap = StrokeCap.Round
        )
        drawLine(
            color = trainColor,
            start = Offset(cx + w * 0.3f, cy + h * 0.55f),
            end = Offset(cx + w * 0.55f, cy + h * 0.90f),
            strokeWidth = s * 0.018f,
            cap = StrokeCap.Round
        )
        // פסים רוחביים
        drawLine(
            color = trainColor,
            start = Offset(cx - w * 0.45f, cy + h * 0.73f),
            end = Offset(cx + w * 0.45f, cy + h * 0.73f),
            strokeWidth = s * 0.015f,
            cap = StrokeCap.Round
        )

        // גוף הרכבת
        drawRoundRect(
            color = trainColor,
            topLeft = Offset(cx - w / 2f, cy - h / 2f),
            size = Size(w, h),
            cornerRadius = CornerRadius(s * 0.035f, s * 0.035f)
        )
        // שמשה
        drawRoundRect(
            color = darkBg,
            topLeft = Offset(cx - w * 0.36f, cy - h * 0.30f),
            size = Size(w * 0.72f, h * 0.34f),
            cornerRadius = CornerRadius(s * 0.015f, s * 0.015f)
        )
        // פנסים
        drawCircle(color = darkBg, radius = s * 0.015f, center = Offset(cx - w * 0.25f, cy + h * 0.24f))
        drawCircle(color = darkBg, radius = s * 0.015f, center = Offset(cx + w * 0.25f, cy + h * 0.24f))
    }
}

/**
 * שלוש סיכות המיקום.
 */
private fun DrawScope.drawLocationPins(s: Float, t: Float) {
    val p = ((t - 0.50f) / 0.25f).coerceIn(0f, 1f)
    if (p <= 0f) return

    // שמאל למעלה (כחול)
    drawPin(Offset(s * 0.17f, s * 0.16f), s * 0.055f, Color(0xFF19A7FF), p)
    // ימין למעלה (כתום)
    drawPin(Offset(s * 0.82f, s * 0.16f), s * 0.055f, Color(0xFFFF9800), p)
    // שמאל למטה (כתום)
    drawPin(Offset(s * 0.20f, s * 0.76f), s * 0.055f, Color(0xFFFF9800), p)
}

private fun DrawScope.drawPin(center: Offset, radius: Float, color: Color, progress: Float) {
    scale(scale = progress, pivot = center) {
        val pinPath = Path().apply {
            moveTo(center.x, center.y + radius * 1.6f)
            quadraticBezierTo(
                center.x - radius * 1.1f,
                center.y + radius * 0.3f,
                center.x - radius,
                center.y - radius * 0.2f
            )
            arcTo(
                rect = Rect(center.x - radius, center.y - radius * 1.2f, center.x + radius, center.y + radius * 0.8f),
                startAngleDegrees = 180f,
                sweepAngleDegrees = 180f,
                forceMoveTo = false
            )
            quadraticBezierTo(
                center.x + radius * 1.1f,
                center.y + radius * 0.3f,
                center.x,
                center.y + radius * 1.6f
            )
            close()
        }
        drawPath(pinPath, color = color.copy(alpha = progress))
        drawCircle(
            color = Color(0xFF061325),
            radius = radius * 0.42f,
            center = Offset(center.x, center.y - radius * 0.2f)
        )
    }
}

/**
 * המסגרת החיצונית המעוגלת עם מעבר צבע כחול-טורקיז.
 */
private fun DrawScope.drawOuterFrame(s: Float, t: Float) {
    val framePhase = ((t - 0.65f) / 0.35f).coerceIn(0f, 1f)
    if (framePhase <= 0f) return

    val strokeW = s * 0.042f
    val pad = strokeW / 2f
    val corner = s * 0.22f

    val rectPath = Path().apply {
        addRoundRect(
            androidx.compose.ui.geometry.RoundRect(
                left = pad,
                top = pad,
                right = s - pad,
                bottom = s - pad,
                cornerRadius = CornerRadius(corner, corner)
            )
        )
    }

    val brush = Brush.linearGradient(
        colors = listOf(Color(0xFF00F0FF), Color(0xFF1E88E5), Color(0xFF00C853)),
        start = Offset.Zero,
        end = Offset(s, s)
    )

    val measure = PathMeasure()
    measure.setPath(rectPath, false)
    val outPath = Path()
    measure.getSegment(0f, measure.length * framePhase, outPath, true)

    drawPath(
        path = outPath,
        brush = brush,
        style = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round)
    )
}
