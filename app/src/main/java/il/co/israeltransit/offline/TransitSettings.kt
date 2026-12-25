// app/src/main/java/il/co/israeltransit/offline/TransitSettings.kt
package il.co.israeltransit.offline

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.LocaleList
import androidx.annotation.StringRes
import androidx.compose.ui.graphics.Color
import il.co.israeltransit.offline.database.TransitV6Codec
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

enum class AppLanguage(val languageTag: String, @StringRes val titleRes: Int) {
    HEBREW("he", R.string.settings_language_hebrew),
    ENGLISH("en", R.string.settings_language_english)
}

enum class AppThemeMode {
    SYSTEM,
    LIGHT,
    DARK
}

enum class TransitModePreference {
    ALL,
    PREFER_TRAIN,
    BUS_ONLY
}

enum class RouteSortPreference(
    @StringRes val titleRes: Int,
    @StringRes val descriptionRes: Int
) {
    DEFAULT(R.string.sort_pref_default_title, R.string.sort_pref_default_desc),
    EARLIEST_ARRIVAL(R.string.sort_pref_earliest_title, R.string.sort_pref_earliest_desc),
    FASTEST(R.string.sort_pref_fastest_title, R.string.sort_pref_fastest_desc),
    DIRECT(R.string.sort_pref_direct_title, R.string.sort_pref_direct_desc)
}

enum class AppFontScale(@StringRes val titleRes: Int, val scale: Float?) {
    DEVICE_DEFAULT(R.string.font_scale_default, null),
    SMALL(R.string.font_scale_small, 0.88f),
    NORMAL(R.string.font_scale_normal, 1.0f),
    LARGE(R.string.font_scale_large, 1.15f),
    EXTRA_LARGE(R.string.font_scale_extra_large, 1.30f)
}

enum class AppBackgroundColor(
    @StringRes val titleRes: Int,
    val lightColor: Color?,
    val darkColor: Color?
) {
    DEFAULT(R.string.bg_color_default, null, null),
    SOFT_GREEN(R.string.bg_color_soft_green, Color(0xFFE3F6E8), Color(0xFF0E2115)),
    SOFT_BLUE(R.string.bg_color_soft_blue, Color(0xFFE3EFFD), Color(0xFF0E1B2E)),
    WARM_CREAM(R.string.bg_color_warm_cream, Color(0xFFF8F2E4), Color(0xFF1F1A11)),
    CLEAN_GRAY(R.string.bg_color_clean_gray, Color(0xFFECEFF4), Color(0xFF141820)),
    SOFT_PURPLE(R.string.bg_color_soft_purple, Color(0xFFEEEAF9), Color(0xFF191428)),
    STRONG_GREEN(R.string.bg_color_strong_green, Color(0xFFA5DFB6), Color(0xFF082E17)),
    STRONG_BLUE(R.string.bg_color_strong_blue, Color(0xFFA8CEFA), Color(0xFF092246)),
    STRONG_GOLD(R.string.bg_color_strong_gold, Color(0xFFF3D58A), Color(0xFF2D2106)),
    STRONG_PURPLE(R.string.bg_color_strong_purple, Color(0xFFC8B9F6), Color(0xFF201342)),
    STRONG_ROSE(R.string.bg_color_strong_rose, Color(0xFFF4B6C2), Color(0xFF33111A)),
    STRONG_SLATE(R.string.bg_color_strong_slate, Color(0xFFB8C2CE), Color(0xFF06090F))
}

enum class AppDensityMode(@StringRes val titleRes: Int) {
    COMFORTABLE(R.string.density_comfortable),
    COMPACT(R.string.density_compact)
}

enum class AlightAlertType(@StringRes val titleRes: Int) {
    VIBRATE(R.string.alert_type_vibrate),
    SOUND(R.string.alert_type_sound),
    SOUND_AND_VIBRATE(R.string.alert_type_sound_and_vibrate)
}

enum class AppColorTheme(
    @StringRes val titleRes: Int,
    val primary: Color,
    val secondary: Color,
    val backgroundLight: Color = Color(0xFFF1F5F9),
    val backgroundDark: Color = Color(0xFF111827),
    val surfaceLight: Color = Color(0xFFFFFFFF),
    val surfaceDark: Color = Color(0xFF1F2937),
    val cardBorderLight: Color = Color(0xFFCBD5E1),
    val cardBorderDark: Color = Color(0xFF374151),
    val accentSoftLight: Color = Color(0xFFE2E8F0),
    val accentSoftDark: Color = Color(0xFF263238)
) {
    BLUE(
        titleRes = R.string.color_theme_blue,
        primary = Color(0xFF1565C0),
        secondary = Color(0xFF00897B),
        backgroundLight = Color(0xFFF0F4F8),
        backgroundDark = Color(0xFF0F172A),
        surfaceLight = Color(0xFFFFFFFF),
        surfaceDark = Color(0xFF1E293B),
        cardBorderLight = Color(0xFFBFDBFE),
        cardBorderDark = Color(0xFF334155),
        accentSoftLight = Color(0xFFE0EFFF),
        accentSoftDark = Color(0xFF1E3A5F)
    ),
    TEAL(
        titleRes = R.string.color_theme_teal,
        primary = Color(0xFF00796B),
        secondary = Color(0xFF0288D1),
        backgroundLight = Color(0xFFF0F7F6),
        backgroundDark = Color(0xFF0C1F1C),
        surfaceLight = Color(0xFFFFFFFF),
        surfaceDark = Color(0xFF142E2A),
        cardBorderLight = Color(0xFFB2DFDB),
        cardBorderDark = Color(0xFF1D4A43),
        accentSoftLight = Color(0xFFE0F2F1),
        accentSoftDark = Color(0xFF194D44)
    ),
    INDIGO(
        titleRes = R.string.color_theme_indigo,
        primary = Color(0xFF3F51B5),
        secondary = Color(0xFF7E57C2),
        backgroundLight = Color(0xFFF3F3FA),
        backgroundDark = Color(0xFF121426),
        surfaceLight = Color(0xFFFFFFFF),
        surfaceDark = Color(0xFF1C1E38),
        cardBorderLight = Color(0xFFC5CAE9),
        cardBorderDark = Color(0xFF2E3258),
        accentSoftLight = Color(0xFFE8EAF6),
        accentSoftDark = Color(0xFF282B54)
    ),
    AMBER(
        titleRes = R.string.color_theme_amber,
        primary = Color(0xFFD97706),
        secondary = Color(0xFFB45309),
        backgroundLight = Color(0xFFFDF8F3),
        backgroundDark = Color(0xFF1C160C),
        surfaceLight = Color(0xFFFFFFFF),
        surfaceDark = Color(0xFF2A2114),
        cardBorderLight = Color(0xFFFDE68A),
        cardBorderDark = Color(0xFF45361F),
        accentSoftLight = Color(0xFFFEF3C7),
        accentSoftDark = Color(0xFF3D2D16)
    )
}

data class ClockChangeAlert(
    val transitionId: String,
    val isSummerTime: Boolean,
    val transitionEpochMillis: Long,
    val title: String,
    val message: String
)

data class DataExpiredAlert(
    val endDateInt: Int,
    val formattedEndDate: String
)

class TransitSettings(context: Context) {

    private val appContext = context.applicationContext ?: context

    private val preferences = appContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE
    )

    companion object {
        private const val PREFERENCES_NAME = "israel_transit_settings"
        private const val KEY_APP_LANGUAGE = "app_language"
        private const val KEY_MAX_TRANSFERS = "max_transfers"
        private const val KEY_MIN_TRANSFER_MINUTES = "min_transfer_minutes"
        private const val KEY_MAX_TRANSFER_WAIT_ENABLED = "max_transfer_wait_enabled"
        private const val KEY_MAX_TRANSFER_WAIT_MINUTES = "max_transfer_wait_minutes"
        private const val KEY_MAX_WAIT_UNIFIED_MIGRATED = "max_wait_unified_migrated"
        private const val KEY_ALLOW_WALKING_TRANSFERS = "allow_walking_transfers"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_COLOR_THEME = "color_theme"
        private const val KEY_BACKGROUND_COLOR = "background_color"
        private const val KEY_FONT_SCALE = "font_scale"
        private const val KEY_HIGH_CONTRAST = "high_contrast_mode"
        private const val KEY_DENSITY_MODE = "density_mode"
        private const val KEY_TRANSIT_MODE = "transit_mode_preference"
        private const val KEY_ROUTE_SORT_PREFERENCE = "route_sort_preference"
        private const val KEY_HOME_CITY = "home_city"
        private const val KEY_ALIGHT_VIBRATION = "alight_vibration"
        private const val KEY_ALIGHT_ALERT_TYPE = "alight_alert_type"
        private const val KEY_ALIGHT_RINGTONE_URI = "alight_ringtone_uri"
        private const val KEY_ALIGHT_RINGTONE_TITLE = "alight_ringtone_title"
        private const val KEY_DISMISSED_CLOCK_CHANGE = "dismissed_clock_change_transition"
        private const val KEY_DISMISSED_EXPIRED_DB_END_DATE = "dismissed_expired_db_end_date"
        private const val KEY_DISMISSED_EXPIRED_UNTIL_EPOCH_DAY = "dismissed_expired_until_epoch_day"

        const val DEFAULT_MAX_TRANSFERS = 3
        const val DEFAULT_MIN_TRANSFER_MINUTES = 3
        const val DEFAULT_MAX_TRANSFER_WAIT_MINUTES = 0
        const val DEFAULT_ALLOW_WALKING_TRANSFERS = true

        fun resolveLocale(language: AppLanguage): Locale {
            return Locale.forLanguageTag(language.languageTag)
        }

        fun getSavedLanguage(context: Context): AppLanguage {
            val base = context.applicationContext ?: context
            val prefs = base.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            val name = prefs.getString(KEY_APP_LANGUAGE, AppLanguage.HEBREW.name)
            return try {
                AppLanguage.valueOf(name ?: AppLanguage.HEBREW.name)
            } catch (_: Exception) {
                AppLanguage.HEBREW
            }
        }

        fun createLanguageOverrideConfiguration(
            context: Context,
            language: AppLanguage = getSavedLanguage(context)
        ): Configuration {
            val locale = resolveLocale(language)
            Locale.setDefault(locale)

            return Configuration().apply {
                setLocale(locale)
                setLocales(LocaleList(locale))
                setLayoutDirection(locale)
            }
        }

        fun wrapContextWithAppLanguage(
            base: Context,
            language: AppLanguage = getSavedLanguage(base)
        ): Context {
            val locale = resolveLocale(language)
            Locale.setDefault(locale)

            val config = Configuration(base.resources.configuration)
            config.setLocale(locale)
            config.setLocales(LocaleList(locale))
            config.setLayoutDirection(locale)
            return base.createConfigurationContext(config)
        }

        fun applyLanguageToResources(
            resources: Resources,
            language: AppLanguage
        ) {
            val locale = resolveLocale(language)
            Locale.setDefault(locale)

            val config = Configuration(resources.configuration)
            config.setLocale(locale)
            config.setLocales(LocaleList(locale))
            config.setLayoutDirection(locale)
            @Suppress("DEPRECATION")
            resources.updateConfiguration(config, resources.displayMetrics)
        }

        fun applyLanguageToApplication(
            context: Context,
            language: AppLanguage = getSavedLanguage(context)
        ) {
            val app = context.applicationContext ?: context
            applyLanguageToResources(app.resources, language)
        }
    }

    var appLanguage: AppLanguage
        get() {
            val name = preferences.getString(KEY_APP_LANGUAGE, AppLanguage.HEBREW.name)
            return try { AppLanguage.valueOf(name ?: AppLanguage.HEBREW.name) } catch (_: Exception) { AppLanguage.HEBREW }
        }
        set(value) {
            preferences.edit().putString(KEY_APP_LANGUAGE, value.name).commit()
            applyLanguageToApplication(appContext, value)
        }

    var maxTransfers: Int
        get() = preferences.getInt(KEY_MAX_TRANSFERS, DEFAULT_MAX_TRANSFERS).coerceIn(0, 5)
        set(value) { preferences.edit().putInt(KEY_MAX_TRANSFERS, value.coerceIn(0, 5)).apply() }

    var minTransferMinutes: Int
        get() = preferences.getInt(KEY_MIN_TRANSFER_MINUTES, DEFAULT_MIN_TRANSFER_MINUTES).coerceIn(1, 15)
        set(value) { preferences.edit().putInt(KEY_MIN_TRANSFER_MINUTES, value.coerceIn(1, 15)).apply() }

    val maxTransferWaitEnabled: Boolean
        get() = maxTransferWaitMinutes > 0

    var maxTransferWaitMinutes: Int
        get() {
            val migrated = preferences.getBoolean(KEY_MAX_WAIT_UNIFIED_MIGRATED, false)
            if (!migrated) {
                val oldEnabled = preferences.getBoolean(KEY_MAX_TRANSFER_WAIT_ENABLED, false)
                if (!oldEnabled) return 0
            }
            val raw = preferences.getInt(KEY_MAX_TRANSFER_WAIT_MINUTES, DEFAULT_MAX_TRANSFER_WAIT_MINUTES)
            return if (raw <= 0) 0 else raw.coerceIn(minTransferMinutes.coerceAtLeast(10), 90)
        }
        set(value) {
            val sanitized = if (value <= 0) 0 else value.coerceIn(minTransferMinutes.coerceAtLeast(10), 90)
            preferences.edit()
                .putInt(KEY_MAX_TRANSFER_WAIT_MINUTES, sanitized)
                .putBoolean(KEY_MAX_TRANSFER_WAIT_ENABLED, sanitized > 0)
                .putBoolean(KEY_MAX_WAIT_UNIFIED_MIGRATED, true)
                .apply()
        }

    var allowWalkingTransfers: Boolean
        get() = preferences.getBoolean(KEY_ALLOW_WALKING_TRANSFERS, DEFAULT_ALLOW_WALKING_TRANSFERS)
        set(value) { preferences.edit().putBoolean(KEY_ALLOW_WALKING_TRANSFERS, value).apply() }

    var transitModePreference: TransitModePreference
        get() {
            val name = preferences.getString(KEY_TRANSIT_MODE, TransitModePreference.ALL.name)
            return try { TransitModePreference.valueOf(name ?: TransitModePreference.ALL.name) } catch (_: Exception) { TransitModePreference.ALL }
        }
        set(value) { preferences.edit().putString(KEY_TRANSIT_MODE, value.name).apply() }

    var routeSortPreference: RouteSortPreference
        get() {
            val name = preferences.getString(KEY_ROUTE_SORT_PREFERENCE, RouteSortPreference.DEFAULT.name)
            return try { RouteSortPreference.valueOf(name ?: RouteSortPreference.DEFAULT.name) } catch (_: Exception) { RouteSortPreference.DEFAULT }
        }
        set(value) { preferences.edit().putString(KEY_ROUTE_SORT_PREFERENCE, value.name).apply() }

    var homeCity: String
        get() = preferences.getString(KEY_HOME_CITY, "") ?: ""
        set(value) { preferences.edit().putString(KEY_HOME_CITY, value.trim()).apply() }

    var alightVibrationEnabled: Boolean
        get() = preferences.getBoolean(KEY_ALIGHT_VIBRATION, false)
        set(value) { preferences.edit().putBoolean(KEY_ALIGHT_VIBRATION, value).apply() }

    var alightAlertType: AlightAlertType
        get() {
            val name = preferences.getString(KEY_ALIGHT_ALERT_TYPE, AlightAlertType.VIBRATE.name)
            return try { AlightAlertType.valueOf(name ?: AlightAlertType.VIBRATE.name) } catch (_: Exception) { AlightAlertType.VIBRATE }
        }
        set(value) { preferences.edit().putString(KEY_ALIGHT_ALERT_TYPE, value.name).apply() }

    var alightAlertRingtoneUri: String
        get() = preferences.getString(KEY_ALIGHT_RINGTONE_URI, "") ?: ""
        set(value) { preferences.edit().putString(KEY_ALIGHT_RINGTONE_URI, value).apply() }

    var alightAlertRingtoneTitle: String
        get() {
            val defaultTitle = appContext.getString(R.string.settings_default_ringtone_title)
            return preferences.getString(KEY_ALIGHT_RINGTONE_TITLE, defaultTitle) ?: defaultTitle
        }
        set(value) { preferences.edit().putString(KEY_ALIGHT_RINGTONE_TITLE, value).apply() }

    var themeMode: AppThemeMode
        get() {
            val name = preferences.getString(KEY_THEME_MODE, AppThemeMode.SYSTEM.name)
            return try { AppThemeMode.valueOf(name ?: AppThemeMode.SYSTEM.name) } catch (_: Exception) { AppThemeMode.SYSTEM }
        }
        set(value) { preferences.edit().putString(KEY_THEME_MODE, value.name).apply() }

    var colorTheme: AppColorTheme
        get() {
            val name = preferences.getString(KEY_COLOR_THEME, AppColorTheme.BLUE.name)
            return try { AppColorTheme.valueOf(name ?: AppColorTheme.BLUE.name) } catch (_: Exception) { AppColorTheme.BLUE }
        }
        set(value) { preferences.edit().putString(KEY_COLOR_THEME, value.name).apply() }

    var backgroundColor: AppBackgroundColor
        get() {
            val name = preferences.getString(KEY_BACKGROUND_COLOR, AppBackgroundColor.DEFAULT.name)
            return try { AppBackgroundColor.valueOf(name ?: AppBackgroundColor.DEFAULT.name) } catch (_: Exception) { AppBackgroundColor.DEFAULT }
        }
        set(value) { preferences.edit().putString(KEY_BACKGROUND_COLOR, value.name).apply() }

    var fontScale: AppFontScale
        get() {
            val name = preferences.getString(KEY_FONT_SCALE, AppFontScale.DEVICE_DEFAULT.name)
            return try { AppFontScale.valueOf(name ?: AppFontScale.DEVICE_DEFAULT.name) } catch (_: Exception) { AppFontScale.DEVICE_DEFAULT }
        }
        set(value) { preferences.edit().putString(KEY_FONT_SCALE, value.name).apply() }

    var highContrastMode: Boolean
        get() = preferences.getBoolean(KEY_HIGH_CONTRAST, false)
        set(value) { preferences.edit().putBoolean(KEY_HIGH_CONTRAST, value).apply() }

    var densityMode: AppDensityMode
        get() {
            val name = preferences.getString(KEY_DENSITY_MODE, AppDensityMode.COMFORTABLE.name)
            return try { AppDensityMode.valueOf(name ?: AppDensityMode.COMFORTABLE.name) } catch (_: Exception) { AppDensityMode.COMFORTABLE }
        }
        set(value) { preferences.edit().putString(KEY_DENSITY_MODE, value.name).apply() }

    fun resolveSecondaryColor(): Color = colorTheme.secondary

    fun resolveBackgroundColor(isDark: Boolean): Color {
        val custom = if (isDark) backgroundColor.darkColor else backgroundColor.lightColor
        return custom ?: if (isDark) colorTheme.backgroundDark else colorTheme.backgroundLight
    }

    var dismissedClockChangeId: String?
        get() = preferences.getString(KEY_DISMISSED_CLOCK_CHANGE, null)
        set(value) { preferences.edit().putString(KEY_DISMISSED_CLOCK_CHANGE, value).apply() }

    var dismissedExpiredDbEndDate: Int
        get() = preferences.getInt(KEY_DISMISSED_EXPIRED_DB_END_DATE, 0)
        set(value) { preferences.edit().putInt(KEY_DISMISSED_EXPIRED_DB_END_DATE, value).apply() }

    var dismissedExpiredUntilEpochDay: Long
        get() = preferences.getLong(KEY_DISMISSED_EXPIRED_UNTIL_EPOCH_DAY, 0L)
        set(value) { preferences.edit().putLong(KEY_DISMISSED_EXPIRED_UNTIL_EPOCH_DAY, value).apply() }

    fun dismissDatabaseExpiredAlert(endDateInt: Int) {
        val untilEpochDay = LocalDate.now(ZoneId.of("Asia/Jerusalem")).plusMonths(1).toEpochDay()
        preferences.edit()
            .putInt(KEY_DISMISSED_EXPIRED_DB_END_DATE, endDateInt)
            .putLong(KEY_DISMISSED_EXPIRED_UNTIL_EPOCH_DAY, untilEpochDay)
            .apply()
    }

    /**
     * בדיקה האם פג תוקף מאגר הנתונים לפי תאריך השירות האחרון בקובץ (ולא לפי מועד הייבוא).
     * אם המשתמש לחץ 'אל תציג שוב', ההתראה תושתק למשך חודש או עד שקובץ נתונים חדש יפוג (המוקדם מביניהם).
     */
    fun checkDatabaseExpiredAlert(maxServiceDateInt: Int?): DataExpiredAlert? {
        if (maxServiceDateInt == null || maxServiceDateInt <= 0) return null

        return try {
            val endDate = TransitV6Codec.fromDateInt(maxServiceDateInt) ?: return null
            val today = LocalDate.now(ZoneId.of("Asia/Jerusalem"))
            if (!today.isAfter(endDate)) return null

            if (dismissedExpiredDbEndDate == maxServiceDateInt &&
                today.toEpochDay() < dismissedExpiredUntilEpochDay
            ) {
                return null
            }

            val formattedDate = endDate.format(DateTimeFormatter.ofPattern("dd/MM/yyyy"))
            DataExpiredAlert(
                endDateInt = maxServiceDateInt,
                formattedEndDate = formattedDate
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * בדיקה האם התרחשה החלפת שעון בישראל (קיץ/חורף) לאחר שהותקן מאגר הנתונים הנוכחי,
     * והאם המשתמש טרם ביטל את ההודעה עבור החלפה ספציפית זו.
     */
    fun checkClockChangeAlert(lastDatabaseUpdateMillis: Long): ClockChangeAlert? {
        if (lastDatabaseUpdateMillis <= 0L) return null

        return try {
            val zoneRules = ZoneId.of("Asia/Jerusalem").rules
            val nowInstant = Instant.now()
            val previousTransition = zoneRules.previousTransition(nowInstant) ?: return null

            val transitionMillis = previousTransition.instant.toEpochMilli()

            // אם מאגר הנתונים עודכן לפני מועד החלפת השעון האחרון
            if (lastDatabaseUpdateMillis < transitionMillis) {
                val isSummer = previousTransition.isGap // במעבר לשעון קיץ מדלגים על שעה
                val transitionId = "${transitionMillis}_${if (isSummer) "SUMMER" else "WINTER"}"

                // אם המשתמש כבר בחר 'אל תראה לי שוב' עבור החלפה זו - לא נציג
                if (dismissedClockChangeId == transitionId) {
                    return null
                }

                val title = appContext.getString(
                    if (isSummer) R.string.clock_change_summer_title else R.string.clock_change_winter_title
                )
                val message = appContext.getString(
                    if (isSummer) R.string.clock_change_summer_message else R.string.clock_change_winter_message
                )

                ClockChangeAlert(
                    transitionId = transitionId,
                    isSummerTime = isSummer,
                    transitionEpochMillis = transitionMillis,
                    title = title,
                    message = message
                )
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }
}
