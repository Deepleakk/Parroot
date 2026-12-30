package my.parroot.tool.ui

import android.graphics.Color
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * One semantic color palette shared by the native chrome and xterm.js.
 *
 * The tokens follow the owner's "core colors" idea: main text, body text,
 * secondary text, thick accent, thin lines, background surfaces and semantic
 * danger/warning. The terminal ANSI colors travel with the palette so the
 * shell and the UI always match. Presets can be replaced by a custom palette
 * whose JSON is stored in [AppPrefs].
 */
data class ParrootPalette(
    val id: String,
    val name: String,
    val bg: Int,
    val surface: Int,
    val surfaceAlt: Int,
    val line: Int,
    val textPrimary: Int,
    val textBody: Int,
    val textSecondary: Int,
    val accent: Int,
    val accentDim: Int,
    val danger: Int,
    val warning: Int,
    val selectionBg: Int,
    val selectionFg: Int,
    val ansi: List<Int>
) {

    fun colorOf(key: String): Int = when (key) {
        "bg" -> bg
        "surface" -> surface
        "surfaceAlt" -> surfaceAlt
        "line" -> line
        "textPrimary" -> textPrimary
        "textBody" -> textBody
        "textSecondary" -> textSecondary
        "accent" -> accent
        "accentDim" -> accentDim
        "danger" -> danger
        "warning" -> warning
        "selectionBg" -> selectionBg
        "selectionFg" -> selectionFg
        else -> textBody
    }

    fun withColor(key: String, color: Int): ParrootPalette = when (key) {
        "bg" -> copy(id = CUSTOM_ID, name = "Custom", bg = color)
        "surface" -> copy(id = CUSTOM_ID, name = "Custom", surface = color)
        "surfaceAlt" -> copy(id = CUSTOM_ID, name = "Custom", surfaceAlt = color)
        "line" -> copy(id = CUSTOM_ID, name = "Custom", line = color)
        "textPrimary" -> copy(id = CUSTOM_ID, name = "Custom", textPrimary = color)
        "textBody" -> copy(id = CUSTOM_ID, name = "Custom", textBody = color)
        "textSecondary" -> copy(id = CUSTOM_ID, name = "Custom", textSecondary = color)
        "accent" -> copy(id = CUSTOM_ID, name = "Custom", accent = color)
        "accentDim" -> copy(id = CUSTOM_ID, name = "Custom", accentDim = color)
        "danger" -> copy(id = CUSTOM_ID, name = "Custom", danger = color)
        "warning" -> copy(id = CUSTOM_ID, name = "Custom", warning = color)
        "selectionBg" -> copy(id = CUSTOM_ID, name = "Custom", selectionBg = color)
        "selectionFg" -> copy(id = CUSTOM_ID, name = "Custom", selectionFg = color)
        else -> this
    }

    /** JSON object understood both by SharedPreferences and by app.js. */
    fun toJson(): JSONObject {
        val json = JSONObject()
        json.put("id", id)
        json.put("name", name)
        json.put("bg", hex(bg))
        json.put("surface", hex(surface))
        json.put("surfaceAlt", hex(surfaceAlt))
        json.put("line", hex(line))
        json.put("textPrimary", hex(textPrimary))
        json.put("textBody", hex(textBody))
        json.put("textSecondary", hex(textSecondary))
        json.put("accent", hex(accent))
        json.put("accentDim", hex(accentDim))
        json.put("danger", hex(danger))
        json.put("warning", hex(warning))
        json.put("selectionBg", hex(selectionBg))
        json.put("selectionFg", hex(selectionFg))
        val arr = JSONArray()
        for (c in ansi) arr.put(hex(c))
        json.put("ansi", arr)
        return json
    }

    companion object {
        const val CUSTOM_ID = "custom"

        fun hex(color: Int): String = String.format(Locale.US, "#%06X", 0xFFFFFF and color)

        private fun c(hex: String): Int = Color.parseColor(hex)

        fun fromJson(json: JSONObject?): ParrootPalette? {
            if (json == null) return null
            return try {
                val arr = json.optJSONArray("ansi")
                val ansi = ArrayList<Int>()
                if (arr != null) {
                    for (i in 0 until arr.length()) ansi.add(c(arr.getString(i)))
                }
                val fullAnsi = if (ansi.size == 16) ansi else DEFAULT.ansi
                ParrootPalette(
                    id = json.optString("id", CUSTOM_ID),
                    name = json.optString("name", "Custom"),
                    bg = c(json.getString("bg")),
                    surface = c(json.getString("surface")),
                    surfaceAlt = c(json.getString("surfaceAlt")),
                    line = c(json.getString("line")),
                    textPrimary = c(json.getString("textPrimary")),
                    textBody = c(json.getString("textBody")),
                    textSecondary = c(json.getString("textSecondary")),
                    accent = c(json.getString("accent")),
                    accentDim = c(json.getString("accentDim")),
                    danger = c(json.getString("danger")),
                    warning = c(json.getString("warning")),
                    selectionBg = c(json.getString("selectionBg")),
                    selectionFg = c(json.getString("selectionFg")),
                    ansi = fullAnsi
                )
            } catch (e: Exception) {
                null
            }
        }

        val COLOR_TOKENS: List<Pair<String, String>> = listOf(
            "bg" to "Background",
            "surface" to "Panel",
            "surfaceAlt" to "Pressed / raised",
            "line" to "Thin lines",
            "textPrimary" to "Primary text",
            "textBody" to "Body text",
            "textSecondary" to "Secondary text",
            "accent" to "Accent",
            "accentDim" to "Accent dim",
            "danger" to "Danger",
            "warning" to "Warning",
            "selectionBg" to "Selection fill",
            "selectionFg" to "Selection text"
        )

        private val GRUVBOX_ANSI = listOf(
            "#282828", "#CC241D", "#98971A", "#D79921",
            "#458588", "#B16286", "#689D6A", "#A89984",
            "#928374", "#FB4934", "#B8BB26", "#FABD2F",
            "#83A598", "#D3869B", "#8EC07C", "#EBDBB2"
        ).map { c(it) }

        val GRUVBOX_DARK = ParrootPalette(
            id = "gruvbox_dark",
            name = "Gruvbox Dark",
            bg = c("#282828"),
            surface = c("#32302F"),
            surfaceAlt = c("#3C3836"),
            line = c("#504945"),
            textPrimary = c("#FBF1C7"),
            textBody = c("#EBDBB2"),
            textSecondary = c("#BDAE93"),
            accent = c("#FE8019"),
            accentDim = c("#4A2A17"),
            danger = c("#FF6250"),
            warning = c("#FABD2F"),
            selectionBg = c("#D5C4A1"),
            selectionFg = c("#282828"),
            ansi = GRUVBOX_ANSI
        )

        val GRUVBOX_LIGHT = ParrootPalette(
            id = "gruvbox_light",
            name = "Gruvbox Light",
            bg = c("#FBF1C7"),
            surface = c("#F2E5BC"),
            surfaceAlt = c("#D5C4A1"),
            line = c("#A89984"),
            textPrimary = c("#282828"),
            textBody = c("#3C3836"),
            textSecondary = c("#665C54"),
            accent = c("#AF3A03"),
            accentDim = c("#F2D2B5"),
            danger = c("#9D0006"),
            warning = c("#8F3F00"),
            selectionBg = c("#D5C4A1"),
            selectionFg = c("#282828"),
            ansi = listOf(
                "#FBF1C7", "#CC241D", "#98971A", "#D79921",
                "#458588", "#B16286", "#689D6A", "#7C6F64",
                "#928374", "#9D0006", "#79740E", "#B57614",
                "#076678", "#8F3F71", "#427B58", "#3C3836"
            ).map { c(it) }
        )

        val DARK = ParrootPalette(
            id = "dark",
            name = "Dark",
            bg = c("#121212"),
            surface = c("#1E1E1E"),
            surfaceAlt = c("#2C2C2C"),
            line = c("#444444"),
            textPrimary = c("#FFFFFF"),
            textBody = c("#E0E0E0"),
            textSecondary = c("#A0A0A0"),
            accent = c("#82B1FF"),
            accentDim = c("#1E3A5F"),
            danger = c("#FF6B6B"),
            warning = c("#FFD54F"),
            selectionBg = c("#90CAF9"),
            selectionFg = c("#121212"),
            ansi = listOf(
                "#121212", "#EF5350", "#66BB6A", "#FFCA28",
                "#42A5F5", "#AB47BC", "#26C6DA", "#E0E0E0",
                "#757575", "#FF8A80", "#A5D6A7", "#FFE082",
                "#90CAF9", "#CE93D8", "#80DEEA", "#FFFFFF"
            ).map { c(it) }
        )

        val LIGHT = ParrootPalette(
            id = "light",
            name = "Light",
            bg = c("#FFFFFF"),
            surface = c("#F5F5F5"),
            surfaceAlt = c("#E0E0E0"),
            line = c("#BDBDBD"),
            textPrimary = c("#111111"),
            textBody = c("#212121"),
            textSecondary = c("#5F5F5F"),
            accent = c("#1565C0"),
            accentDim = c("#D6E4F5"),
            danger = c("#C62828"),
            warning = c("#8A5A00"),
            selectionBg = c("#90CAF9"),
            selectionFg = c("#111111"),
            ansi = listOf(
                "#111111", "#C62828", "#2E7D32", "#8A5A00",
                "#1565C0", "#6A1B9A", "#00838F", "#BDBDBD",
                "#757575", "#E53935", "#43A047", "#F9A825",
                "#1E88E5", "#8E24AA", "#00ACC1", "#212121"
            ).map { c(it) }
        )

        val NORD = ParrootPalette(
            id = "nord",
            name = "Nord",
            bg = c("#2E3440"),
            surface = c("#3B4252"),
            surfaceAlt = c("#434C5E"),
            line = c("#4C566A"),
            textPrimary = c("#ECEFF4"),
            textBody = c("#E5E9F0"),
            textSecondary = c("#D8DEE9"),
            accent = c("#88C0D0"),
            accentDim = c("#3B4F5C"),
            danger = c("#FF7A85"),
            warning = c("#EBCB8B"),
            selectionBg = c("#88C0D0"),
            selectionFg = c("#2E3440"),
            ansi = listOf(
                "#3B4252", "#BF616A", "#A3BE8C", "#EBCB8B",
                "#81A1C1", "#B48EAD", "#88C0D0", "#E5E9F0",
                "#4C566A", "#D08770", "#8FBCBB", "#D8A65C",
                "#5E81AC", "#B48EAD", "#8FBCBB", "#ECEFF4"
            ).map { c(it) }
        )

        val SOLARIZED_DARK = ParrootPalette(
            id = "solarized_dark",
            name = "Solarized Dark",
            bg = c("#002B36"),
            surface = c("#073642"),
            surfaceAlt = c("#0A4653"),
            line = c("#586E75"),
            textPrimary = c("#FDF6E3"),
            textBody = c("#EEE8D5"),
            textSecondary = c("#93A1A1"),
            accent = c("#2AA198"),
            accentDim = c("#0E4A52"),
            danger = c("#FF6B6B"),
            warning = c("#B58900"),
            selectionBg = c("#93A1A1"),
            selectionFg = c("#002B36"),
            ansi = listOf(
                "#073642", "#DC322F", "#859900", "#B58900",
                "#268BD2", "#D33682", "#2AA198", "#EEE8D5",
                "#586E75", "#CB4B16", "#93A1A1", "#839496",
                "#657B83", "#6C71C4", "#93A1A1", "#FDF6E3"
            ).map { c(it) }
        )

        val PRESETS: List<ParrootPalette> = listOf(
            GRUVBOX_DARK,
            GRUVBOX_LIGHT,
            DARK,
            LIGHT,
            NORD,
            SOLARIZED_DARK
        )

        val DEFAULT: ParrootPalette = GRUVBOX_DARK

        fun preset(id: String): ParrootPalette? = PRESETS.firstOrNull { it.id == id }
    }
}
