package il.co.israeltransit.offline.routing

import il.co.israeltransit.offline.database.TransitDatabase
import java.util.Locale
import kotlin.math.roundToInt

data class FareResult(
    val priceNis: Double,
    val distanceKm: Double,
    val isFreeTransfer: Boolean,
    val description: String
)

object FareCalculator {

    private data class FareTier(
        val maxKm: Double,
        val priceNis: Double,
        val transferMinutes: Int
    )

    private val DEFAULT_BUS_TIERS = listOf(
        FareTier(15.0, 8.00, 90),
        FareTier(40.0, 14.50, 0),
        FareTier(120.0, 19.00, 0),
        FareTier(225.0, 32.50, 0),
        FareTier(99999.0, 74.00, 0)
    )

    private val DEFAULT_RAIL_TIERS = listOf(
        FareTier(15.0, 11.50, 0),
        FareTier(40.0, 21.00, 0),
        FareTier(75.0, 27.00, 0),
        FareTier(120.0, 30.50, 0),
        FareTier(99999.0, 52.50, 0)
    )

    private val loadLock = Any()

    @Volatile
    private var loadedStamp: String = ""

    @Volatile
    private var busTiers: List<FareTier> = DEFAULT_BUS_TIERS

    @Volatile
    private var railTiers: List<FareTier> = DEFAULT_RAIL_TIERS

    fun ensureLoaded(database: TransitDatabase) {
        val stamp = database.getDatabaseStamp()
        if (stamp.isEmpty() || stamp == loadedStamp) return

        synchronized(loadLock) {
            val currentStamp = database.getDatabaseStamp()
            if (currentStamp.isEmpty() || currentStamp == loadedStamp) return

            val db = database.openReadOnly() ?: return
            try {
                val hasTable = db.rawQuery(
                    "SELECT 1 FROM sqlite_master WHERE type='table' AND name='fare_tiers'",
                    null
                ).use { it.moveToFirst() }

                if (!hasTable) {
                    busTiers = DEFAULT_BUS_TIERS
                    railTiers = DEFAULT_RAIL_TIERS
                    loadedStamp = currentStamp
                    return
                }

                val loadedBus = ArrayList<FareTier>(6)
                val loadedRail = ArrayList<FareTier>(6)

                db.rawQuery(
                    "SELECT mode, max_km, price_nis, transfer_minutes FROM fare_tiers ORDER BY mode, tier_index",
                    null
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val mode = cursor.getString(0)?.lowercase().orEmpty()
                        val maxKm = cursor.getDouble(1)
                        val price = cursor.getDouble(2)
                        val transferMins = cursor.getInt(3)
                        if (maxKm > 0.0 && price > 0.0) {
                            val tier = FareTier(maxKm, price, transferMins)
                            when (mode) {
                                "bus" -> loadedBus.add(tier)
                                "rail" -> loadedRail.add(tier)
                            }
                        }
                    }
                }

                if (loadedBus.isNotEmpty()) busTiers = loadedBus
                if (loadedRail.isNotEmpty()) railTiers = loadedRail
                loadedStamp = currentStamp
            } catch (_: Exception) {
            } finally {
                db.close()
            }
        }
    }

    fun calculateFare(
        totalDistanceMeters: Double,
        isTrainIncluded: Boolean = false,
        durationMinutes: Long = 0,
        hasBusLeg: Boolean = !isTrainIncluded
    ): FareResult {
        val distKm = (totalDistanceMeters / 1000.0).coerceAtLeast(0.0)

        val currentBusTiers = busTiers
        val currentRailTiers = railTiers

        val matchedTier = if (isTrainIncluded) {
            currentRailTiers.firstOrNull { distKm <= it.maxKm } ?: currentRailTiers.last()
        } else {
            currentBusTiers.firstOrNull { distKm <= it.maxKm } ?: currentBusTiers.last()
        }

        val price = matchedTier.priceNis
        val busBaseTier = currentBusTiers.first()
        val transferMins = matchedTier.transferMinutes
        val freeTransfer = !isTrainIncluded && transferMins > 0 && durationMinutes <= transferMins
        val busBasePriceStr = String.format(Locale.US, "%.2f", busBaseTier.priceNis)
        val busBaseKmInt = busBaseTier.maxKm.roundToInt()

        val desc = buildString {
            append("מרחק נסיעה משוער: ${distKm.roundToInt()} ק\"מ\n")
            if (isTrainIncluded) {
                append("תעריף נסיעה בודדת ברכבת ישראל לפי טווח מרחקים (למחיר רגיל לפני הנחות פרופיל).\n")
                if (hasBusLeg) {
                    append("שימו לב: בשילוב רכבת ואוטובוס/רכבת קלה בנסיעה בודדת נדרש תיקוף נפרד לאוטובוס (החל מ-$busBasePriceStr ₪ למקטע עד $busBaseKmInt ק\"מ), אלא אם טעון חוזה חופשי יומי/חודשי.")
                }
            } else if (freeTransfer) {
                append("תעריף אוטובוס/רכבת קלה (אזור 1, עד $busBaseKmInt ק\"מ): זכאי למעבר חופשי למשך $transferMins דקות ללא חיוב נוסף.")
            } else if (transferMins > 0) {
                append("הנסיעה מעל $transferMins דקות — ייתכן חיוב נוסף עבור נסיעת המשך.")
            } else {
                append("נסיעה בין-אזורית (מעל $busBaseKmInt ק\"מ) — ללא מעבר חופשי של ${busBaseTier.transferMinutes} דקות בנסיעה בודדת.")
            }
        }

        return FareResult(price, distKm, freeTransfer, desc)
    }
}
