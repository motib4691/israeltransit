package il.co.israeltransit.offline.routing

import android.content.Context
import com.graphhopper.GHRequest
import com.graphhopper.GraphHopper
import com.graphhopper.config.CHProfile
import com.graphhopper.config.LMProfile
import com.graphhopper.config.Profile
import com.graphhopper.routing.WeightingFactory
import com.graphhopper.routing.ev.VehicleAccess
import com.graphhopper.routing.ev.VehicleSpeed
import com.graphhopper.routing.util.EncodingManager
import com.graphhopper.routing.weighting.FastestWeighting
import com.graphhopper.routing.weighting.Weighting
import com.graphhopper.util.CustomModel
import com.graphhopper.util.Instruction
import com.graphhopper.util.PMap
import il.co.israeltransit.offline.maps.OfflineMapStorage
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import java.util.Properties
import kotlin.math.roundToInt

class GraphHopperWalkingRouter(context: Context) {

    private val mapStorage = OfflineMapStorage(context.applicationContext)

    private data class ProfileSpec(
        val name: String,
        val vehicle: String,
        val weighting: String,
        val turnCosts: Boolean,
        val hasCh: Boolean,
        val hasLm: Boolean
    )

    companion object {
        private val lock = Any()

        @Volatile
        private var cachedHopper: GraphHopper? = null
        private var cachedGraphPath: String? = null
        private var cachedPropertiesTimestamp: Long = 0L
        private var cachedProfileName: String = "foot"
        private var cachedLoadFailed: Boolean = false
    }

    fun isAvailable(): Boolean {
        return mapStorage.isWalkingGraphAvailable()
    }

    private fun readProperties(propertiesFile: File): Properties {
        val props = Properties()
        if (!propertiesFile.isFile) return props
        try {
            FileInputStream(propertiesFile).use { fis ->
                props.load(fis)
            }
        } catch (_: Exception) {
        }
        return props
    }

    private fun parseProfileSpecs(props: Properties): List<ProfileSpec> {
        val candidates = mutableListOf<ProfileSpec>()
        val chProfiles = HashSet<String>()
        val lmProfiles = HashSet<String>()

        for (keyObj in props.stringPropertyNames()) {
            when {
                keyObj.startsWith("graph.profiles.ch.") && keyObj.endsWith(".version") -> {
                    val pName = keyObj.removePrefix("graph.profiles.ch.").removeSuffix(".version")
                    if (pName.isNotBlank()) chProfiles.add(pName)
                }
                keyObj.startsWith("graph.profiles.lm.") && keyObj.endsWith(".version") -> {
                    val pName = keyObj.removePrefix("graph.profiles.lm.").removeSuffix(".version")
                    if (pName.isNotBlank()) lmProfiles.add(pName)
                }
            }
        }

        val profilesRaw = props.getProperty("profiles", "").trim()
        if (profilesRaw.isNotEmpty()) {
            val entries = profilesRaw.split(Regex(",(?=name=)")).map { it.trim() }.filter { it.isNotEmpty() }
            val parsedEntries = entries.mapNotNull { entry ->
                var name = ""
                var vehicle = ""
                var weighting = ""
                var turnCosts = false

                for (part in entry.split("|")) {
                    val eqIdx = part.indexOf('=')
                    if (eqIdx <= 0) continue
                    val k = part.substring(0, eqIdx).trim()
                    val v = part.substring(eqIdx + 1).trim()
                    when (k) {
                        "name" -> name = v
                        "vehicle" -> vehicle = v
                        "weighting" -> weighting = v
                        "turnCosts" -> turnCosts = v.equals("true", ignoreCase = true)
                    }
                }

                val resolvedName = name.ifBlank { vehicle.ifBlank { "foot" } }
                val resolvedVehicle = vehicle.ifBlank { "foot" }
                val resolvedWeighting = weighting.ifBlank { "custom" }

                ProfileSpec(
                    name = resolvedName,
                    vehicle = resolvedVehicle,
                    weighting = resolvedWeighting,
                    turnCosts = turnCosts,
                    hasCh = resolvedName in chProfiles,
                    hasLm = resolvedName in lmProfiles
                )
            }

            val preferred = parsedEntries.firstOrNull {
                it.vehicle.equals("foot", ignoreCase = true) ||
                    it.name.contains("foot", ignoreCase = true)
            } ?: parsedEntries.firstOrNull()

            if (preferred != null) {
                candidates.add(preferred)
            }
        } else if (chProfiles.isNotEmpty() || lmProfiles.isNotEmpty()) {
            val inferredName = (chProfiles + lmProfiles).firstOrNull {
                it.contains("foot", ignoreCase = true)
            } ?: (chProfiles + lmProfiles).first()
            candidates.add(
                ProfileSpec(
                    name = inferredName,
                    vehicle = "foot",
                    weighting = "custom",
                    turnCosts = false,
                    hasCh = inferredName in chProfiles,
                    hasLm = inferredName in lmProfiles
                )
            )
        }

        // Fallbacks in case properties lacks profile metadata or CH/LM mismatches
        candidates.add(
            ProfileSpec(
                name = "foot",
                vehicle = "foot",
                weighting = "custom",
                turnCosts = false,
                hasCh = "foot" in chProfiles,
                hasLm = "foot" in lmProfiles
            )
        )
        candidates.add(
            ProfileSpec(
                name = "foot",
                vehicle = "foot",
                weighting = "fastest",
                turnCosts = false,
                hasCh = false,
                hasLm = false
            )
        )
        candidates.add(
            ProfileSpec(
                name = "foot",
                vehicle = "foot",
                weighting = "custom",
                turnCosts = false,
                hasCh = false,
                hasLm = false
            )
        )

        return candidates.distinct()
    }

    private fun createAndroidSafeWeighting(
        encodingManager: EncodingManager,
        vehicle: String?
    ): Weighting {
        val veh = vehicle?.takeIf { it.isNotBlank() } ?: "foot"
        val accessKey = VehicleAccess.key(veh)
        val speedKey = VehicleSpeed.key(veh)

        val accessEnc = if (encodingManager.hasEncodedValue(accessKey)) {
            encodingManager.getBooleanEncodedValue(accessKey)
        } else {
            encodingManager.getBooleanEncodedValue(VehicleAccess.key("foot"))
        }

        val speedEnc = if (encodingManager.hasEncodedValue(speedKey)) {
            encodingManager.getDecimalEncodedValue(speedKey)
        } else {
            encodingManager.getDecimalEncodedValue(VehicleSpeed.key("foot"))
        }

        return FastestWeighting(accessEnc, speedEnc)
    }

    private fun loadWithSpec(path: String, spec: ProfileSpec): GraphHopper {
        val footProfile = Profile(spec.name).apply {
            setVehicle(spec.vehicle)
            setWeighting(spec.weighting)
            setTurnCosts(spec.turnCosts)
            if (spec.weighting.equals("custom", ignoreCase = true)) {
                setCustomModel(CustomModel())
            }
        }

        val hopper = object : GraphHopper() {
            override fun createWeightingFactory(): WeightingFactory {
                val delegate = super.createWeightingFactory()
                return object : WeightingFactory {
                    override fun createWeighting(
                        profile: Profile,
                        requestHints: PMap,
                        disableTurnCosts: Boolean
                    ): Weighting {
                        return try {
                            delegate.createWeighting(profile, requestHints, disableTurnCosts)
                        } catch (_: Throwable) {
                            createAndroidSafeWeighting(getEncodingManager(), profile.vehicle)
                        }
                    }
                }
            }
        }

        hopper.setGraphHopperLocation(path)
        hopper.setAllowWrites(false)
        hopper.setProfiles(footProfile)

        if (spec.hasCh) {
            hopper.chPreparationHandler.setCHProfiles(CHProfile(spec.name))
        }
        if (spec.hasLm) {
            hopper.lmPreparationHandler.setLMProfiles(LMProfile(spec.name))
        }

        hopper.importOrLoad()
        return hopper
    }

    private fun getOrLoadHopper(): Pair<GraphHopper, String>? {
        if (!mapStorage.isWalkingGraphAvailable()) return null
        val graphDir = mapStorage.getGraphHopperDirectory()
        val propertiesFile = File(graphDir, "properties")
        val propsModified = if (propertiesFile.isFile) propertiesFile.lastModified() else graphDir.lastModified()
        val path = graphDir.absolutePath

        synchronized(lock) {
            val existing = cachedHopper
            if (existing != null &&
                cachedGraphPath == path &&
                cachedPropertiesTimestamp == propsModified
            ) {
                return existing to cachedProfileName
            }

            if (cachedLoadFailed &&
                cachedGraphPath == path &&
                cachedPropertiesTimestamp == propsModified
            ) {
                return null
            }

            try {
                existing?.close()
            } catch (_: Exception) {
            }
            cachedHopper = null
            cachedLoadFailed = false

            val props = readProperties(propertiesFile)
            val specs = parseProfileSpecs(props)

            for (spec in specs) {
                var candidate: GraphHopper? = null
                try {
                    candidate = loadWithSpec(path, spec)
                    cachedHopper = candidate
                    cachedGraphPath = path
                    cachedPropertiesTimestamp = propsModified
                    cachedProfileName = spec.name
                    cachedLoadFailed = false
                    return candidate to spec.name
                } catch (_: Throwable) {
                    try {
                        candidate?.close()
                    } catch (_: Throwable) {
                    }
                }
            }

            cachedHopper = null
            cachedGraphPath = path
            cachedPropertiesTimestamp = propsModified
            cachedLoadFailed = true
            return null
        }
    }

    fun findRoute(
        fromLat: Double,
        fromLon: Double,
        toLat: Double,
        toLon: Double
    ): WalkingRouteResult {
        if (!fromLat.isFinite() || !fromLon.isFinite() ||
            !toLat.isFinite() || !toLon.isFinite()
        ) {
            return WalkingRouteResult.InvalidInput("קואורדינטות לא תקינות לחישוב הליכה")
        }

        if (fromLat !in -90.0..90.0 || toLat !in -90.0..90.0 ||
            fromLon !in -180.0..180.0 || toLon !in -180.0..180.0
        ) {
            return WalkingRouteResult.InvalidInput("קואורדינטות מחוץ לטווח התקין")
        }

        val (hopper, activeProfileName) = getOrLoadHopper()
            ?: return WalkingRouteResult.NoRoute

        return try {
            val hebrewLocale = Locale.forLanguageTag("he")
            val request = GHRequest(fromLat, fromLon, toLat, toLon).apply {
                profile = activeProfileName
                locale = hebrewLocale
            }

            val response = hopper.route(request)
            if (response.hasErrors()) {
                return WalkingRouteResult.NoRoute
            }

            val bestPath = response.best
            val pointList = bestPath.points
            val points = ArrayList<WalkingPoint>(pointList.size())
            for (i in 0 until pointList.size()) {
                points.add(
                    WalkingPoint(
                        latitude = pointList.getLat(i),
                        longitude = pointList.getLon(i)
                    )
                )
            }

            val translation = hopper.translationMap.getWithFallBack(hebrewLocale)
            val instructions = ArrayList<WalkingInstruction>()
            for (instruction in bestPath.instructions) {
                val description = instruction.getTurnDescription(translation)?.trim().orEmpty()
                val streetName = instruction.name?.trim()?.takeIf { it.isNotEmpty() }

                if (description.isNotEmpty() || instruction.sign == Instruction.FINISH) {
                    val finalText = when {
                        instruction.sign == Instruction.FINISH && description.isEmpty() -> "הגעת ליעד"
                        else -> description
                    }
                    instructions.add(
                        WalkingInstruction(
                            text = finalText,
                            distanceMeters = instruction.distance,
                            streetName = streetName
                        )
                    )
                }
            }

            val distanceMeters = bestPath.distance
            val estimatedSeconds = (bestPath.time / 1000.0).roundToInt().coerceAtLeast(1)

            WalkingRouteResult.Success(
                WalkingRoute(
                    nodeIds = emptyList(),
                    points = points,
                    instructions = instructions,
                    distanceMeters = distanceMeters,
                    estimatedSeconds = estimatedSeconds
                )
            )
        } catch (_: Throwable) {
            WalkingRouteResult.NoRoute
        }
    }
}
