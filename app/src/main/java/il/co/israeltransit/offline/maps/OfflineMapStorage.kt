package il.co.israeltransit.offline.maps

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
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

        private const val TEMP_FILE_NAME = "$MAP_FILE_NAME.importing"
        private const val BACKUP_FILE_NAME = "$MAP_FILE_NAME.previous"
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
            error("אין מספיק מקום פנוי באחסון (נדרשים לפחות כ-$needMb MB פנויים)")
        }
    }

    fun importArchive(
        uri: Uri,
        onProgress: ((Int, String) -> Unit)? = null
    ): ImportResult = synchronized(importLock) {
        if (transitStorage.hasUnavailableSelectedLocation()) {
            return failure(
                "מיקום האחסון שנבחר אינו זמין. חבר מחדש את כרטיס הזיכרון."
            )
        }

        val directory = transitStorage.getSelectedDirectory()
        val downloadTemp = File(directory, PACK_DOWNLOAD_TEMP)

        return try {
            if (!directory.exists() && !directory.mkdirs()) {
                error("לא ניתן ליצור את תיקיית המפות")
            }

            if (!directory.isDirectory || !directory.canWrite()) {
                error("אין הרשאת כתיבה למיקום האחסון שנבחר")
            }

            downloadTemp.delete()
            deleteRecursively(File(directory, PACK_STAGING_DIR))
            deleteRecursively(File(directory, TEMP_FILE_NAME))

            val totalBytes = resolveUriSize(uri)
            val minNeeded = if (totalBytes > 0L) totalBytes + 20L * 1024L * 1024L else 80L * 1024L * 1024L
            checkAvailableSpace(directory, minNeeded)

            onProgress?.invoke(0, "קורא את חבילת המפה...")

            val input = appContext.contentResolver.openInputStream(uri)
                ?: error("לא ניתן לפתוח את הקובץ שנבחר")

            val countingInput = ProgressCountingInputStream(
                input = input,
                totalBytes = totalBytes,
                phaseLabel = "פורס ומעתיק את חבילת המפה",
                onProgress = onProgress
            )

            importFromStream(directory, countingInput, onProgress)
        } catch (exception: Exception) {
            downloadTemp.delete()
            deleteRecursively(File(directory, PACK_STAGING_DIR))
            deleteRecursively(File(directory, TEMP_FILE_NAME))
            failure(
                "ייבוא המפה נכשל: " +
                    (exception.message ?: "שגיאה לא ידועה")
            )
        }
    }

    fun importArchiveFromUrl(
        urlString: String,
        onProgress: ((Int, String) -> Unit)? = null
    ): ImportResult = synchronized(importLock) {
        if (transitStorage.hasUnavailableSelectedLocation()) {
            return failure(
                "מיקום האחסון שנבחר אינו זמין. חבר מחדש את כרטיס הזיכרון."
            )
        }

        val directory = transitStorage.getSelectedDirectory()
        var activeConnection: HttpURLConnection? = null

        return try {
            if (!directory.exists() && !directory.mkdirs()) {
                error("לא ניתן ליצור את תיקיית המפות")
            }

            if (!directory.isDirectory || !directory.canWrite()) {
                error("אין הרשאת כתיבה למיקום האחסון שנבחר")
            }

            deleteRecursively(File(directory, PACK_STAGING_DIR))
            deleteRecursively(File(directory, TEMP_FILE_NAME))

            onProgress?.invoke(0, "מתחבר ל־GitHub להורדת חבילת המפה...")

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
                        error("הפניית השרת נכשלה")
                    }
                    currentUrl = URL(URL(currentUrl), location).toString()
                    redirects++
                    continue
                }
                if (code !in 200..299) {
                    conn.disconnect()
                    error("שגיאת שרת ($code)")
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
                phaseLabel = "מייבא ופורס את חבילת המפה",
                onProgress = onProgress
            )

            importFromStream(directory, countingInput, onProgress)
        } catch (_: SecurityException) {
            deleteRecursively(File(directory, PACK_STAGING_DIR))
            deleteRecursively(File(directory, TEMP_FILE_NAME))
            failure("אין הרשאת גישה לרשת במכשיר זה. ניתן לייבא חבילת מפה ידנית מהאחסון.")
        } catch (exception: Exception) {
            deleteRecursively(File(directory, PACK_STAGING_DIR))
            deleteRecursively(File(directory, TEMP_FILE_NAME))
            failure(
                "ייבוא חבילת המפה מהרשת נכשל: " +
                    (exception.message ?: "בדוק את החיבור לאינטרנט")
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
                    "הקובץ שנבחר ריק או פגום"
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
        check(stagingDir.mkdirs()) { "לא ניתן ליצור תיקיית פריסה זמנית" }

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
                            "נמצא נתיב לא תקין בארכיון המפה"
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

            onProgress?.invoke(88, "מאמת את קבצי המפה והכתובות... (88%)")
            val stagedMap = File(stagingDir, MAP_FILE_NAME)
            require(stagedMap.isFile) {
                "חבילת המפה אינה מכילה את קובץ המפה ($MAP_FILE_NAME)"
            }
            validateArchive(stagedMap)

            val stagedAddresses = File(stagingDir, ADDRESSES_DB_NAME)
            val hasAddresses = stagedAddresses.isFile
            if (hasAddresses) {
                validateSqliteHeader(stagedAddresses)
            }

            val stagedGh = File(stagingDir, GRAPHHOPPER_DIR_NAME)
            val hasGh = stagedGh.isDirectory && !(stagedGh.listFiles().isNullOrEmpty())

            onProgress?.invoke(94, "מתקין את חבילת המפה והניווט... (94%)")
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
                    check(mapTarget.renameTo(mapBackup)) { "לא ניתן לגבות את המפה הקיימת" }
                    mapBackedUp = true
                }
                if (hasAddresses && addrTarget.exists()) {
                    check(addrTarget.renameTo(addrBackup)) { "לא ניתן לגבות את אינדקס הכתובות הקיים" }
                    addrBackedUp = true
                }
                if (hasGh && ghTarget.exists()) {
                    check(ghTarget.renameTo(ghBackup)) { "לא ניתן לגבות את נתוני ההליכה הקיימים" }
                    ghBackedUp = true
                }

                check(stagedMap.renameTo(mapTarget)) { "לא ניתן להתקין את המפה החדשה" }
                mapInstalled = true
                validateArchive(mapTarget)

                if (hasAddresses) {
                    check(stagedAddresses.renameTo(addrTarget)) { "לא ניתן להתקין את אינדקס הכתובות" }
                    addrInstalled = true
                    validateSqliteHeader(addrTarget)
                }

                if (hasGh) {
                    check(stagedGh.renameTo(ghTarget)) { "לא ניתן להתקין את נתוני מנוע ההליכה" }
                    ghInstalled = true
                }

                deleteRecursively(mapBackup)
                deleteRecursively(addrBackup)
                deleteRecursively(ghBackup)
                deleteRecursively(stagingDir)

                onProgress?.invoke(100, "חבילת המפה הותקנה בהצלחה! (100%)")
                val message = when {
                    hasAddresses && hasGh ->
                        "חבילת המפה הותקנה בהצלחה! כולל מפה, רשת הליכה וחיפוש רחובות וכתובות."
                    hasAddresses || hasGh ->
                        "חבילת המפה הותקנה ואומתה בהצלחה."
                    else ->
                        "המפה הותקנה בהצלחה ואומתה."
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

            onProgress?.invoke(90, "מאמת את קובץ המפה... (90%)")
            validateArchive(temporary)

            if (target.exists()) {
                check(target.isFile) {
                    "קובץ המפה הקיים אינו קובץ רגיל"
                }

                validateArchive(target)

                deleteRecursively(backup)
                check(target.renameTo(backup)) {
                    "לא ניתן לשמור זמנית את המפה הקיימת"
                }
                backedUp = true
            }

            onProgress?.invoke(96, "מתקין את המפה... (96%)")
            try {
                check(temporary.renameTo(target)) {
                    "לא ניתן להתקין את המפה החדשה"
                }
                installed = true

                validateArchive(target)

                if (backup.exists() && !backup.delete()) {
                    onProgress?.invoke(100, "המפה הותקנה בהצלחה! (100%)")
                    return ImportResult(
                        true,
                        "המפה החדשה הותקנה ואומתה, " +
                            "אך לא ניתן היה למחוק את קובץ הגיבוי הישן."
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

            onProgress?.invoke(100, "המפה הותקנה בהצלחה! (100%)")
            ImportResult(
                true,
                "המפה הותקנה בהצלחה ואומתה. " +
                    "היא נשמרה במיקום האחסון שנבחר."
            )
        } catch (exception: Exception) {
            temporary.delete()

            if (backedUp && !target.exists() && backup.exists()) {
                backup.renameTo(target)
            }

            throw exception
        }
    }

    private fun validateSqliteHeader(file: File) {
        require(file.isFile && file.length() > 100L) {
            "קובץ אינדקס הכתובות ריק או פגום"
        }

        FileInputStream(file).use { input ->
            val header = ByteArray(16)
            require(input.read(header) == 16) {
                "לא ניתן לקרוא את כותרת אינדקס הכתובות"
            }
            val expected = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
            require(header.contentEquals(expected)) {
                "קובץ הכתובות אינו SQLite תקין"
            }
        }
    }

    private fun validateArchive(file: File) {
        require(file.isFile) {
            "קובץ המפה אינו קובץ רגיל"
        }

        require(file.length() >= MINIMUM_HEADER_SIZE) {
            "קובץ המפה קטן מדי או פגום"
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
                    "כותרת קובץ המפה אינה שלמה"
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
                "הקובץ אינו ארכיון PMTiles"
            }

            require(
                (header[7].toInt() and 0xFF) == 3
            ) {
                "גרסת PMTiles אינה נתמכת"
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
