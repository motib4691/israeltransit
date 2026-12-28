package il.co.israeltransit.offline.maps

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import il.co.israeltransit.offline.R
import il.co.israeltransit.offline.database.TransitStorage
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.io.PushbackInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

class OfflineMapStorage(context: Context) {

    private val appContext = context.applicationContext
    private val transitStorage = TransitStorage(appContext)

    companion object {
        const val MAP_FILE_NAME = "israel-basemap.pmtiles"
        const val MAP_PACK_FILE_NAME = "israel-map-pack.zip"
        const val ADDRESSES_DB_NAME = "israel-addresses.sqlite"
        const val GRAPHHOPPER_DIR_NAME = "graphhopper-foot"
        const val CUSTOM_MBTILES_FILE_NAME = "israel-custom-map.mbtiles"
        const val CUSTOM_PMTILES_FILE_NAME = "israel-custom-map.pmtiles"

        private const val TEMP_FILE_NAME = "$MAP_FILE_NAME.importing"
        private const val BACKUP_FILE_NAME = "$MAP_FILE_NAME.previous"
        private const val CUSTOM_TEMP_FILE_NAME = "israel-custom-map.importing"
        private const val CUSTOM_BACKUP_FILE_NAME = "israel-custom-map.previous"
        private const val PACK_DOWNLOAD_TEMP = "israel-map-pack.download.tmp"
        private const val PACK_STAGING_DIR = "israel-map-pack.staging.tmp"
        private const val ADDRESSES_BACKUP_NAME = "$ADDRESSES_DB_NAME.previous"
        private const val GRAPHHOPPER_BACKUP_NAME = "$GRAPHHOPPER_DIR_NAME.previous"

        private const val MINIMUM_HEADER_SIZE = 127L
        private const val BUFFER_SIZE = 64 * 1024
        private val importLock = Any()
    }

    data class ImportResult(
        val success: Boolean,
        val message: String
    )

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
            } else if (bytesRead - lastReportedBytes >= 1024 * 1024L) {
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

    fun getMapFile(): File {
        return File(
            transitStorage.getSelectedDirectory(),
            MAP_FILE_NAME
        )
    }

    fun getCustomMbtilesFile(): File {
        return File(
            transitStorage.getSelectedDirectory(),
            CUSTOM_MBTILES_FILE_NAME
        )
    }

    fun getCustomPmtilesFile(): File {
        return File(
            transitStorage.getSelectedDirectory(),
            CUSTOM_PMTILES_FILE_NAME
        )
    }

    fun getCustomMapFile(): File? {
        if (transitStorage.hasUnavailableSelectedLocation()) {
            return null
        }

        return try {
            val mbtiles = getCustomMbtilesFile()
            if (mbtiles.isFile && mbtiles.length() > 100L) {
                return mbtiles
            }
            val pmtiles = getCustomPmtilesFile()
            if (pmtiles.isFile && pmtiles.length() >= MINIMUM_HEADER_SIZE) {
                return pmtiles
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    fun getActiveMapFile(): File {
        return getCustomMapFile() ?: getMapFile()
    }

    fun isCustomMapAvailable(): Boolean {
        return getCustomMapFile() != null
    }

    fun isBaseMapAvailable(): Boolean {
        if (transitStorage.hasUnavailableSelectedLocation()) {
            return false
        }

        val file = getMapFile()

        return try {
            file.isFile && file.length() >= MINIMUM_HEADER_SIZE
        } catch (_: Exception) {
            false
        }
    }

    fun getCustomMapSizeBytes(): Long {
        return getCustomMapFile()?.length() ?: 0L
    }

    fun removeCustomMap(): Boolean = synchronized(importLock) {
        if (transitStorage.hasUnavailableSelectedLocation()) {
            return false
        }
        var ok = true
        val mbtiles = getCustomMbtilesFile()
        if (mbtiles.exists() && !mbtiles.delete()) ok = false
        val pmtiles = getCustomPmtilesFile()
        if (pmtiles.exists() && !pmtiles.delete()) ok = false
        ok
    }

    fun getAddressesFile(): File {
        return File(
            transitStorage.getSelectedDirectory(),
            ADDRESSES_DB_NAME
        )
    }

    fun getGraphHopperDirectory(): File {
        return File(
            transitStorage.getSelectedDirectory(),
            GRAPHHOPPER_DIR_NAME
        )
    }

    fun getInstalledPackSizeBytes(): Long {
        if (transitStorage.hasUnavailableSelectedLocation()) return 0L
        var total = 0L
        val mapFile = getMapFile()
        if (mapFile.isFile) total += mapFile.length()
        val addrFile = getAddressesFile()
        if (addrFile.isFile) total += addrFile.length()
        val ghDir = getGraphHopperDirectory()
        if (ghDir.isDirectory) total += calculateSize(ghDir)
        return total
    }

    private fun calculateSize(file: File): Long {
        if (!file.exists()) return 0L
        if (file.isFile) return file.length()
        return file.listFiles()?.sumOf { calculateSize(it) } ?: 0L
    }

    fun isMapAvailable(): Boolean {
        return isCustomMapAvailable() || isBaseMapAvailable()
    }

    fun isAddressesAvailable(): Boolean {
        if (transitStorage.hasUnavailableSelectedLocation()) {
            return false
        }

        val file = getAddressesFile()

        return try {
            file.isFile && file.length() > 100L
        } catch (_: Exception) {
            false
        }
    }

    fun isWalkingGraphAvailable(): Boolean {
        if (transitStorage.hasUnavailableSelectedLocation()) {
            return false
        }

        val dir = getGraphHopperDirectory()

        return try {
            dir.isDirectory && !(dir.listFiles().isNullOrEmpty())
        } catch (_: Exception) {
            false
        }
    }

    fun isCompatibleMapUri(uri: Uri, displayName: String?): Boolean {
        val lowerName = displayName?.lowercase().orEmpty()
        if (lowerName.contains("israel-transit") || lowerName.endsWith(".sqlite") || lowerName.endsWith(".sqlite.gz")) {
            return false
        }
        val nameLooksLikeMap = lowerName.contains("map-pack") ||
            lowerName.contains("basemap") ||
            lowerName.endsWith(".pmtiles")

        return try {
            appContext.contentResolver.openInputStream(uri)?.use { raw ->
                val header = ByteArray(8)
                val count = raw.read(header)
                if (count < 4) return false

                val isZip = header[0] == 0x50.toByte() &&
                    header[1] == 0x4B.toByte() &&
                    (header[2] == 0x03.toByte() || header[2] == 0x05.toByte())

                if (isZip) {
                    if (nameLooksLikeMap) return true
                    appContext.contentResolver.openInputStream(uri)?.use { rawZip ->
                        ZipInputStream(BufferedInputStream(rawZip)).use { zis ->
                            val firstEntry = zis.nextEntry?.name?.lowercase().orEmpty()
                            return firstEntry.contains(MAP_FILE_NAME) ||
                                firstEntry.contains(ADDRESSES_DB_NAME) ||
                                firstEntry.contains(GRAPHHOPPER_DIR_NAME)
                        }
                    }
                    return false
                }

                if (count == 8) {
                    val expectedMagic = "PMTiles".toByteArray(Charsets.US_ASCII)
                    if (header.copyOfRange(0, 7).contentEquals(expectedMagic) && (header[7].toInt() and 0xFF) == 3) {
                        return true
                    }
                }
                false
            } ?: false
        } catch (_: Exception) {
            false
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

    private fun checkAvailableSpace(directory: File, requiredBytes: Long) {
        val available = try {
            StatFs(directory.absolutePath).availableBytes
        } catch (_: Exception) {
            return
        }
        if (available < requiredBytes) {
            val needMb = (requiredBytes / (1024L * 1024L)).coerceAtLeast(1L)
            error(appContext.getString(R.string.db_insufficient_storage, needMb))
        }
    }

    fun importCustomMap(
        uri: Uri,
        onProgress: ((Int, String) -> Unit)? = null
    ): ImportResult = synchronized(importLock) {
        if (transitStorage.hasUnavailableSelectedLocation()) {
            return failure(
                appContext.getString(R.string.map_storage_unavailable_reconnect)
            )
        }

        val directory = transitStorage.getSelectedDirectory()
        val temporary = File(directory, CUSTOM_TEMP_FILE_NAME)
        val backup = File(directory, CUSTOM_BACKUP_FILE_NAME)
        val mbtilesTarget = getCustomMbtilesFile()
        val pmtilesTarget = getCustomPmtilesFile()

        return try {
            if (!directory.exists() && !directory.mkdirs()) {
                error(appContext.getString(R.string.map_cannot_create_dir))
            }

            if (!directory.isDirectory || !directory.canWrite()) {
                error(appContext.getString(R.string.map_no_write_permission))
            }

            deleteRecursively(temporary)
            deleteRecursively(backup)

            val totalBytes = resolveUriSize(uri)
            val minNeeded = if (totalBytes > 0L) totalBytes + 20L * 1024L * 1024L else 80L * 1024L * 1024L
            checkAvailableSpace(directory, minNeeded)

            onProgress?.invoke(0, appContext.getString(R.string.map_custom_reading))

            val input = appContext.contentResolver.openInputStream(uri)
                ?: error(appContext.getString(R.string.map_cannot_open_selected_file))

            val countingInput = ProgressCountingInputStream(
                input = input,
                totalBytes = totalBytes,
                phaseLabel = appContext.getString(R.string.map_custom_copying),
                onProgress = onProgress
            )

            var isMbtiles = false
            BufferedInputStream(countingInput, BUFFER_SIZE).use { buffered ->
                PushbackInputStream(buffered, 16).use { pushback ->
                    val header = ByteArray(16)
                    var headerRead = 0
                    while (headerRead < header.size) {
                        val r = pushback.read(header, headerRead, header.size - headerRead)
                        if (r <= 0) break
                        headerRead += r
                    }
                    if (headerRead > 0) {
                        pushback.unread(header, 0, headerRead)
                    }

                    require(headerRead >= 8) {
                        appContext.getString(R.string.map_selected_file_empty_or_corrupt)
                    }

                    val sqliteMagic = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
                    val pmtilesMagic = "PMTiles".toByteArray(Charsets.US_ASCII)

                    isMbtiles = headerRead == 16 && header.contentEquals(sqliteMagic)
                    val isPmtiles = header.copyOfRange(0, 7).contentEquals(pmtilesMagic) &&
                        (header[7].toInt() and 0xFF) == 3

                    require(isMbtiles || isPmtiles) {
                        appContext.getString(R.string.map_custom_unsupported_format)
                    }

                    BufferedOutputStream(FileOutputStream(temporary), BUFFER_SIZE).use { out ->
                        pushback.copyTo(out, bufferSize = BUFFER_SIZE)
                        out.flush()
                    }
                }
            }

            onProgress?.invoke(90, appContext.getString(R.string.map_custom_validating_progress))
            if (isMbtiles) {
                validateMbtiles(temporary)
            } else {
                validateArchive(temporary)
            }

            onProgress?.invoke(96, appContext.getString(R.string.map_custom_installing_progress))

            val target = if (isMbtiles) mbtilesTarget else pmtilesTarget
            val otherTarget = if (isMbtiles) pmtilesTarget else mbtilesTarget

            var previousBackedUpFile: File? = null
            val existingCurrent = if (target.exists()) target else if (otherTarget.exists()) otherTarget else null
            if (existingCurrent != null) {
                check(existingCurrent.renameTo(backup)) {
                    appContext.getString(R.string.map_cannot_backup_existing)
                }
                previousBackedUpFile = existingCurrent
            }

            var installed = false
            try {
                check(temporary.renameTo(target)) {
                    appContext.getString(R.string.map_cannot_install_new)
                }
                installed = true

                if (isMbtiles) {
                    validateMbtiles(target)
                } else {
                    validateArchive(target)
                }

                deleteRecursively(backup)
            } catch (installEx: Exception) {
                if (installed && target.exists()) {
                    target.delete()
                }
                if (previousBackedUpFile != null && !previousBackedUpFile.exists() && backup.exists()) {
                    backup.renameTo(previousBackedUpFile)
                }
                throw installEx
            }

            onProgress?.invoke(100, appContext.getString(R.string.map_custom_install_success_progress))
            ImportResult(
                true,
                appContext.getString(R.string.map_custom_install_success_message)
            )
        } catch (exception: Exception) {
            deleteRecursively(temporary)
            failure(
                appContext.getString(
                    R.string.map_import_failed,
                    exception.message ?: appContext.getString(R.string.common_unknown_error)
                )
            )
        }
    }

    fun importArchive(
        uri: Uri,
        onProgress: ((Int, String) -> Unit)? = null
    ): ImportResult = synchronized(importLock) {
        if (transitStorage.hasUnavailableSelectedLocation()) {
            return failure(
                appContext.getString(R.string.map_storage_unavailable_reconnect)
            )
        }

        val directory = transitStorage.getSelectedDirectory()
        val downloadTemp = File(directory, PACK_DOWNLOAD_TEMP)

        return try {
            if (!directory.exists() && !directory.mkdirs()) {
                error(appContext.getString(R.string.map_cannot_create_dir))
            }

            if (!directory.isDirectory || !directory.canWrite()) {
                error(appContext.getString(R.string.map_no_write_permission))
            }

            downloadTemp.delete()
            deleteRecursively(File(directory, PACK_STAGING_DIR))
            deleteRecursively(File(directory, TEMP_FILE_NAME))

            val totalBytes = resolveUriSize(uri)
            val minNeeded = if (totalBytes > 0L) totalBytes + 20L * 1024L * 1024L else 80L * 1024L * 1024L
            checkAvailableSpace(directory, minNeeded)

            onProgress?.invoke(0, appContext.getString(R.string.map_reading_pack))

            val input = appContext.contentResolver.openInputStream(uri)
                ?: error(appContext.getString(R.string.map_cannot_open_selected_file))

            val countingInput = ProgressCountingInputStream(
                input = input,
                totalBytes = totalBytes,
                phaseLabel = appContext.getString(R.string.map_extracting_and_copying),
                onProgress = onProgress
            )

            importFromStream(directory, countingInput, onProgress)
        } catch (exception: Exception) {
            downloadTemp.delete()
            deleteRecursively(File(directory, PACK_STAGING_DIR))
            deleteRecursively(File(directory, TEMP_FILE_NAME))
            failure(
                appContext.getString(
                    R.string.map_import_failed,
                    exception.message ?: appContext.getString(R.string.common_unknown_error)
                )
            )
        }
    }

    fun importArchiveFromUrl(
        urlString: String,
        onProgress: ((Int, String) -> Unit)? = null
    ): ImportResult = synchronized(importLock) {
        if (transitStorage.hasUnavailableSelectedLocation()) {
            return failure(
                appContext.getString(R.string.map_storage_unavailable_reconnect)
            )
        }

        val directory = transitStorage.getSelectedDirectory()
        var activeConnection: HttpURLConnection? = null

        return try {
            if (!directory.exists() && !directory.mkdirs()) {
                error(appContext.getString(R.string.map_cannot_create_dir))
            }

            if (!directory.isDirectory || !directory.canWrite()) {
                error(appContext.getString(R.string.map_no_write_permission))
            }

            deleteRecursively(File(directory, PACK_STAGING_DIR))
            deleteRecursively(File(directory, TEMP_FILE_NAME))

            onProgress?.invoke(0, appContext.getString(R.string.map_connecting_github))

            var currentUrl = urlString
            var redirects = 0
            while (true) {
                val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 20_000
                    readTimeout = 60_000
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
            val minNeeded = if (totalBytes > 0L) totalBytes + 20L * 1024L * 1024L else 80L * 1024L * 1024L
            checkAvailableSpace(directory, minNeeded)

            val countingInput = ProgressCountingInputStream(
                input = conn.inputStream,
                totalBytes = totalBytes,
                phaseLabel = appContext.getString(R.string.map_importing_and_extracting),
                onProgress = onProgress
            )

            importFromStream(directory, countingInput, onProgress)
        } catch (_: SecurityException) {
            deleteRecursively(File(directory, PACK_STAGING_DIR))
            deleteRecursively(File(directory, TEMP_FILE_NAME))
            failure(appContext.getString(R.string.map_no_network_permission))
        } catch (exception: Exception) {
            deleteRecursively(File(directory, PACK_STAGING_DIR))
            deleteRecursively(File(directory, TEMP_FILE_NAME))
            failure(
                appContext.getString(
                    R.string.map_network_import_failed,
                    exception.message ?: appContext.getString(R.string.map_check_internet)
                )
            )
        } finally {
            try {
                activeConnection?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun importFromStream(
        directory: File,
        rawInput: InputStream,
        onProgress: ((Int, String) -> Unit)?
    ): ImportResult {
        BufferedInputStream(rawInput, BUFFER_SIZE).use { buffered ->
            PushbackInputStream(buffered, 8).use { pushback ->
                val magic = ByteArray(7)
                var magicRead = 0
                while (magicRead < magic.size) {
                    val r = pushback.read(magic, magicRead, magic.size - magicRead)
                    if (r <= 0) break
                    magicRead += r
                }
                if (magicRead > 0) {
                    pushback.unread(magic, 0, magicRead)
                }

                require(magicRead >= 4) {
                    appContext.getString(R.string.map_selected_file_empty_or_corrupt)
                }

                val isZip = magic[0] == 0x50.toByte() &&
                    magic[1] == 0x4B.toByte() &&
                    (magic[2] == 0x03.toByte() || magic[2] == 0x05.toByte())

                return if (isZip) {
                    importZipStreamMapPack(directory, pushback, onProgress)
                } else {
                    importSinglePmtilesStream(directory, pushback, onProgress)
                }
            }
        }
    }

    private fun importZipStreamMapPack(
        directory: File,
        zipInputStream: InputStream,
        onProgress: ((Int, String) -> Unit)?
    ): ImportResult {
        val stagingDir = File(directory, PACK_STAGING_DIR)
        val mapTarget = File(directory, MAP_FILE_NAME)
        val mapBackup = File(directory, BACKUP_FILE_NAME)
        val addrTarget = File(directory, ADDRESSES_DB_NAME)
        val addrBackup = File(directory, ADDRESSES_BACKUP_NAME)
        val ghTarget = File(directory, GRAPHHOPPER_DIR_NAME)
        val ghBackup = File(directory, GRAPHHOPPER_BACKUP_NAME)

        deleteRecursively(stagingDir)
        check(stagingDir.mkdirs()) { appContext.getString(R.string.map_cannot_create_staging_dir) }

        try {
            val stagingCanonical = stagingDir.canonicalPath + File.separator

            ZipInputStream(BufferedInputStream(zipInputStream, BUFFER_SIZE)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    val cleanName = entry.name
                        .replace('\\', '/')
                        .removePrefix("./")
                        .trimStart('/')

                    if (cleanName.isNotEmpty()) {
                        val outFile = File(stagingDir, cleanName)
                        val outCanonical = outFile.canonicalPath

                        require(outCanonical.startsWith(stagingCanonical) || outCanonical == stagingDir.canonicalPath) {
                            appContext.getString(R.string.map_invalid_archive_path)
                        }

                        if (entry.isDirectory) {
                            outFile.mkdirs()
                        } else {
                            outFile.parentFile?.mkdirs()
                            BufferedOutputStream(FileOutputStream(outFile), BUFFER_SIZE).use { fos ->
                                val buf = ByteArray(BUFFER_SIZE)
                                var len: Int
                                while (zis.read(buf).also { len = it } != -1) {
                                    fos.write(buf, 0, len)
                                }
                                fos.flush()
                            }
                        }
                    }

                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }

            onProgress?.invoke(88, appContext.getString(R.string.map_validating_files_progress))
            val stagedMap = File(stagingDir, MAP_FILE_NAME)
            require(stagedMap.isFile) {
                appContext.getString(R.string.map_pack_missing_map_file, MAP_FILE_NAME)
            }
            validateArchive(stagedMap)

            val stagedAddresses = File(stagingDir, ADDRESSES_DB_NAME)
            val hasAddresses = stagedAddresses.isFile
            if (hasAddresses) {
                validateSqliteHeader(stagedAddresses)
            }

            val stagedGh = File(stagingDir, GRAPHHOPPER_DIR_NAME)
            val hasGh = stagedGh.isDirectory && !(stagedGh.listFiles().isNullOrEmpty())

            onProgress?.invoke(94, appContext.getString(R.string.map_installing_pack_progress))
            deleteRecursively(mapBackup)
            deleteRecursively(addrBackup)
            deleteRecursively(ghBackup)

            var mapBackedUp = false
            var addrBackedUp = false
            var ghBackedUp = false
            var mapInstalled = false
            var addrInstalled = false
            var ghInstalled = false

            try {
                if (mapTarget.exists()) {
                    check(mapTarget.renameTo(mapBackup)) { appContext.getString(R.string.map_cannot_backup_existing) }
                    mapBackedUp = true
                }
                if (hasAddresses && addrTarget.exists()) {
                    check(addrTarget.renameTo(addrBackup)) { appContext.getString(R.string.map_cannot_backup_addresses) }
                    addrBackedUp = true
                }
                if (hasGh && ghTarget.exists()) {
                    check(ghTarget.renameTo(ghBackup)) { appContext.getString(R.string.map_cannot_backup_walking) }
                    ghBackedUp = true
                }

                check(stagedMap.renameTo(mapTarget)) { appContext.getString(R.string.map_cannot_install_new) }
                mapInstalled = true
                validateArchive(mapTarget)

                if (hasAddresses) {
                    check(stagedAddresses.renameTo(addrTarget)) { appContext.getString(R.string.map_cannot_install_addresses) }
                    addrInstalled = true
                    validateSqliteHeader(addrTarget)
                }

                if (hasGh) {
                    check(stagedGh.renameTo(ghTarget)) { appContext.getString(R.string.map_cannot_install_walking) }
                    ghInstalled = true
                }

                deleteRecursively(mapBackup)
                deleteRecursively(addrBackup)
                deleteRecursively(ghBackup)
                deleteRecursively(stagingDir)

                onProgress?.invoke(100, appContext.getString(R.string.map_pack_install_success_progress))
                val message = when {
                    hasAddresses && hasGh ->
                        appContext.getString(R.string.map_pack_install_success_full)
                    hasAddresses || hasGh ->
                        appContext.getString(R.string.map_pack_install_success_partial)
                    else ->
                        appContext.getString(R.string.map_install_success_basic)
                }
                return ImportResult(true, message)
            } catch (installException: Exception) {
                if (mapInstalled && mapTarget.exists()) deleteRecursively(mapTarget)
                if (mapBackedUp && !mapTarget.exists() && mapBackup.exists()) {
                    mapBackup.renameTo(mapTarget)
                }

                if (addrInstalled && addrTarget.exists()) deleteRecursively(addrTarget)
                if (addrBackedUp && !addrTarget.exists() && addrBackup.exists()) {
                    addrBackup.renameTo(addrTarget)
                }

                if (ghInstalled && ghTarget.exists()) deleteRecursively(ghTarget)
                if (ghBackedUp && !ghTarget.exists() && ghBackup.exists()) {
                    ghBackup.renameTo(ghTarget)
                }

                throw installException
            }
        } finally {
            deleteRecursively(stagingDir)
        }
    }

    private fun importSinglePmtilesStream(
        directory: File,
        inputStream: InputStream,
        onProgress: ((Int, String) -> Unit)?
    ): ImportResult {
        val target = File(directory, MAP_FILE_NAME)
        val temporary = File(directory, TEMP_FILE_NAME)
        val backup = File(directory, BACKUP_FILE_NAME)

        deleteRecursively(temporary)

        var backedUp = false
        var installed = false

        return try {
            BufferedOutputStream(FileOutputStream(temporary), BUFFER_SIZE).use { out ->
                inputStream.copyTo(out, bufferSize = BUFFER_SIZE)
                out.flush()
            }

            onProgress?.invoke(90, appContext.getString(R.string.map_validating_single_progress))
            validateArchive(temporary)

            if (target.exists()) {
                check(target.isFile) {
                    appContext.getString(R.string.map_existing_not_regular_file)
                }

                validateArchive(target)

                deleteRecursively(backup)
                check(target.renameTo(backup)) {
                    appContext.getString(R.string.map_cannot_temp_save_existing)
                }
                backedUp = true
            }

            onProgress?.invoke(96, appContext.getString(R.string.map_installing_single_progress))
            try {
                check(temporary.renameTo(target)) {
                    appContext.getString(R.string.map_cannot_install_new)
                }
                installed = true

                validateArchive(target)

                if (backup.exists() && !backup.delete()) {
                    onProgress?.invoke(100, appContext.getString(R.string.map_single_install_success_progress))
                    return ImportResult(
                        true,
                        appContext.getString(R.string.map_single_install_undeleted_backup)
                    )
                }
            } catch (exception: Exception) {
                if (installed && target.exists()) {
                    target.delete()
                }

                if (backedUp && !target.exists() && backup.exists()) {
                    backup.renameTo(target)
                }

                throw exception
            }

            onProgress?.invoke(100, appContext.getString(R.string.map_single_install_success_progress))
            ImportResult(
                true,
                appContext.getString(R.string.map_single_install_success_message)
            )
        } catch (exception: Exception) {
            temporary.delete()

            if (backedUp && !target.exists() && backup.exists()) {
                backup.renameTo(target)
            }

            throw exception
        }
    }

    private fun validateMbtiles(file: File) {
        require(file.isFile && file.length() > 100L) {
            appContext.getString(R.string.map_too_small_or_corrupt)
        }

        FileInputStream(file).use { input ->
            val header = ByteArray(16)
            require(input.read(header) == 16) {
                appContext.getString(R.string.map_custom_invalid_mbtiles)
            }
            val expected = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
            require(header.contentEquals(expected)) {
                appContext.getString(R.string.map_custom_invalid_mbtiles)
            }
        }

        val db = SQLiteDatabase.openDatabase(
            file.absolutePath,
            null,
            SQLiteDatabase.OPEN_READONLY
        )
        try {
            for (table in listOf("metadata", "tiles")) {
                db.rawQuery(
                    "SELECT 1 FROM sqlite_master WHERE (type='table' OR type='view') AND name=?",
                    arrayOf(table)
                ).use { cursor ->
                    require(cursor.moveToFirst()) {
                        appContext.getString(R.string.map_custom_invalid_mbtiles)
                    }
                }
            }
            db.rawQuery("SELECT 1 FROM tiles LIMIT 1", null).use { cursor ->
                require(cursor.moveToFirst()) {
                    appContext.getString(R.string.map_custom_empty_mbtiles)
                }
            }
        } finally {
            db.close()
        }
    }

    private fun validateSqliteHeader(file: File) {
        require(file.isFile && file.length() > 100L) {
            appContext.getString(R.string.map_addresses_empty_or_corrupt)
        }

        FileInputStream(file).use { input ->
            val header = ByteArray(16)
            require(input.read(header) == 16) {
                appContext.getString(R.string.map_addresses_unreadable_header)
            }
            val expected = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
            require(header.contentEquals(expected)) {
                appContext.getString(R.string.map_addresses_invalid_sqlite)
            }
        }
    }

    private fun validateArchive(file: File) {
        require(file.isFile) {
            appContext.getString(R.string.map_not_regular_file)
        }

        require(file.length() >= MINIMUM_HEADER_SIZE) {
            appContext.getString(R.string.map_too_small_or_corrupt)
        }

        FileInputStream(file).use { input ->
            val header = ByteArray(MINIMUM_HEADER_SIZE.toInt())

            var offset = 0

            while (offset < header.size) {
                val count = input.read(
                    header,
                    offset,
                    header.size - offset
                )

                require(count > 0) {
                    appContext.getString(R.string.migration_map_incomplete_header)
                }

                offset += count
            }

            val expectedMagic = "PMTiles".toByteArray(
                Charsets.US_ASCII
            )

            require(
                header.copyOfRange(0, 7)
                    .contentEquals(expectedMagic)
            ) {
                appContext.getString(R.string.migration_not_pmtiles)
            }

            require(
                (header[7].toInt() and 0xFF) == 3
            ) {
                appContext.getString(R.string.migration_pmtiles_unsupported_version)
            }
        }
    }

    private fun deleteRecursively(file: File) {
        if (!file.exists()) return
        if (file.isDirectory) {
            file.listFiles()?.forEach { child ->
                deleteRecursively(child)
            }
        }
        file.delete()
    }

    private fun failure(message: String) =
        ImportResult(
            success = false,
            message = message
        )
}
