package il.co.israeltransit.offline.routing

import android.content.Context
import il.co.israeltransit.offline.R
import il.co.israeltransit.offline.database.TransitDatabase
import java.time.Duration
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

    private const val VAT_MULTIPLIER = 1.18

    private val loadLock = Any()

    @Volatile
    private var loadedStamp: String = ""

    @Volatile
    private var busTiers: List<FareTier> = DEFAULT_BUS_TIERS

    @Volatile
    private var railTiers: List<FareTier> = DEFAULT_RAIL_TIERS

    private fun normalizeVatIfExempt(
        tiers: List<FareTier>,
        minExpectedBaseWithVat: Double
    ): List<FareTier> {
        if (tiers.isEmpty()) return tiers
        val basePrice = tiers.first().priceNis
        if (basePrice >= minExpectedBaseWithVat) return tiers
        return tiers.map { tier ->
            val withVat = ((tier.priceNis * VAT_MULTIPLIER) * 10.0).roundToInt() / 10.0
            tier.copy(priceNis = withVat)
        }
    }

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

                if (loadedBus.isNotEmpty()) {
                    busTiers = normalizeVatIfExempt(loadedBus, 7.50)
                }
                if (loadedRail.isNotEmpty()) {
                    railTiers = normalizeVatIfExempt(loadedRail, 10.50)
                }
                loadedStamp = currentStamp
            } catch (_: Exception) {
            } finally {
                db.close()
            }
        }
    }

    fun calculateJourneyFare(
        context: Context,
        legs: List<TransitRouteEngine.RouteLeg>,
        durationMinutes: Long
    ): FareResult {
        if (legs.isEmpty()) {
            return FareResult(0.0, 0.0, false, "")
        }

        if (legs.size == 1) {
            val leg = legs.first()
            val distMeters = TransitRouteEngine.calculateDistanceMeters(
                leg.fromLat, leg.fromLon,
                leg.toLat, leg.toLon
            ) ?: 3000.0
            val isHeavyTrain = leg.isHeavyRail || leg.agencyName.contains("רכבת ישראל")
            return calculateFare(
                context = context,
                totalDistanceMeters = distMeters,
                isTrainIncluded = isHeavyTrain,
                durationMinutes = durationMinutes,
                hasBusLeg = !isHeavyTrain
            )
        }

        val currentBusTiers = busTiers
        val currentRailTiers = railTiers
        val busBaseTier = currentBusTiers.first()

        val ticketPrices = ArrayList<Double>(legs.size)
        var hasRail = false
        var hasBus = false
        var coveredByTransferCount = 0

        var transferAnchorTime: java.time.LocalDateTime? = null
        var transferAnchorLat: Double? = null
        var transferAnchorLon: Double? = null
        var transferAnchorLimitMins = 0
        var transferAnchorMaxKm = 0.0

        for (leg in legs) {
            val legMeters = TransitRouteEngine.calculateDistanceMeters(
                leg.fromLat, leg.fromLon,
                leg.toLat, leg.toLon
            ) ?: 3000.0
            val legKm = (legMeters / 1000.0).coerceAtLeast(0.0)
            val isLegRail = leg.isHeavyRail || leg.agencyName.contains("רכבת ישראל")

            if (isLegRail) {
                hasRail = true
                val railTier = currentRailTiers.firstOrNull { legKm <= it.maxKm } ?: currentRailTiers.last()
                ticketPrices.add(railTier.priceNis)
                transferAnchorTime = null
            } else {
                hasBus = true
                val busTier = currentBusTiers.firstOrNull { legKm <= it.maxKm } ?: currentBusTiers.last()

                val anchorTime = transferAnchorTime
                val elapsedMins = if (anchorTime != null) {
                    Duration.between(anchorTime, leg.departureAt).toMinutes()
                } else {
                    Long.MAX_VALUE
                }

                val distFromAnchorMeters = TransitRouteEngine.calculateDistanceMeters(
                    transferAnchorLat, transferAnchorLon,
                    leg.toLat, leg.toLon
                )
                val withinAnchorRadius = distFromAnchorMeters == null ||
                    (distFromAnchorMeters / 1000.0) <= transferAnchorMaxKm

                val coveredByFreeTransfer = anchorTime != null &&
                    busTier.transferMinutes > 0 &&
                    elapsedMins in 0L..transferAnchorLimitMins.toLong() &&
                    withinAnchorRadius

                if (coveredByFreeTransfer) {
                    coveredByTransferCount++
                } else {
                    ticketPrices.add(busTier.priceNis)
                    if (busTier.transferMinutes > 0) {
                        transferAnchorTime = leg.departureAt
                        transferAnchorLat = leg.fromLat
                        transferAnchorLon = leg.fromLon
                        transferAnchorLimitMins = busTier.transferMinutes
                        transferAnchorMaxKm = busTier.maxKm
                    } else {
                        transferAnchorTime = null
                    }
                }
            }
        }

        val firstLeg = legs.first()
        val lastLeg = legs.last()
        val totalLegMeters = legs.sumOf { leg ->
            TransitRouteEngine.calculateDistanceMeters(
                leg.fromLat, leg.fromLon,
                leg.toLat, leg.toLon
            ) ?: 3000.0
        }
        val overallAirMeters = TransitRouteEngine.calculateDistanceMeters(
            firstLeg.fromLat, firstLeg.fromLon,
            lastLeg.toLat, lastLeg.toLon
        )?.takeIf { it > 0.0 } ?: totalLegMeters

        val distKm = (overallAirMeters / 1000.0).coerceAtLeast(0.0)
        val totalPrice = ((ticketPrices.sum()) * 100.0).roundToInt() / 100.0
        val freeTransferUsed = !hasRail && ticketPrices.size == 1 && coveredByTransferCount > 0

        val desc = buildString {
            append(context.getString(R.string.fare_estimated_distance, distKm.roundToInt()))
            append("\n")
            if (ticketPrices.size > 1) {
                val breakdown = ticketPrices.joinToString(" + ") {
                    "${String.format(Locale.US, "%.2f", it)} ₪"
                }
                append(context.getString(R.string.fare_multi_ticket_breakdown, ticketPrices.size, breakdown))
                if (hasRail && hasBus) {
                    append("\n")
                    append(context.getString(R.string.fare_multi_rail_bus_note))
                }
            } else if (hasRail) {
                append(context.getString(R.string.fare_rail_single_desc))
            } else if (freeTransferUsed) {
                append(
                    context.getString(
                        R.string.fare_multi_bus_covered_transfer,
                        busBaseTier.transferMinutes,
                        busBaseTier.maxKm.roundToInt()
                    )
                )
            } else {
                append(
                    context.getString(
                        R.string.fare_bus_interregional_desc,
                        busBaseTier.maxKm.roundToInt(),
                        busBaseTier.transferMinutes
                    )
                )
            }
        }

        return FareResult(totalPrice, distKm, freeTransferUsed, desc)
    }

    fun calculateFare(
        context: Context,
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
            append(context.getString(R.string.fare_estimated_distance, distKm.roundToInt()))
            append("\n")
            if (isTrainIncluded) {
                append(context.getString(R.string.fare_rail_single_desc))
                if (hasBusLeg) {
                    append("\n")
                    append(context.getString(R.string.fare_rail_with_bus_note, busBasePriceStr, busBaseKmInt))
                }
            } else if (freeTransfer) {
                append(context.getString(R.string.fare_bus_free_transfer_desc, busBaseKmInt, transferMins))
            } else if (transferMins > 0) {
                append(context.getString(R.string.fare_bus_over_transfer_limit_desc, transferMins))
            } else {
                append(context.getString(R.string.fare_bus_interregional_desc, busBaseKmInt, busBaseTier.transferMinutes))
            }
        }

        return FareResult(price, distKm, freeTransfer, desc)
    }
}
