package my.parroot.tool.ui

import android.content.Context

/** Tiny persistent store for terminal/UI preferences. */
class AppPrefs(context: Context) {

    private val prefs = context.getSharedPreferences("parroot_prefs", Context.MODE_PRIVATE)

    var fontSize: Int
        get() = prefs.getInt(KEY_FONT_SIZE, DEFAULT_FONT_SIZE).coerceIn(MIN_FONT_SIZE, MAX_FONT_SIZE)
        set(value) {
            prefs.edit().putInt(KEY_FONT_SIZE, value.coerceIn(MIN_FONT_SIZE, MAX_FONT_SIZE)).apply()
        }

    var showExtraKeys: Boolean
        get() = prefs.getBoolean(KEY_EXTRA_KEYS, true)
        set(value) {
            prefs.edit().putBoolean(KEY_EXTRA_KEYS, value).apply()
        }

    var showDock: Boolean
        get() = prefs.getBoolean(KEY_DOCK, true)
        set(value) {
            prefs.edit().putBoolean(KEY_DOCK, value).apply()
        }

    var keepScreenOn: Boolean
        get() = prefs.getBoolean(KEY_KEEP_SCREEN_ON, false)
        set(value) {
            prefs.edit().putBoolean(KEY_KEEP_SCREEN_ON, value).apply()
        }

    companion object {
        const val DEFAULT_FONT_SIZE = 13
        const val MIN_FONT_SIZE = 9
        const val MAX_FONT_SIZE = 24

        private const val KEY_FONT_SIZE = "font_size"
        private const val KEY_EXTRA_KEYS = "show_extra_keys"
        private const val KEY_DOCK = "show_dock"
        private const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
    }
}
