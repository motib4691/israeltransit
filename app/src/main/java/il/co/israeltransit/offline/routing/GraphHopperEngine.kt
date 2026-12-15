// app/src/main/java/il/co/israeltransit/offline/routing/GraphHopperEngine.kt
package il.co.israeltransit.offline.routing

import android.content.Context
import com.graphhopper.GHRequest
import com.graphhopper.GraphHopper
import com.graphhopper.config.CHProfile
import com.graphhopper.config.LMProfile
import com.graphhopper.config.Profile
import com.graphhopper.routing.WeightingFactory
import com.graphhopper.routing.ev.BooleanEncodedValue
import com.graphhopper.routing.ev.DecimalEncodedValue
import com.graphhopper.routing.ev.VehicleAccess
import com.graphhopper.routing.ev.VehicleSpeed
import com.graphhopper.routing.util.EncodingManager
import com.graphhopper.routing.weighting.FastestWeighting
import com.graphhopper.routing.weighting.Weighting
import com.graphhopper.util.CustomModel
import com.graphhopper.util.Instruction
import com.graphhopper.util.PMap
import com.graphhopper.util.Parameters
import il.co.israeltransit.offline.AppLanguage
import il.co.israeltransit.offline.R
import il.co.israeltransit.offline.TransitSettings
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import java.util.Properties
import kotlin.math.roundToInt

/**
 * מנוע GraphHopper 8.0 נקי לטעינת גרף ההליכה וביצוע ניתוב גולמי בין שתי נקודות.
 */
internal class GraphHopperEngine {

    private data class LoadAttempt(
        val profileName: String,
        val weighting: String,
        val hasCh: Boolean,
        val hasLm: Boolean,
        val distanceInfluence: Double? = null
    )

    private val lock = Any()

    @Volatile
    private var hopper: GraphHopper? = null
    private var loadedPath: String? = null
    private var loadedTimestamp: Long = 0L
    private var activeProfile: String = "foot"
    private var loadFailed: Boolean = false

    @Volatile
    var lastError: String? = null
        private set

    fun resolveGraphDirectory(rootDir: File): File {
        if (File(rootDir, "properties").isFile || File(rootDir, "nodes").isFile) {
            return rootDir
        }
        return rootDir.listFiles()?.firstOrNull { child ->
            child.isDirectory && (File(child, "properties").isFile || File(child, "nodes").isFile)
        } ?: rootDir
    }

    fun ensureLoaded(rootDir: File): Boolean {
        val dir = resolveGraphDirectory(rootDir)
        val propsFile = File(dir, "properties")
        val stamp = if (propsFile.isFile) propsFile.lastModified() else dir.lastModified()
        val path = dir.absolutePath

        synchronized(lock) {
            if (hopper != null && loadedPath == path && loadedTimestamp == stamp) {
                return true
            }
            if (loadFailed && loadedPath == path && loadedTimestamp == stamp) {
                return false
            }

            try {
                hopper?.close()
            } catch (_: Exception) {
            }
            hopper = null
            loadFailed = false

            val props = readProperties(propsFile)
            val attempts = buildLoadAttempts(props)
            var errorMsg: String? = null

            for (attempt in attempts) {
                var candidate: GraphHopper? = null
                try {
                    candidate = openGraphHopper(path, attempt)
                    hopper = candidate
                    loadedPath = path
                    loadedTimestamp = stamp
                    activeProfile = attempt.profileName
                    loadFailed = false
                    lastError = null
                    return true
                } catch (t: Throwable) {
                    errorMsg = "${t::class.java.simpleName}: ${t.message}"
                    try {
                        candidate?.close()
                    } catch (_: Throwable) {
                    }
                }
            }

            loadedPath = path
            loadedTimestamp = stamp
            loadFailed = true
            lastError = errorMsg
            return false
        }
    }

    fun route(
        context: Context,
        rootDir: File,
        fromLat: Double,
        fromLon: Double,
        toLat: Double,
        toLon: Double,
        maxVisitedNodes: Int
    ): WalkingRouteResult {
        if (!ensureLoaded(rootDir)) {
            return WalkingRouteResult.NoRoute
        }
        val activeHopper = hopper ?: return WalkingRouteResult.NoRoute

        return try {
            val appLang = TransitSettings(context).appLanguage
            val activeLocale = if (appLang == AppLanguage.ENGLISH) {
                Locale.ENGLISH
            } else {
                Locale.forLanguageTag("he")
            }
            val request = GHRequest(fromLat, fromLon, toLat, toLon).apply {
                profile = activeProfile
                locale = activeLocale
                putHint(Parameters.Routing.MAX_VISITED_NODES, maxVisitedNodes)
            }

            var response = activeHopper.route(request)
            if (response.hasErrors()) {
                val fallbackReq = GHRequest(fromLat, fromLon, toLat, toLon).apply {
                    profile = activeProfile
                    locale = activeLocale
                    putHint(Parameters.Routing.MAX_VISITED_NODES, maxVisitedNodes)
                    putHint(Parameters.CH.DISABLE, true)
                }
                val fallbackResp = activeHopper.route(fallbackReq)
                if (!fallbackResp.hasErrors()) {
                    response = fallbackResp
                }
            }

            if (response.hasErrors()) {
                lastError = response.errors.firstOrNull()?.message
                return WalkingRouteResult.NoRoute
            }

            val bestPath = response.best
            val pts = bestPath.points
            val points = ArrayList<WalkingPoint>(pts.size())
            for (i in 0 until pts.size()) {
                points.add(WalkingPoint(pts.getLat(i), pts.getLon(i)))
            }

            val translation = activeHopper.translationMap.getWithFallBack(activeLocale)
            val instructions = ArrayList<WalkingInstruction>()
            for (inst in bestPath.instructions) {
                val desc = inst.getTurnDescription(translation)?.trim().orEmpty()
                val street = inst.name?.trim()?.takeIf { it.isNotEmpty() }
                if (desc.isNotEmpty() || inst.sign == Instruction.FINISH) {
                    val text = if (inst.sign == Instruction.FINISH && desc.isEmpty()) {
                        context.getString(R.string.walking_arrived_at_destination)
                    } else {
                        desc
                    }
                    instructions.add(
                        WalkingInstruction(
                            text = text,
                            distanceMeters = inst.distance,
                            streetName = street
                        )
                    )
                }
            }

            WalkingRouteResult.Success(
                WalkingRoute(
                    nodeIds = emptyList(),
                    points = points,
                    instructions = instructions,
                    distanceMeters = bestPath.distance,
                    estimatedSeconds = (bestPath.time / 1000.0).roundToInt().coerceAtLeast(1)
                )
            )
        } catch (t: Throwable) {
            lastError = "${t::class.java.simpleName}: ${t.message}"
            WalkingRouteResult.NoRoute
        }
    }

    private fun readProperties(file: File): Properties {
        val props = Properties()
        if (!file.isFile) return props
        try {
            FileInputStream(file).use { props.load(it) }
        } catch (_: Exception) {
        }
        return props
    }

    private fun buildLoadAttempts(props: Properties): List<LoadAttempt> {
        val chProfiles = HashSet<String>()
        val lmProfiles = HashSet<String>()
        for (key in props.stringPropertyNames()) {
            when {
                key.startsWith("graph.profiles.ch.") && key.endsWith(".version") ->
                    chProfiles.add(key.removePrefix("graph.profiles.ch.").removeSuffix(".version"))
                key.startsWith("graph.profiles.lm.") && key.endsWith(".version") ->
                    lmProfiles.add(key.removePrefix("graph.profiles.lm.").removeSuffix(".version"))
            }
        }

        val rawProfiles = props.getProperty("profiles", "").trim()
        val profileNames = if (rawProfiles.isNotEmpty()) {
            if (rawProfiles.contains("name=")) {
                rawProfiles.split(Regex(",(?=name=)")).mapNotNull { entry ->
                    entry.substringBefore("|").substringAfter("name=", "").trim().takeIf { it.isNotEmpty() }
                }
            } else {
                rawProfiles.split(",").mapNotNull { entry ->
                    entry.substringBefore("|").trim().takeIf { it.isNotEmpty() }
                }
            }
        } else {
            emptyList()
        }

        val pName = profileNames.firstOrNull { it.contains("foot", ignoreCase = true) }
            ?: profileNames.firstOrNull()
            ?: (chProfiles + lmProfiles).firstOrNull { it.contains("foot", ignoreCase = true) }
            ?: (chProfiles + lmProfiles).firstOrNull()
            ?: "foot"

        val hasCh = pName in chProfiles
        val hasLm = pName in lmProfiles

        return listOf(
            LoadAttempt(pName, "custom", hasCh, hasLm, 70.0),
            LoadAttempt(pName, "custom", hasCh, hasLm, null),
            LoadAttempt(pName, "fastest", hasCh, hasLm, null),
            LoadAttempt(pName, "custom", hasCh = false, hasLm = false, 70.0),
            LoadAttempt(pName, "custom", hasCh = false, hasLm = false, null),
            LoadAttempt(pName, "fastest", hasCh = false, hasLm = false, null)
        ).distinct()
    }

    private fun openGraphHopper(path: String, attempt: LoadAttempt): GraphHopper {
        val profile = Profile(attempt.profileName).apply {
            setVehicle("foot")
            setWeighting(attempt.weighting)
            setTurnCosts(false)
            if (attempt.weighting == "custom") {
                val cm = CustomModel()
                if (attempt.distanceInfluence != null) {
                    cm.setDistanceInfluence(attempt.distanceInfluence)
                }
                setCustomModel(cm)
            }
        }

        val gh = object : GraphHopper() {
            override fun createWeightingFactory(): WeightingFactory {
                val delegate = super.createWeightingFactory()
                return object : WeightingFactory {
                    override fun createWeighting(
                        p: Profile,
                        requestHints: PMap,
                        disableTurnCosts: Boolean
                    ): Weighting {
                        if (p.weighting == "custom") {
                            return createAndroidSafeWeighting(getEncodingManager(), p.vehicle, p.weighting)
                        }
                        return try {
                            delegate.createWeighting(p, requestHints, disableTurnCosts)
                        } catch (_: Throwable) {
                            createAndroidSafeWeighting(getEncodingManager(), p.vehicle, p.weighting)
                        }
                    }
                }
            }
        }

        gh.setGraphHopperLocation(path)
        gh.setAllowWrites(false)
        gh.setProfiles(profile)
        if (attempt.hasCh) {
            gh.chPreparationHandler.setCHProfiles(CHProfile(attempt.profileName))
        }
        if (attempt.hasLm) {
            gh.lmPreparationHandler.setLMProfiles(LMProfile(attempt.profileName))
        }

        check(gh.load()) { "GraphHopper.load() returned false for $path" }
        return gh
    }

    private fun createAndroidSafeWeighting(
        em: EncodingManager,
        vehicle: String?,
        targetName: String
    ): Weighting {
        val veh = vehicle?.takeIf { it.isNotBlank() } ?: "foot"
        val accessEnc: BooleanEncodedValue = listOf(
            VehicleAccess.key(veh), "foot_access", "foot_road_access", "road_access"
        ).firstNotNullOfOrNull { key ->
            if (em.hasEncodedValue(key)) em.getBooleanEncodedValue(key) else null
        } ?: em.getBooleanEncodedValue(VehicleAccess.key("foot"))

        val speedEnc: DecimalEncodedValue = listOf(
            VehicleSpeed.key(veh), "foot_average_speed", "max_speed", "average_speed"
        ).firstNotNullOfOrNull { key ->
            if (em.hasEncodedValue(key)) em.getDecimalEncodedValue(key) else null
        } ?: em.getDecimalEncodedValue(VehicleSpeed.key("foot"))

        val base = FastestWeighting(accessEnc, speedEnc)
        return object : Weighting by base {
            override fun getName(): String = targetName
        }
    }
}
