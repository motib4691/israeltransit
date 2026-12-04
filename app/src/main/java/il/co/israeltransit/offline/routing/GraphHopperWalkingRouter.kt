package il.co.israeltransit.offline.routing

import android.content.Context
import com.graphhopper.GHRequest
import com.graphhopper.GraphHopper
import com.graphhopper.GraphHopperConfig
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
import il.co.israeltransit.offline.maps.OfflineMapStorage
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import java.util.Properties
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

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
        private const val MAX_CACHE_ENTRIES = 300
        private const val MAX_VISITED_NODES_LIMIT = 120_000

        private val lock = Any()
        private val cacheLock = Any()

        @Volatile
        private var cachedHopper: GraphHopper? = null
        private var cachedGraphPath: String? = null
        private var cachedPropertiesTimestamp: Long = 0L
        private var cachedProfileName: String = "foot"
        private var cachedLoadFailed: Boolean = false
        private var lastLoadErrorMessage: String? = null

        private var routeCacheGraphStamp: String = ""
        private val routeCache = object : LinkedHashMap<String, WalkingRouteResult>(128, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, WalkingRouteResult>?): Boolean {
                return size > MAX_CACHE_ENTRIES
            }
        }
    }

    fun isAvailable(): Boolean {
        return mapStorage.isWalkingGraphAvailable()
    }

    fun warmUp() {
        if (isAvailable()) {
            getOrLoadHopper()
        }
    }

    fun getLastLoadError(): String? = lastLoadErrorMessage

    private fun resolveGraphDirectory(rootDir: File): File {
        if (File(rootDir, "properties").isFile || File(rootDir, "nodes").isFile) {
            return rootDir
        }
        val nested = rootDir.listFiles()?.firstOrNull { child ->
            child.isDirectory && (File(child, "properties").isFile || File(child, "nodes").isFile)
        }
        return nested ?: rootDir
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

    private fun inferDefaultVehicleFromProperties(props: Properties): String {
        val encodedRaw = props.getProperty("graph.encoded_values", "")
        return when {
            encodedRaw.contains("foot") -> "foot"
            encodedRaw.contains("hike") -> "hike"
            encodedRaw.contains("pedestrian") -> "pedestrian"
            else -> "foot"
        }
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

        val defaultVehicle = inferDefaultVehicleFromProperties(props)
        val profilesRaw = props.getProperty("profiles", "").trim()

        if (profilesRaw.isNotEmpty()) {
            if (profilesRaw.contains("name=")) {
                val entries = profilesRaw.split(Regex(",(?=name=)")).map { it.trim() }.filter { it.isNotEmpty() }
                val parsedEntries = entries.mapNotNull { entry ->
                    var name = ""
                    var vehicle = ""
                    var weighting = ""
                    var turnCosts = false

                    val cleanEntry = entry.substringBefore("|hints=").substringBefore("hints=")
                    for (part in cleanEntry.split("|")) {
                        val eqIdx = part.indexOf('=')
                        if (eqIdx <= 0) continue
                        val k = part.substring(0, eqIdx).trim()
                        val v = part.substring(eqIdx + 1).trim()
                        when (k) {
                            "name" -> name = v
                            "vehicle" -> vehicle = v
                            "weighting" -> weighting = v
                            "turnCosts", "turn_costs" -> turnCosts = v.equals("true", ignoreCase = true)
                        }
                    }

                    val resolvedName = name.ifBlank { vehicle.ifBlank { "foot" } }
                    val resolvedVehicle = vehicle.ifBlank {
                        if (resolvedName in listOf("foot", "hike", "pedestrian")) resolvedName else defaultVehicle
                    }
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
                    if (preferred.hasCh || preferred.hasLm) {
                        candidates.add(preferred.copy(hasCh = false, hasLm = false))
                    }
                }
            } else {
                // פורמט GraphHopper 8.0: "foot|-123456789,car|987654321"
                val gh8ProfileNames = profilesRaw.split(",")
                    .map { it.substringBefore("|").trim() }
                    .filter { it.isNotEmpty() }

                val preferredName = gh8ProfileNames.firstOrNull {
                    it.contains("foot", ignoreCase = true) ||
                        it.contains("walk", ignoreCase = true) ||
                        it.contains("pedestrian", ignoreCase = true)
                } ?: gh8ProfileNames.firstOrNull()

                if (preferredName != null) {
                    val v = if (preferredName in listOf("foot", "hike", "pedestrian")) preferredName else defaultVehicle
                    candidates.add(
                        ProfileSpec(
                            name = preferredName,
                            vehicle = v,
                            weighting = "custom",
                            turnCosts = false,
                            hasCh = preferredName in chProfiles,
                            hasLm = preferredName in lmProfiles
                        )
                    )
                    candidates.add(
                        ProfileSpec(
                            name = preferredName,
                            vehicle = v,
                            weighting = "custom",
                            turnCosts = false,
                            hasCh = false,
                            hasLm = false
                        )
                    )
                    candidates.add(
                        ProfileSpec(
                            name = preferredName,
                            vehicle = v,
                            weighting = "custom",
                            turnCosts = true,
                            hasCh = preferredName in chProfiles,
                            hasLm = preferredName in lmProfiles
                        )
                    )
                }
            }
        }

        if (chProfiles.isNotEmpty() || lmProfiles.isNotEmpty()) {
            val inferredName = (chProfiles + lmProfiles).firstOrNull {
                it.contains("foot", ignoreCase = true)
            } ?: (chProfiles + lmProfiles).first()
            candidates.add(
                ProfileSpec(
                    name = inferredName,
                    vehicle = defaultVehicle,
                    weighting = "custom",
                    turnCosts = false,
                    hasCh = inferredName in chProfiles,
                    hasLm = inferredName in lmProfiles
                )
            )
            candidates.add(
                ProfileSpec(
                    name = inferredName,
                    vehicle = defaultVehicle,
                    weighting = "custom",
                    turnCosts = false,
                    hasCh = false,
                    hasLm = false
                )
            )
        }

        candidates.add(
            ProfileSpec(
                name = "foot",
                vehicle = defaultVehicle,
                weighting = "custom",
                turnCosts = false,
                hasCh = "foot" in chProfiles,
                hasLm = "foot" in lmProfiles
            )
        )
        candidates.add(
            ProfileSpec(
                name = "foot",
                vehicle = defaultVehicle,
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
        val preferredVehicles = listOfNotNull(
            vehicle?.takeIf { it.isNotBlank() },
            "foot",
            "hike",
            "pedestrian",
            "roads"
        ).distinct()

        var accessEnc: BooleanEncodedValue? = null
        var speedEnc: DecimalEncodedValue? = null

        for (v in preferredVehicles) {
            val aKey = VehicleAccess.key(v)
            if (accessEnc == null && encodingManager.hasEncodedValue(aKey)) {
                accessEnc = encodingManager.getBooleanEncodedValue(aKey)
            }
            val sKey = VehicleSpeed.key(v)
            if (speedEnc == null && encodingManager.hasEncodedValue(sKey)) {
                speedEnc = encodingManager.getDecimalEncodedValue(sKey)
            }
        }

        if (accessEnc == null) {
            for (fallbackKey in listOf("foot_access", "foot_road_access", "pedestrian_access", "road_access", "access")) {
                if (encodingManager.hasEncodedValue(fallbackKey)) {
                    accessEnc = encodingManager.getEncodedValue(fallbackKey, BooleanEncodedValue::class.java)
                    break
                }
            }
        }

        if (speedEnc == null) {
            for (fallbackKey in listOf("foot_average_speed", "hike_average_speed", "pedestrian_average_speed", "max_speed", "average_speed")) {
                if (encodingManager.hasEncodedValue(fallbackKey)) {
                    speedEnc = encodingManager.getEncodedValue(fallbackKey, DecimalEncodedValue::class.java)
                    break
                }
            }
        }

        return FastestWeighting(
            accessEnc ?: encodingManager.getBooleanEncodedValue(VehicleAccess.key("foot")),
            speedEnc ?: encodingManager.getDecimalEncodedValue(VehicleSpeed.key("foot"))
        )
    }

    private fun loadWithSpec(path: String, spec: ProfileSpec, useMmap: Boolean): GraphHopper {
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

        val ghConfig = GraphHopperConfig().apply {
            putObject("graph.skip_profile_match_check", true)
            if (useMmap) {
                putObject("graph.dataaccess.default_type", "MMAP")
            }
        }
        hopper.init(ghConfig)

        hopper.setGraphHopperLocation(path)
        hopper.setAllowWrites(false)
        hopper.setProfiles(footProfile)

        if (spec.hasCh) {
            hopper.chPreparationHandler.setCHProfiles(CHProfile(spec.name))
        }
        if (spec.hasLm) {
            hopper.lmPreparationHandler.setLMProfiles(LMProfile(spec.name))
        }

        check(hopper.load()) {
            "לא ניתן לטעון את גרף ההליכה מ-$path"
        }
        return hopper
    }

    private fun getOrLoadHopper(): Pair<GraphHopper, String>? {
        if (!mapStorage.isWalkingGraphAvailable()) return null
        val graphDir = resolveGraphDirectory(mapStorage.getGraphHopperDirectory())
        val propertiesFile = File(graphDir, "properties")
        val propsModified = if (propertiesFile.isFile) propertiesFile.lastModified() else graphDir.lastModified()
        val path = graphDir.absolutePath
        val stamp = "$path|$propsModified"

        synchronized(cacheLock) {
            if (routeCacheGraphStamp != stamp) {
                routeCacheGraphStamp = stamp
                routeCache.clear()
            }
        }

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
            var lastError: String? = null

            // עדיפות ראשונה ל-MMAP כדי למנוע חריגת זיכרון (OOM) במכשירי אנדרואיד
            for (useMmap in listOf(true, false)) {
                for (spec in specs) {
                    var candidate: GraphHopper? = null
                    try {
                        candidate = loadWithSpec(path, spec, useMmap)
                        cachedHopper = candidate
                        cachedGraphPath = path
                        cachedPropertiesTimestamp = propsModified
                        cachedProfileName = spec.name
                        cachedLoadFailed = false
                        lastLoadErrorMessage = null
                        return candidate to spec.name
                    } catch (t: Throwable) {
                        lastError = "${t::class.java.simpleName}: ${t.message}"
                        try {
                            candidate?.close()
                        } catch (_: Throwable) {
                        }
                    }
                }
            }

            cachedHopper = null
            cachedGraphPath = path
            cachedPropertiesTimestamp = propsModified
            cachedLoadFailed = true
            lastLoadErrorMessage = lastError
            return null
        }
    }

    private fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val earthRadius = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2.0).let { it * it } +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2.0).let { it * it }
        return earthRadius * 2.0 * atan2(sqrt(a), sqrt(1.0 - a))
    }

    private fun calculateBearingDegrees(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val dLambda = Math.toRadians(lon2 - lon1)
        val y = sin(dLambda) * cos(phi2)
        val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLambda)
        val deg = Math.toDegrees(atan2(y, x))
        return (deg + 360.0) % 360.0
    }

    private fun compassDirectionHebrew(bearingDegrees: Double): String {
        val normalized = ((bearingDegrees % 360.0) + 360.0) % 360.0
        val sector = ((normalized + 22.5) / 45.0).toInt() % 8
        return when (sector) {
            0 -> "צפונה"
            1 -> "צפון-מזרחה"
            2 -> "מזרחה"
            3 -> "דרום-מזרחה"
            4 -> "דרומה"
            5 -> "דרום-מערבה"
            6 -> "מערבה"
            else -> "צפון-מערבה"
        }
    }

    private fun resolveInitialDirectionText(points: List<WalkingPoint>): String? {
        if (points.size < 2) return null
        val start = points.first()
        var target = points[1]
        for (i in 1 until points.size) {
            val cand = points[i]
            val dist = haversineMeters(start.latitude, start.longitude, cand.latitude, cand.longitude)
            target = cand
            if (dist >= 12.0) break
        }
        val d = haversineMeters(start.latitude, start.longitude, target.latitude, target.longitude)
        if (d < 2.0) return null
        val bearing = calculateBearingDegrees(start.latitude, start.longitude, target.latitude, target.longitude)
        return compassDirectionHebrew(bearing)
    }

    private fun translateFallbackEnglish(text: String): String {
        var out = text.trim()
        if (out.isEmpty()) return out
        val replacements = listOf(
            "Turn sharp left onto" to "פנה פנייה חדה שמאלה אל",
            "Turn sharp right onto" to "פנה פנייה חדה ימינה אל",
            "Turn slight left onto" to "פנה קלות שמאלה אל",
            "Turn slight right onto" to "פנה קלות ימינה אל",
            "Turn left onto" to "פנה שמאלה אל",
            "Turn right onto" to "פנה ימינה אל",
            "Keep left onto" to "היצמד לשמאל אל",
            "Keep right onto" to "היצמד לימין אל",
            "Continue onto" to "המשך אל",
            "Turn sharp left" to "פנה פנייה חדה שמאלה",
            "Turn sharp right" to "פנה פנייה חדה ימינה",
            "Turn slight left" to "פנה קלות שמאלה",
            "Turn slight right" to "פנה קלות ימינה",
            "Turn left" to "פנה שמאלה",
            "Turn right" to "פנה ימינה",
            "Keep left" to "היצמד לשמאל",
            "Keep right" to "היצמד לימין",
            "Continue" to "המשך ישר",
            "Arrive at destination" to "הגעת ליעד",
            "You have arrived" to "הגעת ליעד"
        )
        for ((en, he) in replacements) {
            if (out.startsWith(en, ignoreCase = true)) {
                val rest = out.substring(en.length).trim()
                out = if (rest.isNotEmpty()) "$he $rest" else he
                break
            }
        }
        return out
    }

    private fun cacheKeyFor(fromLat: Double, fromLon: Double, toLat: Double, toLon: Double): String {
        return String.format(Locale.US, "%.5f,%.5f>%.5f,%.5f", fromLat, fromLon, toLat, toLon)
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

        val directAirDist = haversineMeters(fromLat, fromLon, toLat, toLon)
        if (directAirDist <= 5.0) {
            val pts = listOf(
                WalkingPoint(fromLat, fromLon),
                WalkingPoint(toLat, toLon)
            )
            return WalkingRouteResult.Success(
                WalkingRoute(
                    nodeIds = emptyList(),
                    points = pts,
                    instructions = listOf(
                        WalkingInstruction("היעד נמצא ממש בסמוך לנקודת המוצא", directAirDist, null)
                    ),
                    distanceMeters = directAirDist,
                    estimatedSeconds = 5
                )
            )
        }

        val (hopper, activeProfileName) = getOrLoadHopper()
            ?: return WalkingRouteResult.NoRoute

        val cacheKey = cacheKeyFor(fromLat, fromLon, toLat, toLon)
        synchronized(cacheLock) {
            routeCache[cacheKey]?.let { return it }
        }

        return try {
            val hebrewLocale = Locale.forLanguageTag("he")
            val baseRequest = GHRequest(fromLat, fromLon, toLat, toLon).apply {
                profile = activeProfileName
                locale = hebrewLocale
                putHint(Parameters.Routing.MAX_VISITED_NODES, MAX_VISITED_NODES_LIMIT)
            }

            var response = hopper.route(baseRequest)
            if (response.hasErrors()) {
                try {
                    val fallbackRequest = GHRequest(fromLat, fromLon, toLat, toLon).apply {
                        profile = activeProfileName
                        locale = hebrewLocale
                        putHint(Parameters.Routing.MAX_VISITED_NODES, MAX_VISITED_NODES_LIMIT)
                        putHint(Parameters.CH.DISABLE, true)
                    }
                    val fallbackResp = hopper.route(fallbackRequest)
                    if (!fallbackResp.hasErrors()) {
                        response = fallbackResp
                    }
                } catch (_: Throwable) {
                }
            }

            if (response.hasErrors()) {
                lastLoadErrorMessage = response.errors.firstOrNull()?.message
                synchronized(cacheLock) {
                    routeCache[cacheKey] = WalkingRouteResult.NoRoute
                }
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

            val initialCompassDir = resolveInitialDirectionText(points)
            val translation = hopper.translationMap.getWithFallBack(hebrewLocale)
            val instructions = ArrayList<WalkingInstruction>()

            bestPath.instructions.forEachIndexed { idx, instruction ->
                val rawDescription = instruction.getTurnDescription(translation)?.trim().orEmpty()
                val description = translateFallbackEnglish(rawDescription)
                val streetName = instruction.name?.trim()?.takeIf { it.isNotEmpty() }

                if (description.isNotEmpty() || instruction.sign == Instruction.FINISH) {
                    val baseText = when {
                        instruction.sign == Instruction.FINISH && description.isEmpty() -> "הגעת ליעד"
                        idx == 0 && initialCompassDir != null -> {
                            val hasTurn = description.contains("ימינה") ||
                                description.contains("שמאלה") ||
                                description.contains("כיכר") ||
                                description.contains("מעגל")
                            if (hasTurn) {
                                "$description (לכיוון $initialCompassDir)"
                            } else if (streetName != null) {
                                "צא לדרך לכיוון $initialCompassDir אל $streetName"
                            } else {
                                "צא לדרך לכיוון $initialCompassDir"
                            }
                        }
                        else -> description
                    }

                    val finalText = if (
                        streetName != null &&
                        instruction.sign != Instruction.FINISH &&
                        !baseText.contains(streetName)
                    ) {
                        "$baseText אל $streetName"
                    } else {
                        baseText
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

            val result = WalkingRouteResult.Success(
                WalkingRoute(
                    nodeIds = emptyList(),
                    points = points,
                    instructions = instructions,
                    distanceMeters = distanceMeters,
                    estimatedSeconds = estimatedSeconds
                )
            )
            synchronized(cacheLock) {
                routeCache[cacheKey] = result
            }
            result
        } catch (t: Throwable) {
            lastLoadErrorMessage = "${t::class.java.simpleName}: ${t.message}"
            WalkingRouteResult.NoRoute
        }
    }
}
