package my.parroot.tool.ui

import android.content.Context
import org.json.JSONObject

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

    var keepScreenOn: Boolean
        get() = prefs.getBoolean(KEY_KEEP_SCREEN_ON, false)
        set(value) {
            prefs.edit().putBoolean(KEY_KEEP_SCREEN_ON, value).apply()
        }

    var themeId: String
        get() = prefs.getString(KEY_THEME_ID, ParrootPalette.DEFAULT.id) ?: ParrootPalette.DEFAULT.id
        set(value) {
            prefs.edit().putString(KEY_THEME_ID, value).apply()
        }

    var customPaletteJson: String?
        get() = prefs.getString(KEY_CUSTOM_PALETTE, null)
        set(value) {
            prefs.edit().putString(KEY_CUSTOM_PALETTE, value).apply()
        }

    var terminalFont: String
        get() = prefs.getString(KEY_TERMINAL_FONT, FONT_JETBRAINS) ?: FONT_JETBRAINS
        set(value) {
            prefs.edit().putString(KEY_TERMINAL_FONT, value).apply()
        }

    var hideSoftKeyboardWithHardware: Boolean
        get() = prefs.getBoolean(KEY_HIDE_KEYBOARD_HARDWARE, false)
        set(value) {
            prefs.edit().putBoolean(KEY_HIDE_KEYBOARD_HARDWARE, value).apply()
        }

    var extraKeysLayout: String
        get() = prefs.getString(KEY_EXTRA_KEYS_LAYOUT, DEFAULT_EXTRA_KEYS) ?: DEFAULT_EXTRA_KEYS
        set(value) {
            prefs.edit().putString(KEY_EXTRA_KEYS_LAYOUT, value).apply()
        }

    /** XDis display scale mode, one of the XDIS_SCALE_* constants. */
    var xdisScale: String
        get() = prefs.getString(KEY_XDIS_SCALE, XDIS_SCALE_EXACT) ?: XDIS_SCALE_EXACT
        set(value) {
            prefs.edit().putString(KEY_XDIS_SCALE, value).apply()
        }

    fun currentPalette(): ParrootPalette {
        if (themeId == ParrootPalette.CUSTOM_ID) {
            val custom = try {
                ParrootPalette.fromJson(JSONObject(customPaletteJson ?: "{}"))
            } catch (e: Exception) {
                null
            }
            if (custom != null) return custom
        }
        return ParrootPalette.preset(themeId) ?: ParrootPalette.DEFAULT
    }

    fun saveCustomPalette(palette: ParrootPalette) {
        customPaletteJson = palette.toJson().toString()
        themeId = ParrootPalette.CUSTOM_ID
    }

    companion object {
        const val DEFAULT_FONT_SIZE = 13
        const val MIN_FONT_SIZE = 4
        const val MAX_FONT_SIZE = 24

        const val FONT_JETBRAINS = "jetbrains"
        const val FONT_FIRAMONO = "firamono"
        const val FONT_IBMPLEX = "ibmplex"
        const val FONT_UBUNTUMONO = "ubuntumono"
        const val FONT_COUSINE = "cousine"
        const val FONT_SHARETECH = "sharetech"

        const val EXTRA_KEY_ESC = "esc"
        const val EXTRA_KEY_CTRL = "ctrl"
        const val EXTRA_KEY_ALT = "alt"
        const val EXTRA_KEY_SHIFT = "shift"
        const val EXTRA_KEY_TAB = "tab"
        const val EXTRA_KEY_ENTER = "enter"
        const val EXTRA_KEY_LEFT = "left"
        const val EXTRA_KEY_UP = "up"
        const val EXTRA_KEY_DOWN = "down"
        const val EXTRA_KEY_RIGHT = "right"
        const val EXTRA_KEY_MINUS = "minus"
        const val EXTRA_KEY_SLASH = "slash"
        const val EXTRA_KEY_TILDE = "tilde"
        const val EXTRA_KEY_PIPE = "pipe"
        const val EXTRA_KEY_BACKSPACE = "backspace"
        const val EXTRA_KEY_DELETE = "delete"
        const val EXTRA_KEY_HOME = "home"
        const val EXTRA_KEY_END = "end"
        const val EXTRA_KEY_PGUP = "pgup"
        const val EXTRA_KEY_PGDN = "pgdn"
        const val EXTRA_KEY_BACKTICK = "backtick"
        const val EXTRA_KEY_CTRL_C = "ctrl_c"
        const val EXTRA_KEY_CTRL_D = "ctrl_d"
        const val EXTRA_KEY_CTRL_L = "ctrl_l"
        const val EXTRA_KEY_CTRL_Z = "ctrl_z"
        const val EXTRA_KEY_EMPTY = "empty"

        const val DEFAULT_EXTRA_KEYS =
            "esc,ctrl,alt,tab,tilde,pipe,left,up,down,right,minus,slash"

        const val XDIS_SCALE_EXACT = "exact"
        const val XDIS_SCALE_FILL = "fill"
        const val XDIS_SCALE_STRETCH = "stretch"
        const val XDIS_SCALE_ACTUAL = "actual"

        private const val KEY_FONT_SIZE = "font_size"
        private const val KEY_EXTRA_KEYS = "show_extra_keys"
        private const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
        private const val KEY_THEME_ID = "theme_id"
        private const val KEY_CUSTOM_PALETTE = "custom_palette"
        private const val KEY_TERMINAL_FONT = "terminal_font"
        private const val KEY_HIDE_KEYBOARD_HARDWARE = "hide_keyboard_hardware"
        private const val KEY_EXTRA_KEYS_LAYOUT = "extra_keys_layout"
        private const val KEY_XDIS_SCALE = "xdis_scale"
    }
}
