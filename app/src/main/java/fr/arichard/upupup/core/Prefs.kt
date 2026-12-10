package fr.arichard.upupup.core

import android.content.Context

/** How the alarm time is picked in the editor. */
enum class TimePickerMode { WHEEL, CLOCK }

/** App colour scheme (main screens only; the ring screen keeps its own). */
enum class AppTheme { CLASSIC, SAGE }

/** App-level settings. */
class Prefs(context: Context) {

    private val prefs =
        context.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Walk-mission thresholds, tuned live from the mission's debug panel. */
    var walkTuning: fr.arichard.upupup.mission.WalkTuning
        get() {
            val defaults = fr.arichard.upupup.mission.WalkTuning()
            return fr.arichard.upupup.mission.WalkTuning(
                mode = runCatching {
                    fr.arichard.upupup.mission.WalkMode.valueOf(
                        prefs.getString("walk_mode", null) ?: ""
                    )
                }.getOrDefault(defaults.mode),
                segmentMeters = prefs.getFloat("walk_segment_m", defaults.segmentMeters),
                maxSpeedMps = prefs.getFloat("walk_max_speed", defaults.maxSpeedMps),
            )
        }
        set(value) = prefs.edit()
            .putString("walk_mode", value.mode.name)
            .putFloat("walk_segment_m", value.segmentMeters)
            .putFloat("walk_max_speed", value.maxSpeedMps)
            .apply()

    var autoUpdate: Boolean
        get() = prefs.getBoolean("auto_update", true)
        set(value) = prefs.edit().putBoolean("auto_update", value).apply()

    /** Opt-in to every release, pre-releases included, instead of stable ones only. */
    var betaUpdates: Boolean
        get() = prefs.getBoolean("beta_updates", false)
        set(value) = prefs.edit().putBoolean("beta_updates", value).apply()

    /** Minutes before an alarm rings to post a heads-up notification; 0 = off. */
    var preAlarmMinutes: Int
        get() = prefs.getInt("pre_alarm_minutes", 10)
        set(value) = prefs.edit().putInt("pre_alarm_minutes", value).apply()

    /** Editor time-selection style. */
    var timePickerMode: TimePickerMode
        get() = runCatching {
            TimePickerMode.valueOf(prefs.getString("time_picker_mode", null) ?: "")
        }.getOrDefault(TimePickerMode.WHEEL)
        set(value) = prefs.edit().putString("time_picker_mode", value.name).apply()

    /** Colour scheme of the main screens. */
    var appTheme: AppTheme
        get() = runCatching {
            AppTheme.valueOf(prefs.getString("app_theme", null) ?: "")
        }.getOrDefault(AppTheme.CLASSIC)
        set(value) = prefs.edit().putString("app_theme", value.name).apply()

    /** Snooze gesture on the ring screen: swipe up (default) or a tap button. */
    var swipeToSnooze: Boolean
        get() = prefs.getBoolean("swipe_to_snooze", true)
        set(value) = prefs.edit().putBoolean("swipe_to_snooze", value).apply()

    /** Pause alarm sound and vibration while the user is actively doing the wake-up mission. */
    var missionQuiet: Boolean
        get() = prefs.getBoolean("mission_quiet", true)
        set(value) = prefs.edit().putBoolean("mission_quiet", value).apply()

    /** App-wide sound output; alarms with [Output.DEFAULT] follow this. */
    var defaultOutput: Output
        get() = runCatching { Output.valueOf(prefs.getString("default_output", null) ?: "") }
            .getOrDefault(Output.AUTO)
        set(value) = prefs.edit().putString("default_output", value.name).apply()

    var lastUpdateCheck: Long
        get() = prefs.getLong("last_update_check", 0)
        set(value) = prefs.edit().putLong("last_update_check", value).apply()

    var updateDeferred: Boolean
        get() = prefs.getBoolean("update_deferred", false)
        set(value) = prefs.edit().putBoolean("update_deferred", value).apply()

    /** Show the release-notes popup after app updates. */
    var showReleaseNotes: Boolean
        get() = prefs.getBoolean("show_release_notes", true)
        set(value) = prefs.edit().putBoolean("show_release_notes", value).apply()

    /** Version whose release notes were last shown. */
    var lastSeenVersion: String?
        get() = prefs.getString("last_seen_version", null)
        set(value) = prefs.edit().putString("last_seen_version", value).apply()

    /** One-time prompts we don't want to nag about. */
    var fullScreenPromptShown: Boolean
        get() = prefs.getBoolean("fullscreen_prompt_shown", false)
        set(value) = prefs.edit().putBoolean("fullscreen_prompt_shown", value).apply()
}
