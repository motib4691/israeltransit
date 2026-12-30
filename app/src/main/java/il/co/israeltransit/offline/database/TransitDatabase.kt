package il.co.israeltransit.offline.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import il.co.israeltransit.offline.R
import java.io.*
import java.net.HttpURLConnection
import java.net.URL
import java.time.DayOfWeek
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream
import java.time.LocalDate

class TransitDatabase(context: Context) {
    private val appContext = context.applicationContext
    internal val context: Context get() = appContext
    private val storage = TransitStorage(appContext)

    private val databaseDirectory: File get() = storage.getSelectedDirectory()
    val databaseFile: File get() = File(databaseDirectory, DATABASE_NAME)
    private val temporaryFile: File get() = File(databaseDirectory, TEMPORARY_NAME)
    private val backupFile: File get() = File(databaseDirectory, BACKUP_NAME)

    data class ImportResult(val success: Boolean, val message: String)

    data class DatabaseStats(
        val stopCount: Int,
        val routeCount: Int,
        val tripCount: Long,
        val sizeBytes: Long
    )

    companion object {
        private const val DATABASE_NAME = "israel-transit.sqlite"
        private const val TEMPORARY_NAME = "israel-transit.tmp"
        private const val BACKUP_NAME = "israel-transit.backup"
        private const val MINIMUM_DATABASE_SIZE = 100L
        private const val BUFFER_SIZE = 64 * 1024
        const val SUPPORTED_FORMAT_VERSION = 7
        private val importLock = Any()
    }

    init {
        databaseDirectory.mkdirs()
    }

    private class ProgressCountingInputStream(
        input: InputStream,
        private val totalBytes: Long,
        private val phaseLabel: String,
        private val onProgress: ((Int, String) -> Unit)?
    ) : FilterInputStream(input) {
        private var bytesRead = 0L
        private var lastPercent = -1
        private var lastReportedBytes = 0L

        private fun report(added: Int) {
            if (added <= 0 || onProgress == null) return
            bytesRead += added
            if (totalBytes > 0L) {
                val pct = ((bytesRead * 85L) / totalBytes).toInt().coerceIn(0, 85)
                if (pct != lastPercent) {
                    lastPercent = pct
                    onProgress.invoke(pct, "$phaseLabel ($pct%)")
                }
            } else if (bytesRead - lastReportedBytes >= 512 * 1024L) {
                lastReportedBytes = bytesRead
                val mb = bytesRead / (1024.0 * 1024.0)
                onProgress.invoke(-1, String.format(java.util.Locale.US, "%s (%.1f MB)", phaseLabel, mb))
            }
        }

        override fun read(): Int {
            val b = super.read()
            if (b != -1) report(1)
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val count = super.read(b, off, len)
            if (count > 0) report(count)
            return count
        }
    }

    private fun resolveUriSize(uri: Uri): Long {
        try {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) {
                    val size = cursor.getLong(0)
                    if (size > 0L) return size
                }
            }
        } catch (_: Exception) {
        }
        try {
            appContext.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                if (afd.length > 0L) return afd.length
            }
        } catch (_: Exception) {
        }
        return -1L
    }

    fun isCompatibleTransitUri(uri: Uri, displayName: String?): Boolean {
        val lowerName = displayName?.lowercase().orEmpty()
        if (lowerName.contains("address") || lowerName.contains("map-pack") || lowerName.endsWith(".pmtiles") || lowerName.endsWith(".zip")) {
            return false
        }
        val nameLooksLikeTransit = lowerName.contains("israel-transit") ||
            lowerName.endsWith(".sqlite.gz") ||
            lowerName.endsWith(".sqlite")

        return try {
            appContext.contentResolver.openInputStream(uri)?.use { raw ->
                PushbackInputStream(BufferedInputStream(raw), 16).use { pushback ->
                    val header = ByteArray(16)
                    var count = 0
                    while (count < header.size) {
                        val r = pushback.read(header, count, header.size - count)
                        if (r <= 0) break
                        count += r
                    }
                    if (count < 2) return false

                    val isGzip = header[0] == 0x1f.toByte() && header[1] == 0x8b.toByte()
                    if (isGzip) {
                        pushback.unread(header, 0, count)
                        GZIPInputStream(pushback).use { gz ->
                            val inner = ByteArray(16)
                            var offset = 0
                            while (offset < inner.size) {
                                val r = gz.read(inner, offset, inner.size - offset)
                                if (r <= 0) break
                                offset += r
                            }
                            if (offset == 16) {
                                val expected = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
                                return inner.contentEquals(expected)
                            }
                        }
                        return false
                    }

                    if (count == 16) {
                        val expected = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
                        if (header.contentEquals(expected)) {
                            return nameLooksLikeTransit || lowerName.isBlank()
                        }
                    }
                    false
                }
            } ?: false
        } catch (_: Exception) {
            false
        }
    }

    fun importDatabase(
        uri: Uri,
        onProgress: ((Int, String) -> Unit)? = null
    ): ImportResult = synchronized(importLock) {
        return try {
            databaseDirectory.mkdirs()
            temporaryFile.delete()

            val totalBytes = resolveUriSize(uri)
            onProgress?.invoke(0, appContext.getString(R.string.db_reading_file))

            val rawInput = appContext.contentResolver.openInputStream(uri)
                ?: error(appContext.getString(R.string.db_cannot_read_selected_file))

            val countingInput = ProgressCountingInputStream(
                input = rawInput,
                totalBytes = totalBytes,
                phaseLabel = appContext.getString(R.string.db_extracting_and_copying),
                onProgress = onProgress
            )

            importFromStream(countingInput, totalBytes, onProgress)
        } catch (e: Exception) {
            temporaryFile.delete()
            if (!databaseFile.exists() && backupFile.exists()) {
                backupFile.renameTo(databaseFile)
            }
            ImportResult(
                false,
                appContext.getString(
                    R.string.db_import_failed,
                    e.message ?: appContext.getString(R.string.common_unknown_error)
                )
            )
        }
    }

    fun importDatabaseFromUrl(
        urlString: String,
        onProgress: ((Int, String) -> Unit)? = null
    ): ImportResult = synchronized(importLock) {
        var activeConnection: HttpURLConnection? = null
        return try {
            databaseDirectory.mkdirs()
            temporaryFile.delete()
            onProgress?.invoke(0, appContext.getString(R.string.db_connecting_github))

            var currentUrl = urlString
            var redirects = 0
            while (true) {
                val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 20_000
                    readTimeout = 45_000
                    setRequestProperty("User-Agent", "IsraelOfflineTransit-Android")
                }
                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (location.isNullOrBlank() || redirects >= 6) {
                        error(appContext.getString(R.string.db_server_redirect_failed))
                    }
                    currentUrl = URL(URL(currentUrl), location).toString()
                    redirects++
                    continue
                }
                if (code !in 200..299) {
                    conn.disconnect()
                    error(appContext.getString(R.string.db_server_error, code))
                }
                activeConnection = conn
                break
            }

            val conn = activeConnection!!
            val totalBytes = conn.contentLengthLong
            val rawStream = conn.inputStream
            val countingInput = ProgressCountingInputStream(
                input = rawStream,
                totalBytes = totalBytes,
                phaseLabel = appContext.getString(R.string.db_importing_and_extracting),
                onProgress = onProgress
            )

            importFromStream(countingInput, totalBytes, onProgress)
        } catch (_: SecurityException) {
            temporaryFile.delete()
            if (!databaseFile.exists() && backupFile.exists()) {
                backupFile.renameTo(databaseFile)
            }
            ImportResult(false, appContext.getString(R.string.db_no_network_permission))
        } catch (e: Exception) {
            temporaryFile.delete()
            if (!databaseFile.exists() && backupFile.exists()) {
                backupFile.renameTo(databaseFile)
            }
            val msg = e.message ?: appContext.getString(R.string.db_check_internet_or_manual)
            ImportResult(false, appContext.getString(R.string.db_network_import_failed, msg))
        } finally {
            try {
                activeConnection?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun checkAvailableSpace(requiredBytes: Long) {
        val available = try {
            StatFs(databaseDirectory.absolutePath).availableBytes
        } catch (_: Exception) {
            return
        }
        if (available < requiredBytes) {
            val needMb = (requiredBytes / (1024L * 1024L)).coerceAtLeast(1L)
            error(appContext.getString(R.string.db_insufficient_storage, needMb))
        }
    }

    private fun importFromStream(
        rawInput: InputStream,
        expectedBytes: Long,
        onProgress: ((Int, String) -> Unit)?
    ): ImportResult {
        BufferedInputStream(rawInput, BUFFER_SIZE).use { bufferedInput ->
            PushbackInputStream(bufferedInput, 2).use { pushback ->
                val signature = ByteArray(2)
                val count = pushback.read(signature)
                if (count > 0) pushback.unread(signature, 0, count)

                val isGzip = count == 2 && signature[0] == 0x1f.toByte() && signature[1] == 0x8b.toByte()
                val minRequiredBytes = if (expectedBytes > 0L) {
                    if (isGzip) expectedBytes * 4L + 5L * 1024L * 1024L
                    else expectedBytes + 5L * 1024L * 1024L
                } else {
                    50L * 1024L * 1024L
                }
                checkAvailableSpace(minRequiredBytes)

                val streamToRead = if (isGzip) {
                    BufferedInputStream(GZIPInputStream(pushback, BUFFER_SIZE), BUFFER_SIZE)
                } else {
                    pushback
                }

                BufferedOutputStream(FileOutputStream(temporaryFile), BUFFER_SIZE).use { output ->
                    streamToRead.copyTo(output, bufferSize = BUFFER_SIZE)
                    output.flush()
                }
            }
        }

        onProgress?.invoke(90, appContext.getString(R.string.db_validating_progress))
        quickValidateDatabase(temporaryFile)

        onProgress?.invoke(96, appContext.getString(R.string.db_installing_progress))
        backupFile.delete()
        var backedUp = false
        if (databaseFile.exists()) {
            check(databaseFile.renameTo(backupFile)) {
                appContext.getString(R.string.db_cannot_backup_existing)
            }
            backedUp = true
        }

        if (!temporaryFile.renameTo(databaseFile)) {
            if (backedUp && backupFile.exists()) backupFile.renameTo(databaseFile)
            error(appContext.getString(R.string.db_cannot_install_new))
        }

        backupFile.delete()
        onProgress?.invoke(100, appContext.getString(R.string.db_install_success_progress))
        return ImportResult(true, appContext.getString(R.string.db_install_success_message))
    }

    private fun quickValidateDatabase(file: File) {
        require(file.exists() && file.length() > MINIMUM_DATABASE_SIZE) {
            appContext.getString(R.string.db_file_empty_or_too_small)
        }

        val database = SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        try {
            database.rawQuery("PRAGMA quick_check(1)", null).use { cursor ->
                require(cursor.moveToFirst() && cursor.getString(0).equals("ok", ignoreCase = true)) {
                    appContext.getString(R.string.db_sqlite_check_failed)
                }
            }

            val formatVersion = TransitV6Codec.readFormatVersion(database)
            require(formatVersion == SUPPORTED_FORMAT_VERSION) {
                if (formatVersion > SUPPORTED_FORMAT_VERSION) {
                    appContext.getString(R.string.db_unsupported_newer_version, formatVersion)
                } else {
                    appContext.getString(R.string.db_unsupported_older_version, SUPPORTED_FORMAT_VERSION)
                }
            }

            for (table in TransitV6Codec.REQUIRED_TABLES) {
                database.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", arrayOf(table)).use {
                    require(it.moveToFirst()) {
                        appContext.getString(R.string.db_missing_required_table, table)
                    }
                }
            }

            database.rawQuery(
                "SELECT (SELECT COUNT(*) FROM route_patterns), (SELECT COUNT(*) FROM pattern_schedules)",
                null
            ).use { cursor ->
                require(cursor.moveToFirst() && cursor.getLong(0) > 0L && cursor.getLong(0) == cursor.getLong(1)) {
                    appContext.getString(R.string.db_invalid_routes_schedules)
                }
            }
        } finally {
            database.close()
        }
    }

    @Synchronized
    fun getDatabaseStats(): DatabaseStats? {
        val db = openReadOnly() ?: return null
        return try {
            val stopCount = db.rawQuery("SELECT COUNT(*) FROM stops", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
            val routeCount = db.rawQuery("SELECT COUNT(*) FROM routes", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
            val tripCount = db.rawQuery("SELECT COALESCE(SUM(trip_count), 0) FROM pattern_schedules", null).use { c ->
                if (c.moveToFirst()) c.getLong(0) else 0L
            }
            DatabaseStats(
                stopCount = stopCount,
                routeCount = routeCount,
                tripCount = tripCount,
                sizeBytes = databaseFile.length()
            )
        } catch (_: Exception) {
            null
        } finally {
            db.close()
        }
    }

    @Synchronized
    fun getMaxServiceDateInt(): Int? {
        val db = openReadOnly() ?: return null
        return try {
            TransitV6Codec.queryDateBounds(db)?.second
        } catch (_: Exception) {
            null
        } finally {
            db.close()
        }
    }

    @Synchronized fun isDatabaseAvailable(): Boolean = databaseFile.exists() && databaseFile.length() > MINIMUM_DATABASE_SIZE
    @Synchronized fun getDatabasePath(): String? = if (isDatabaseAvailable()) databaseFile.absolutePath else null
    @Synchronized fun getLastUpdateDate(): Long = if (isDatabaseAvailable()) databaseFile.lastModified() else 0L

    @Synchronized
    fun getDatabaseStamp(): String {
        val file = databaseFile
        return if (file.exists()) {
            "${file.absolutePath}|${file.lastModified()}|${file.length()}"
        } else {
            ""
        }
    }

    @Synchronized
    fun openReadOnly(): SQLiteDatabase? {
        if (!isDatabaseAvailable()) return null
        return try {
            SQLiteDatabase.openDatabase(databaseFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        } catch (_: Exception) {
            null
        }
    }
}

object TransitV6Codec {

    val REQUIRED_TABLES = listOf(
        "agency",
        "routes",
        "stops",
        "calendar",
        "calendar_dates",
        "headsigns",
        "route_patterns",
        "route_pattern_stops",
        "timing_profiles",
        "pattern_schedules",
        "shape_geoms",
        "pattern_shapes",
        "fare_tiers"
    )

    class DecodedProfile(
        val arrOffsets: IntArray,
        val depOffsets: IntArray
    )

    class DecodedSchedule(
        val startSecs: IntArray,
        val serviceIndices: IntArray,
        val profileIds: IntArray,
        val headsignIndices: IntArray
    )

    fun readFormatVersion(db: SQLiteDatabase): Int {
        return try {
            db.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='import_metadata'",
                null
            ).use { exists ->
                if (!exists.moveToFirst()) return 0
            }
            db.rawQuery(
                "SELECT value FROM import_metadata WHERE key = 'format_version' LIMIT 1",
                null
            ).use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.toIntOrNull() ?: 0 else 0
            }
        } catch (_: Exception) {
            0
        }
    }

    fun readUvarint(buf: ByteArray, startPos: Int): Long {
        var result = 0
        var shift = 0
        var pos = startPos
        while (true) {
            val b = buf[pos++].toInt() and 0xFF
            result = result or ((b and 0x7F) shl shift)
            if (b < 0x80) {
                return (result.toLong() shl 32) or (pos.toLong() and 0xFFFFFFFFL)
            }
            shift += 7
        }
    }

    fun readSvarint(buf: ByteArray, startPos: Int): Long {
        val packed = readUvarint(buf, startPos)
        val raw = (packed shr 32).toInt()
        val pos = packed.toInt()
        val signed = (raw ushr 1) xor -(raw and 1)
        return (signed.toLong() shl 32) or (pos.toLong() and 0xFFFFFFFFL)
    }

    fun decodeProfile(stopCount: Int, blob: ByteArray): DecodedProfile {
        val arrOffsets = IntArray(stopCount)
        val depOffsets = IntArray(stopCount)
        var pos = 0
        var prevDep = 0
        for (i in 0 until stopCount) {
            val pArr = readSvarint(blob, pos)
            val dArr = (pArr shr 32).toInt()
            pos = pArr.toInt()

            val pDwell = readSvarint(blob, pos)
            val dwell = (pDwell shr 32).toInt()
            pos = pDwell.toInt()

            val arrOff = prevDep + dArr
            val depOff = arrOff + dwell
            arrOffsets[i] = arrOff
            depOffsets[i] = depOff
            prevDep = depOff
        }
        return DecodedProfile(arrOffsets, depOffsets)
    }

    fun decodeSchedule(tripCount: Int, blob: ByteArray): DecodedSchedule {
        val startSecs = IntArray(tripCount)
        val serviceIndices = IntArray(tripCount)
        val profileIds = IntArray(tripCount)
        val headsignIndices = IntArray(tripCount)
        var pos = 0
        var prevStart = 0
        for (i in 0 until tripCount) {
            val pStart = readUvarint(blob, pos)
            val curStart = prevStart + (pStart shr 32).toInt()
            pos = pStart.toInt()

            val pService = readUvarint(blob, pos)
            val serviceIdx = (pService shr 32).toInt()
            pos = pService.toInt()

            val pProfile = readUvarint(blob, pos)
            val profileId = (pProfile shr 32).toInt()
            pos = pProfile.toInt()

            val pHeadsign = readUvarint(blob, pos)
            val headsignIdx = (pHeadsign shr 32).toInt()
            pos = pHeadsign.toInt()

            startSecs[i] = curStart
            serviceIndices[i] = serviceIdx
            profileIds[i] = profileId
            headsignIndices[i] = headsignIdx
            prevStart = curStart
        }
        return DecodedSchedule(startSecs, serviceIndices, profileIds, headsignIndices)
    }

    fun decodeShapeBlob(blob: ByteArray): List<Pair<Double, Double>> {
        if (blob.isEmpty()) return emptyList()
        val mode = blob[0].toInt() and 0xFF
        val payload: ByteArray
        var pos: Int
        when (mode) {
            0 -> {
                payload = blob
                pos = 1
            }
            1 -> {
                payload = ByteArrayInputStream(blob, 1, blob.size - 1).use { bis ->
                    InflaterInputStream(bis).use { it.readBytes() }
                }
                pos = 0
            }
            else -> return emptyList()
        }
        if (pos >= payload.size) return emptyList()

        val pCount = readUvarint(payload, pos)
        val count = (pCount shr 32).toInt()
        pos = pCount.toInt()
        if (count <= 0) return emptyList()

        val points = ArrayList<Pair<Double, Double>>(count)
        var curLat = 0
        var curLon = 0
        for (i in 0 until count) {
            val pLat = readSvarint(payload, pos)
            val dLat = (pLat shr 32).toInt()
            pos = pLat.toInt()

            val pLon = readSvarint(payload, pos)
            val dLon = (pLon shr 32).toInt()
            pos = pLon.toInt()

            curLat += dLat
            curLon += dLon
            points.add((curLat / 100000.0) to (curLon / 100000.0))
        }
        return points
    }

    fun toDateInt(date: LocalDate): Int {
        return date.year * 10000 + date.monthValue * 100 + date.dayOfMonth
    }

    fun fromDateInt(dateInt: Int): LocalDate? {
        if (dateInt < 19000101 || dateInt > 29991231) return null
        return try {
            LocalDate.of(dateInt / 10000, (dateInt / 100) % 100, dateInt % 100)
        } catch (_: Exception) {
            null
        }
    }

    fun weekdayBit(dayOfWeek: DayOfWeek): Int = 1 shl (dayOfWeek.value - 1)

    fun queryDateBounds(db: SQLiteDatabase): Pair<Int, Int>? {
        return try {
            db.rawQuery(
                "SELECT MIN(start_date), MAX(end_date) FROM calendar",
                null
            ).use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0) && !cursor.isNull(1)) {
                    val minD = cursor.getInt(0)
                    val maxD = cursor.getInt(1)
                    if (minD in 19000101..maxD) minD to maxD else null
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun resolveEffectiveDate(
        db: SQLiteDatabase,
        targetDate: LocalDate,
        bounds: Pair<Int, Int>? = queryDateBounds(db)
    ): LocalDate {
        if (bounds == null) return targetDate
        val (minDateInt, maxDateInt) = bounds
        val targetInt = toDateInt(targetDate)
        if (targetInt in minDateInt..maxDateInt) {
            return targetDate
        }

        val minDate = fromDateInt(minDateInt) ?: return targetDate
        val maxDate = fromDateInt(maxDateInt) ?: return targetDate
        val anchor = if (targetInt > maxDateInt) maxDate else minDate
        val desiredDow = targetDate.dayOfWeek
        val bit = weekdayBit(desiredDow)

        var candidate = anchor
        val step = if (targetInt > maxDateInt) -1L else 1L
        var foundFirst: LocalDate? = null
        for (i in 0 until 7) {
            if (candidate.dayOfWeek == desiredDow) {
                foundFirst = candidate
                break
            }
            candidate = candidate.plusDays(step)
        }
        val base = foundFirst ?: return targetDate

        // Search up to 3 matching weekdays inside [minDate, maxDate] to pick a full active week
        var bestDate = base
        var bestCount = -1
        for (weekOffset in 0L..2L) {
            val checkDate = base.plusDays(weekOffset * 7L * step)
            val checkInt = toDateInt(checkDate)
            if (checkInt !in minDateInt..maxDateInt) break
            val count = try {
                db.rawQuery(
                    """
                    SELECT COUNT(*) FROM calendar
                    WHERE start_date <= ? AND end_date >= ? AND (weekday_mask & ?) != 0
                    """.trimIndent(),
                    arrayOf(checkInt.toString(), checkInt.toString(), bit.toString())
                ).use { c ->
                    if (c.moveToFirst()) c.getInt(0) else 0
                }
            } catch (_: Exception) {
                0
            }
            if (count > bestCount) {
                bestCount = count
                bestDate = checkDate
            }
        }
        return bestDate
    }

    fun loadActiveServiceIndices(
        db: SQLiteDatabase,
        effectiveDate: LocalDate
    ): Set<Int> {
        val dateInt = toDateInt(effectiveDate)
        val dateStr = dateInt.toString()
        val bit = weekdayBit(effectiveDate.dayOfWeek).toString()
        val result = HashSet<Int>(512)

        db.rawQuery(
            """
            SELECT service_idx FROM calendar
            WHERE start_date <= ? AND end_date >= ? AND (weekday_mask & ?) != 0
            """.trimIndent(),
            arrayOf(dateStr, dateStr, bit)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(cursor.getInt(0))
            }
        }

        try {
            db.rawQuery(
                "SELECT service_idx, exception_type FROM calendar_dates WHERE date = ?",
                arrayOf(dateStr)
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val sIdx = cursor.getInt(0)
                    val exType = cursor.getInt(1)
                    if (exType == 1) {
                        result.add(sIdx)
                    } else if (exType == 2) {
                        result.remove(sIdx)
                    }
                }
            }
        } catch (_: Exception) {
        }

        return result
    }
}
