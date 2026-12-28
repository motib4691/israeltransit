package il.co.israeltransit.offline.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.StatFs
import il.co.israeltransit.offline.R
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

class TransitStorageMigration(context: Context) {

    private val appContext = context.applicationContext
    private val storage = TransitStorage(appContext)

    data class MigrationResult(
        val success: Boolean,
        val message: String
    )

    private data class Asset(
        val source: File,
        val target: File,
        val temporary: File,
        val backup: File,
        val isDirectory: Boolean,
        val validate: (File) -> Unit
    )

    companion object {
        private const val DATABASE_NAME = "israel-transit.sqlite"
        private const val MAP_NAME = "israel-basemap.pmtiles"
        private const val CUSTOM_MBTILES_NAME = "israel-custom-map.mbtiles"
        private const val CUSTOM_PMTILES_NAME = "israel-custom-map.pmtiles"
        private const val ADDRESSES_NAME = "israel-addresses.sqlite"
        private const val GRAPHHOPPER_DIR_NAME = "graphhopper-foot"
        private const val EXTRA_SPACE = 50L * 1024L * 1024L
    }

    @Synchronized
    fun moveTo(
        locationId: String,
        onProgress: ((Int, String) -> Unit)? = null
    ): MigrationResult {
        val sourceLocation = storage.getSelectedLocation()
            ?: return failure(appContext.getString(R.string.migration_cannot_identify_source))

        val targetLocation = storage.availableLocations()
            .firstOrNull { it.id == locationId }
            ?: return failure(appContext.getString(R.string.storage_location_unavailable))

        if (sourceLocation.id == targetLocation.id) {
            return MigrationResult(
                true,
                appContext.getString(R.string.migration_already_in_location)
            )
        }

        val sourceDirectory = sourceLocation.directory
        val targetDirectory = targetLocation.directory

        val sourceDatabase = File(sourceDirectory, DATABASE_NAME)
        val targetDatabase = File(targetDirectory, DATABASE_NAME)

        val sourceMap = File(sourceDirectory, MAP_NAME)
        val targetMap = File(targetDirectory, MAP_NAME)

        val sourceCustomMbtiles = File(sourceDirectory, CUSTOM_MBTILES_NAME)
        val targetCustomMbtiles = File(targetDirectory, CUSTOM_MBTILES_NAME)

        val sourceCustomPmtiles = File(sourceDirectory, CUSTOM_PMTILES_NAME)
        val targetCustomPmtiles = File(targetDirectory, CUSTOM_PMTILES_NAME)

        val sourceAddresses = File(sourceDirectory, ADDRESSES_NAME)
        val targetAddresses = File(targetDirectory, ADDRESSES_NAME)

        val sourceGraphHopper = File(sourceDirectory, GRAPHHOPPER_DIR_NAME)

        val databaseExists = sourceDatabase.isFile
        val mapExists = sourceMap.isFile
        val customMbtilesExists = sourceCustomMbtiles.isFile
        val customPmtilesExists = sourceCustomPmtiles.isFile
        val addressesExists = sourceAddresses.isFile
        val graphHopperExists = sourceGraphHopper.isDirectory && !(sourceGraphHopper.listFiles().isNullOrEmpty())

        if (!databaseExists && !targetDatabase.isFile &&
            !mapExists && !targetMap.isFile &&
            !customMbtilesExists && !targetCustomMbtiles.isFile &&
            !customPmtilesExists && !targetCustomPmtiles.isFile
        ) {
            return failure(appContext.getString(R.string.migration_no_valid_files_to_move))
        }

        return try {
            onProgress?.invoke(2, appContext.getString(R.string.migration_checking_files_progress))

            if (!targetDirectory.exists() && !targetDirectory.mkdirs()) {
                error(appContext.getString(R.string.migration_cannot_create_target_dir))
            }

            if (databaseExists) {
                validateDatabase(sourceDatabase)
            } else if (targetDatabase.isFile) {
                validateDatabase(targetDatabase)
            }

            if (mapExists) {
                validatePmtiles(sourceMap)
            } else if (targetMap.exists()) {
                validatePmtiles(targetMap)
            }

            if (customMbtilesExists) {
                validateMbtiles(sourceCustomMbtiles)
            } else if (targetCustomMbtiles.exists()) {
                validateMbtiles(targetCustomMbtiles)
            }

            if (customPmtilesExists) {
                validateCustomPmtiles(sourceCustomPmtiles)
            } else if (targetCustomPmtiles.exists()) {
                validateCustomPmtiles(targetCustomPmtiles)
            }

            if (addressesExists) {
                validateAddressesDatabase(sourceAddresses)
            } else if (targetAddresses.exists()) {
                validateAddressesDatabase(targetAddresses)
            }

            if (graphHopperExists) {
                validateDirectory(sourceGraphHopper)
            }

            val assets = mutableListOf<Asset>()

            if (databaseExists) {
                assets += createAsset(
                    sourceDatabase,
                    targetDatabase,
                    isDirectory = false,
                    ::validateDatabase
                )
            }

            if (mapExists) {
                assets += createAsset(
                    sourceMap,
                    targetMap,
                    isDirectory = false,
                    ::validatePmtiles
                )
            }

            if (customMbtilesExists) {
                assets += createAsset(
                    sourceCustomMbtiles,
                    targetCustomMbtiles,
                    isDirectory = false,
                    ::validateMbtiles
                )
            }

            if (customPmtilesExists) {
                assets += createAsset(
                    sourceCustomPmtiles,
                    targetCustomPmtiles,
                    isDirectory = false,
                    ::validateCustomPmtiles
                )
            }

            if (addressesExists) {
                assets += createAsset(
                    sourceAddresses,
                    targetAddresses,
                    isDirectory = false,
                    ::validateAddressesDatabase
                )
            }

            if (graphHopperExists) {
                assets += createAsset(
                    sourceGraphHopper,
                    File(targetDirectory, GRAPHHOPPER_DIR_NAME),
                    isDirectory = true,
                    ::validateDirectory
                )
            }

            if (assets.isEmpty()) {
                return failure(appContext.getString(R.string.migration_no_files_found))
            }

            val totalCopyBytes = assets.sumOf {
                calculateSize(it.source)
            }

            val requiredBytes = totalCopyBytes + EXTRA_SPACE

            val availableBytes = StatFs(
                targetDirectory.absolutePath
            ).availableBytes

            if (availableBytes < requiredBytes) {
                error(appContext.getString(R.string.migration_insufficient_space))
            }

            for (asset in assets) {
                if (asset.backup.exists()) {
                    error(
                        appContext.getString(
                            R.string.migration_existing_backup_found,
                            asset.backup.name
                        )
                    )
                }

                if (asset.temporary.exists() && !deleteRecursively(asset.temporary)) {
                    error(appContext.getString(R.string.migration_cannot_clean_temp))
                }
            }

            val installed = mutableListOf<Asset>()
            var copiedSoFar = 0L
            var lastReportedPct = -1

            val reportCopyBytes: (Int) -> Unit = { delta ->
                if (delta > 0 && onProgress != null && totalCopyBytes > 0L) {
                    copiedSoFar += delta
                    val pct = (5 + ((copiedSoFar * 80L) / totalCopyBytes).toInt()).coerceIn(5, 85)
                    if (pct != lastReportedPct) {
                        lastReportedPct = pct
                        onProgress.invoke(pct, appContext.getString(R.string.migration_copying_progress, pct))
                    }
                }
            }

            try {
                // Copy and validate every source before replacing targets.
                for (asset in assets) {
                    if (asset.isDirectory) {
                        copyDirectory(asset.source, asset.temporary, reportCopyBytes)
                        asset.validate(asset.temporary)
                        check(
                            calculateSize(asset.temporary) == calculateSize(asset.source)
                        ) {
                            appContext.getString(R.string.migration_dir_size_mismatch)
                        }
                    } else {
                        copyFile(asset.source, asset.temporary, reportCopyBytes)
                        asset.validate(asset.temporary)
                        check(
                            asset.temporary.length() == asset.source.length()
                        ) {
                            appContext.getString(R.string.migration_file_size_mismatch)
                        }
                    }
                }

                onProgress?.invoke(88, appContext.getString(R.string.migration_verifying_installing_progress))

                // Preserve existing target files before installing replacements.
                for (asset in assets) {
                    if (asset.target.exists()) {
                        check(
                            if (asset.isDirectory) asset.target.isDirectory else asset.target.isFile
                        ) {
                            appContext.getString(R.string.migration_existing_target_invalid)
                        }

                        check(asset.target.renameTo(asset.backup)) {
                            appContext.getString(R.string.migration_cannot_backup_existing)
                        }
                    }

                    check(asset.temporary.renameTo(asset.target)) {
                        appContext.getString(R.string.migration_cannot_install_file)
                    }

                    installed += asset
                }

                onProgress?.invoke(94, appContext.getString(R.string.migration_verifying_location_progress))

                // Validate the complete destination before selecting it.
                for (asset in assets) {
                    asset.validate(asset.target)
                }

                check(storage.selectLocation(locationId)) {
                    appContext.getString(R.string.migration_cannot_save_location)
                }
            } catch (exception: Exception) {
                // Restore the old selection and destination files.
                storage.selectLocation(sourceLocation.id)

                for (asset in installed.asReversed()) {
                    deleteRecursively(asset.target)

                    if (asset.backup.exists()) {
                        asset.backup.renameTo(asset.target)
                    }
                }

                for (asset in assets) {
                    deleteRecursively(asset.temporary)

                    if (
                        asset.backup.exists() &&
                        !asset.target.exists()
                    ) {
                        asset.backup.renameTo(asset.target)
                    }
                }

                throw exception
            }

            onProgress?.invoke(97, appContext.getString(R.string.migration_cleaning_old_progress))

            // The new location is active and all destination files were validated.
            // Only now remove the old source files.
            val undeletedSources = mutableListOf<String>()

            for (asset in assets) {
                if (
                    !deleteRecursively(asset.source) ||
                    asset.source.exists()
                ) {
                    undeletedSources += asset.source.name
                }
            }

            if (undeletedSources.isNotEmpty()) {
                onProgress?.invoke(100, appContext.getString(R.string.migration_completed_progress))
                return MigrationResult(
                    true,
                    appContext.getString(
                        R.string.migration_completed_undeleted_sources,
                        undeletedSources.joinToString()
                    )
                )
            }

            val undeletedBackups = mutableListOf<String>()

            for (asset in assets) {
                if (asset.backup.exists() && !deleteRecursively(asset.backup)) {
                    undeletedBackups += asset.backup.name
                }
                deleteRecursively(asset.temporary)
            }

            if (undeletedBackups.isNotEmpty()) {
                onProgress?.invoke(100, appContext.getString(R.string.migration_completed_progress))
                return MigrationResult(
                    true,
                    appContext.getString(
                        R.string.migration_completed_undeleted_backups,
                        undeletedBackups.joinToString()
                    )
                )
            }

            onProgress?.invoke(100, appContext.getString(R.string.migration_completed_success_progress))
            MigrationResult(
                true,
                appContext.getString(R.string.migration_completed_success_message)
            )
        } catch (exception: Exception) {
            failure(
                appContext.getString(
                    R.string.migration_failed,
                    exception.message ?: appContext.getString(R.string.common_unknown_error)
                )
            )
        }
    }

    private fun createAsset(
        source: File,
        target: File,
        isDirectory: Boolean,
        validator: (File) -> Unit
    ): Asset {
        return Asset(
            source = source,
            target = target,
            temporary = File(
                target.parentFile,
                "${target.name}.migration.tmp"
            ),
            backup = File(
                target.parentFile,
                "${target.name}.migration.previous"
            ),
            isDirectory = isDirectory,
            validate = validator
        )
    }

    private fun calculateSize(file: File): Long {
        if (!file.exists()) return 0L
        if (file.isFile) return file.length()
        return file.listFiles()?.sumOf { calculateSize(it) } ?: 0L
    }

    private fun deleteRecursively(file: File): Boolean {
        if (!file.exists()) return true
        var success = true
        if (file.isDirectory) {
            file.listFiles()?.forEach { child ->
                if (!deleteRecursively(child)) {
                    success = false
                }
            }
        }
        if (!file.delete()) {
            success = false
        }
        return success
    }

    private fun copyDirectory(
        source: File,
        destination: File,
        onBytesCopied: (Int) -> Unit
    ) {
        check(source.isDirectory) { appContext.getString(R.string.migration_invalid_source_dir) }
        if (!destination.exists() && !destination.mkdirs()) {
            error(appContext.getString(R.string.migration_cannot_create_temp_dir))
        }
        source.listFiles()?.forEach { child ->
            val targetChild = File(destination, child.name)
            if (child.isDirectory) {
                copyDirectory(child, targetChild, onBytesCopied)
            } else {
                copyFile(child, targetChild, onBytesCopied)
            }
        }
    }

    private fun copyFile(
        source: File,
        destination: File,
        onBytesCopied: (Int) -> Unit
    ) {
        FileInputStream(source).use { input ->
            FileOutputStream(destination).use { output ->
                val buffer = ByteArray(512 * 1024)
                var len: Int
                while (input.read(buffer).also { len = it } != -1) {
                    output.write(buffer, 0, len)
                    onBytesCopied(len)
                }
                output.fd.sync()
            }
        }
    }

    private fun validateDirectory(dir: File) {
        require(dir.isDirectory && !(dir.listFiles().isNullOrEmpty())) {
            appContext.getString(R.string.migration_walking_dir_missing)
        }
    }

    private fun validateAddressesDatabase(file: File) {
        require(file.isFile && file.length() > 100L) {
            appContext.getString(R.string.migration_addresses_missing)
        }

        FileInputStream(file).use { input ->
            val header = ByteArray(16)
            require(input.read(header) == 16) {
                appContext.getString(R.string.migration_addresses_unreadable_header)
            }
            val expected = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
            require(header.contentEquals(expected)) {
                appContext.getString(R.string.migration_addresses_invalid_sqlite)
            }
        }

        val database = SQLiteDatabase.openDatabase(
            file.absolutePath,
            null,
            SQLiteDatabase.OPEN_READONLY
        )
        try {
            for (table in listOf("places", "streets", "addresses")) {
                database.rawQuery(
                    "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",
                    arrayOf(table)
                ).use { cursor ->
                    require(cursor.moveToFirst()) {
                        appContext.getString(R.string.migration_addresses_missing_table, table)
                    }
                }
            }
        } finally {
            database.close()
        }
    }

    private fun validateMbtiles(file: File) {
        require(file.isFile && file.length() > 100L) {
            appContext.getString(R.string.migration_map_missing)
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

        val database = SQLiteDatabase.openDatabase(
            file.absolutePath,
            null,
            SQLiteDatabase.OPEN_READONLY
        )
        try {
            for (table in listOf("metadata", "tiles")) {
                database.rawQuery(
                    "SELECT 1 FROM sqlite_master WHERE (type='table' OR type='view') AND name=?",
                    arrayOf(table)
                ).use { cursor ->
                    require(cursor.moveToFirst()) {
                        appContext.getString(R.string.map_custom_invalid_mbtiles)
                    }
                }
            }
        } finally {
            database.close()
        }
    }

    private fun validateCustomPmtiles(file: File) {
        require(file.isFile && file.length() >= 127L) {
            appContext.getString(R.string.migration_map_missing)
        }

        FileInputStream(file).use { input ->
            val header = ByteArray(127)
            var offset = 0
            while (offset < header.size) {
                val count = input.read(header, offset, header.size - offset)
                require(count > 0) {
                    appContext.getString(R.string.migration_map_incomplete_header)
                }
                offset += count
            }

            val magic = "PMTiles".toByteArray(Charsets.US_ASCII)
            require(header.copyOfRange(0, 7).contentEquals(magic)) {
                appContext.getString(R.string.migration_not_pmtiles)
            }

            require(header[7].toInt() and 0xFF == 3) {
                appContext.getString(R.string.migration_pmtiles_unsupported_version)
            }
        }
    }

    private fun validatePmtiles(file: File) {
        require(file.isFile && file.length() >= 127L) {
            appContext.getString(R.string.migration_map_missing)
        }

        FileInputStream(file).use { input ->
            val header = ByteArray(127)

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

            val magic = "PMTiles".toByteArray(Charsets.US_ASCII)

            require(
                header.copyOfRange(0, 7).contentEquals(magic)
            ) {
                appContext.getString(R.string.migration_not_pmtiles)
            }

            require(header[7].toInt() and 0xFF == 3) {
                appContext.getString(R.string.migration_pmtiles_unsupported_version)
            }

            // Byte 99 in PMTiles v3 header is tile_type (1 = MVT vector tiles).
            require(header[99].toInt() and 0xFF == 1) {
                appContext.getString(R.string.migration_pmtiles_not_mvt)
            }
        }
    }

    private fun validateDatabase(file: File) {
        require(file.isFile && file.length() > 100L) {
            appContext.getString(R.string.migration_db_missing)
        }

        FileInputStream(file).use { input ->
            val header = ByteArray(16)

            require(input.read(header) == 16) {
                appContext.getString(R.string.migration_db_unreadable_header)
            }

            val expected = "SQLite format 3\u0000".toByteArray(
                Charsets.US_ASCII
            )

            require(header.contentEquals(expected)) {
                appContext.getString(R.string.migration_db_invalid_sqlite)
            }
        }

        val database = SQLiteDatabase.openDatabase(
            file.absolutePath,
            null,
            SQLiteDatabase.OPEN_READONLY
        )

        try {
            database.rawQuery(
                "PRAGMA quick_check(1)",
                null
            ).use { cursor ->
                require(
                    cursor.moveToFirst() &&
                        cursor.getString(0).equals("ok", ignoreCase = true)
                ) {
                    appContext.getString(R.string.db_sqlite_check_failed)
                }
            }

            val formatVersion = TransitV6Codec.readFormatVersion(database)
            require(formatVersion == TransitDatabase.SUPPORTED_FORMAT_VERSION) {
                appContext.getString(R.string.migration_db_unsupported_version)
            }

            for (table in TransitV6Codec.REQUIRED_TABLES) {
                database.rawQuery(
                    """
                    SELECT name
                    FROM sqlite_master
                    WHERE type = 'table' AND name = ?
                    """.trimIndent(),
                    arrayOf(table)
                ).use { cursor ->
                    require(cursor.moveToFirst()) {
                        appContext.getString(R.string.db_missing_required_table, table)
                    }
                }
            }

            database.rawQuery(
                """
                SELECT
                    (SELECT COUNT(*) FROM route_patterns),
                    (SELECT COUNT(*) FROM pattern_schedules),
                    (
                        SELECT COUNT(*)
                        FROM route_patterns rp
                        LEFT JOIN pattern_schedules ps
                            ON ps.pattern_id = rp.pattern_id
                        WHERE ps.pattern_id IS NULL
                    )
                """.trimIndent(),
                null
            ).use { cursor ->
                require(cursor.moveToFirst()) {
                    appContext.getString(R.string.migration_db_cannot_check_schedules)
                }

                require(
                    cursor.getLong(0) > 0L &&
                        cursor.getLong(0) == cursor.getLong(1) &&
                        cursor.getLong(2) == 0L
                ) {
                    appContext.getString(R.string.migration_db_invalid_schedules)
                }
            }
        } finally {
            database.close()
        }
    }

    private fun failure(message: String) =
        MigrationResult(
            success = false,
            message = message
        )
}
