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
    /** Solid face over a thin darker bottom line (iOS-like). */
    SOFT,
}

/**
 * [LOCAL-ONLY] A keyboard skin: palette + key style. Layout never changes
 * with the skin. Picked in keyboard settings (pref [PREF_KEY] in
 * `openless_ime_ui`); [CLASSIC] is the original look and the default.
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

        val CLASSIC = ImeSkin(
            id = "classic", labelZh = "经典 Cherry", labelEn = "Cherry Classic",
            shape = KeyShape.RAISED, keyElevationDp = 5, keyRestZDp = 1, keyPressZDp = 3,
            keyGapHorizontalDp = 3f, keyGapVerticalDp = 4f,
            dark = CLASSIC_DARK, light = CLASSIC_LIGHT,
        )

        val FLAT = ImeSkin(
            id = "flat", labelZh = "扁平", labelEn = "Flat",
            shape = KeyShape.FLAT, keyElevationDp = 0, keyRestZDp = 0, keyPressZDp = 0,
            keyGapHorizontalDp = 3f, keyGapVerticalDp = 4f,
            // Flat keys need a little more contrast against the panel than raised ones.
            dark = CLASSIC_DARK.copy(panel = Color.rgb(30, 30, 32), key = Color.rgb(58, 58, 62)),
            light = CLASSIC_LIGHT.copy(panel = Color.rgb(228, 229, 234)),
        )

        val IOS = ImeSkin(
            id = "ios", labelZh = "iOS 风格", labelEn = "iOS style",
            shape = KeyShape.SOFT, keyElevationDp = 0, keyRestZDp = 0, keyPressZDp = 0,
            // Smaller key faces with roomier gaps, like the iOS keyboard.
            keyGapHorizontalDp = 6f, keyGapVerticalDp = 10f,
            dark = ImePalette(
                panel = Color.rgb(38, 38, 40),
                key = Color.rgb(100, 100, 104),
                keyText = Color.rgb(255, 255, 255),
                divider = Color.rgb(60, 60, 64),
                // System blue action keys keep the existing white icons readable.
                accent = Color.rgb(10, 132, 255),
                accentText = Color.rgb(64, 156, 255),
                encode = Color.rgb(64, 156, 255),
                muted = Color.rgb(152, 152, 158),
            ),
            light = ImePalette(
                panel = Color.rgb(209, 211, 217),
                key = Color.rgb(255, 255, 255),
                keyText = Color.rgb(20, 20, 22),
                divider = Color.rgb(188, 190, 196),
                accent = Color.rgb(0, 122, 255),
                accentText = Color.rgb(0, 122, 255),
                encode = Color.rgb(0, 122, 255),
                muted = Color.rgb(128, 128, 134),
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
