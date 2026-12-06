package com.openless.app

import android.content.Context
import android.graphics.Color

/** [LOCAL-ONLY] Colors one skin uses for one theme (dark or light). */
internal data class ImePalette(
    /** Panel background behind the keys. */
    val panel: Int,
    /** Ordinary key face. */
    val key: Int,
    /** Text/icons on ordinary keys. */
    val keyText: Int,
    /** Thin divider lines (candidate bar). */
    val divider: Int,
    /** Action keys (backspace, return, the stroke panel's right rail). */
    val accent: Int,
    /** Red text: the first candidate, the active side of a toggle. */
    val accentText: Int,
    /** The code being typed (stroke and pinyin). */
    val encode: Int,
    /** Secondary text/icons: inactive tabs, hints, list type icons. */
    val muted: Int,
)

/** How a key face is drawn. */
internal enum class KeyShape {
    /** Gradient face, border and a darker lower edge, with a small shadow. */
    RAISED,
    /** One solid rounded face, no edge, no shadow. */
    FLAT,
    /** Translucent face, top-lit, with a bright rim and a faint drop line (iOS Liquid Glass-like). */
    GLASS,
}

/**
 * [LOCAL-ONLY] A keyboard skin: palette + key style. Layout never changes
 * with the skin. Picked in keyboard settings (pref [PREF_KEY] in
 * `openless_ime_ui`); [CLASSIC] is the original look and the default.
 * Ids stay "classic"/"flat"/"ios" so saved choices keep working.
 */
internal data class ImeSkin(
    val id: String,
    val labelZh: String,
    val labelEn: String,
    val shape: KeyShape,
    val keyElevationDp: Int,
    val keyRestZDp: Int,
    val keyPressZDp: Int,
    /** Gap between neighbouring keys, across and down (touches in it still go to the nearest key). */
    val keyGapHorizontalDp: Float,
    val keyGapVerticalDp: Float,
    /** Multiplies every key's corner radius (1 = the original radii). */
    val keyCornerScale: Float,
    val dark: ImePalette,
    val light: ImePalette,
) {
    fun palette(darkTheme: Boolean): ImePalette = if (darkTheme) dark else light

    companion object {
        const val PREF_KEY = "keyboard_skin"

        private val CLASSIC_DARK = ImePalette(
            panel = Color.rgb(48, 48, 48),
            key = Color.rgb(52, 52, 54),
            keyText = Color.rgb(245, 245, 245),
            divider = Color.rgb(68, 68, 68),
            accent = Color.rgb(153, 26, 40),
            accentText = Color.rgb(190, 45, 60),
            encode = Color.rgb(120, 190, 255),
            muted = Color.rgb(150, 150, 150),
        )
        private val CLASSIC_LIGHT = ImePalette(
            panel = Color.rgb(242, 242, 246),
            key = Color.rgb(255, 255, 255),
            keyText = Color.rgb(30, 30, 34),
            divider = Color.rgb(215, 215, 218),
            accent = Color.rgb(153, 26, 40),
            accentText = Color.rgb(153, 26, 40),
            encode = Color.rgb(20, 110, 220),
            muted = Color.rgb(140, 140, 145),
        )

        /** The original raised-keycap look with Cherry-red action keys. Unchanged. */
        val CLASSIC = ImeSkin(
            id = "classic", labelZh = "Cherry", labelEn = "Cherry",
            shape = KeyShape.RAISED, keyElevationDp = 5, keyRestZDp = 1, keyPressZDp = 3,
            keyGapHorizontalDp = 3f, keyGapVerticalDp = 4f, keyCornerScale = 1f,
            dark = CLASSIC_DARK, light = CLASSIC_LIGHT,
        )

        /**
         * Material 3 Expressive: tonal surfaces from a violet seed, no shadows,
         * generously rounded keys, and a saturated primary for action keys
         * (primary in light, primary-container in dark so white icons stay readable).
         */
        val FLAT = ImeSkin(
            id = "flat", labelZh = "现代", labelEn = "Modern",
            shape = KeyShape.FLAT, keyElevationDp = 0, keyRestZDp = 0, keyPressZDp = 0,
            keyGapHorizontalDp = 4f, keyGapVerticalDp = 7f, keyCornerScale = 2.4f,
            dark = ImePalette(
                panel = Color.rgb(29, 27, 32),          // surface container low
                key = Color.rgb(59, 56, 64),            // surface container highest
                keyText = Color.rgb(230, 224, 233),     // on surface
                divider = Color.rgb(73, 69, 79),        // outline variant
                accent = Color.rgb(98, 70, 170),        // primary container (vivid)
                accentText = Color.rgb(208, 188, 255),  // primary
                encode = Color.rgb(239, 184, 200),      // tertiary
                muted = Color.rgb(147, 143, 153),       // outline
            ),
            light = ImePalette(
                panel = Color.rgb(236, 230, 240),       // surface container
                key = Color.rgb(254, 247, 255),         // surface bright
                keyText = Color.rgb(29, 27, 32),
                divider = Color.rgb(202, 196, 208),
                accent = Color.rgb(103, 80, 164),       // primary
                accentText = Color.rgb(103, 80, 164),
                encode = Color.rgb(125, 82, 96),        // tertiary
                muted = Color.rgb(121, 116, 126),
            ),
        )

        /**
         * iOS Liquid Glass: translucent keys over a cool grey panel, lit from the
         * top with a bright rim, rounder corners and roomy gaps; system-blue return.
         * An IME window cannot blur what is behind it, so the glass is suggested by
         * translucency, the top highlight and the rim rather than real refraction.
         */
        val IOS = ImeSkin(
            id = "ios", labelZh = "iOS", labelEn = "iOS",
            shape = KeyShape.GLASS, keyElevationDp = 0, keyRestZDp = 0, keyPressZDp = 0,
            keyGapHorizontalDp = 6f, keyGapVerticalDp = 10f, keyCornerScale = 1.8f,
            dark = ImePalette(
                panel = Color.rgb(24, 24, 27),
                key = Color.argb(60, 255, 255, 255),    // ~75 grey over the panel
                keyText = Color.rgb(255, 255, 255),
                divider = Color.rgb(58, 58, 62),
                accent = Color.rgb(10, 132, 255),
                accentText = Color.rgb(64, 156, 255),
                encode = Color.rgb(64, 156, 255),
                muted = Color.rgb(152, 152, 158),
            ),
            light = ImePalette(
                panel = Color.rgb(213, 216, 223),
                key = Color.argb(215, 255, 255, 255),   // frosted white
                keyText = Color.rgb(20, 20, 22),
                divider = Color.rgb(190, 193, 200),
                accent = Color.rgb(0, 122, 255),
                accentText = Color.rgb(0, 122, 255),
                encode = Color.rgb(0, 122, 255),
                muted = Color.rgb(120, 122, 130),
            ),
        )

        val ALL = listOf(CLASSIC, FLAT, IOS)

        fun fromId(id: String?): ImeSkin = ALL.firstOrNull { it.id == id } ?: CLASSIC

        fun current(context: Context): ImeSkin =
            fromId(context.getSharedPreferences("openless_ime_ui", Context.MODE_PRIVATE).getString(PREF_KEY, null))

        fun save(context: Context, skin: ImeSkin) {
            context.getSharedPreferences("openless_ime_ui", Context.MODE_PRIVATE).edit().putString(PREF_KEY, skin.id).apply()
        }
    }
}
