package il.co.israeltransit.offline.routing

import kotlin.math.roundToInt

data class FareResult(
    val priceNis: Double,
    val distanceKm: Double,
    val isFreeTransfer: Boolean,
    val description: String
)

object FareCalculator {
    fun calculateFare(
        totalDistanceMeters: Double,
        isTrainIncluded: Boolean = false,
        durationMinutes: Long = 0,
        hasBusLeg: Boolean = !isTrainIncluded
    ): FareResult {
        val distKm = (totalDistanceMeters / 1000.0).coerceAtLeast(0.0)

        val price = if (isTrainIncluded) {
            when {
                distKm <= 15.0 -> 11.50
                distKm <= 40.0 -> 21.00
                distKm <= 75.0 -> 27.00
                distKm <= 120.0 -> 30.50
                else -> 52.50
            }
        } else {
            when {
                distKm <= 15.0 -> 8.00
                distKm <= 40.0 -> 14.50
                distKm <= 120.0 -> 19.00
                distKm <= 225.0 -> 30.50
                else -> 74.00
            }
        }

        val freeTransfer = !isTrainIncluded && distKm <= 15.0 && durationMinutes <= 90

        val desc = buildString {
            append("מרחק נסיעה משוער: ${distKm.roundToInt()} ק\"מ\n")
            if (isTrainIncluded) {
                append("תעריף נסיעה בודדת ברכבת ישראל לפי טווח מרחקים (למחיר רגיל לפני הנחות פרופיל).\n")
                if (hasBusLeg) {
                    append("שימו לב: בשילוב רכבת ואוטובוס/רכבת קלה בנסיעה בודדת נדרש תיקוף נפרד לאוטובוס (החל מ-8.00 ₪ למקטע עד 15 ק\"מ), אלא אם טעון חוזה חופשי יומי/חודשי.")
                }
            } else if (freeTransfer) {
                append("תעריף אוטובוס/רכבת קלה (אזור 1, עד 15 ק\"מ): זכאי למעבר חופשי למשך 90 דקות ללא חיוב נוסף.")
            } else if (distKm <= 15.0) {
                append("הנסיעה מעל 90 דקות — ייתכן חיוב נוסף עבור נסיעת המשך.")
            } else {
                append("נסיעה בין-אזורית (מעל 15 ק\"מ) — ללא מעבר חופשי של 90 דקות בנסיעה בודדת.")
            }
        }

        return FareResult(price, distKm, freeTransfer, desc)
    }
}
