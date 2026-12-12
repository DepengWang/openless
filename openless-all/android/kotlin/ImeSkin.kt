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
    /**
     * [LOCAL-ONLY] Optional fields of the Cherry family's design spec. Left null,
     * every place that reads one keeps the color it used before, so skins
     * without them look exactly as they did.
     */
    /** Ordinary keycap: gradient, edge and top highlight. */
    val keyFace: KeyFace? = null,
    /** Action keycap (backspace, return): same build in the accent colors. */
    val accentFace: KeyFace? = null,
    /** Secondary characters on a key (swipe-up symbols, the inactive half of 拼音/EN). */
    val hint: Int? = null,
    /** Text and icons drawn straight on the panel (candidates, mode toggle, logo); null = [keyText]. */
    val panelText: Int? = null,
    /** The mode toggle capsule's track and its selected segment. */
    val toolbarTrack: Int? = null,
    val toolbarSelected: Int? = null,
    /** Flat raised surfaces off the key grid: the stroke code/candidate card, popups, editor cards. */
    val surface: Int? = null,
    /** Function keys (shift, 123, language, symbol, side rails, voice footer); null = ordinary key. */
    val functionKey: Int? = null,
    val functionFace: KeyFace? = null,
    /** Overrides [ImeSkin.keyDepthDp] for this palette (RAISED only). */
    val keyDepthDp: Int? = null,
    /** Letter-keyboard type sizes; null keeps the shared defaults. */
    val latinType: LatinType? = null,
    /** Idle microphone capsule; null = derived from the panel. */
    val micPill: Int? = null,
    /** Voice panel footer keys (@ / Return / backspace); null = [functionKey] or the key color. */
    val footerKey: Int? = null,
    /** Clipboard history entries; null = the key color. */
    val listItem: Int? = null,
    /** Classic Cherry 2.0 dark detail pass; null leaves every panel as it was. */
    val polish: CherryPolish? = null,
    /** Text/icons on action keys (backspace, Return); null = white. */
    val actionText: Int? = null,
    /** OpenLess wordmark tint; null = untinted white on a dark panel, near-black on a light one. */
    val logoTint: Int? = null,
    /** Status dot "ready" green; null = the shared default. Other status colors keep their meaning and color. */
    val statusReady: Int? = null,
    /**
     * Neutral icon/text colors in key views and the voice button (stroke glyphs,
     * shift arrow, key preview bubble, mic); null keeps their built-in greys.
     * [iconOnKey] is the main color, [iconMuted] the secondary one.
     */
    val iconOnKey: Int? = null,
    val iconMuted: Int? = null,
    /** Action keys' face (backspace, Return, clear, 123 on the stroke panel); null = [accent]. */
    val actionKey: Int? = null,
    /** Stroke panel's left punctuation rail; null = the skin's existing choice. */
    val railKey: Int? = null,
    /** Line under each key (SHADOWED shape); null = a faint built-in shadow. */
    val keyShadow: Int? = null,
) {
    /** True when the panel itself is dark (text drawn on it must be light), whatever the system theme. */
    val darkPanel: Boolean
        get() = 0.299f * Color.red(panel) + 0.587f * Color.green(panel) + 0.114f * Color.blue(panel) < 128f

    /** True when ordinary keys are dark (their own text must be light), judged over the panel. */
    val darkKeys: Boolean
        get() {
            val a = Color.alpha(key) / 255f
            fun ch(k: Int, p: Int) = k * a + p * (1 - a)
            val lum = 0.299f * ch(Color.red(key), Color.red(panel)) +
                0.587f * ch(Color.green(key), Color.green(panel)) +
                0.114f * ch(Color.blue(key), Color.blue(panel))
            return lum < 128f
        }
}

/**
 * [LOCAL-ONLY] One raised keycap's colors: a [top]-to-[bottom] face over an
 * [edge] that shows as the lower step (and, blended with [bottom], as a
 * low-contrast rim); [highlight] is how far the 1dp top line is lifted toward white.
 */
internal data class KeyFace(val top: Int, val bottom: Int, val edge: Int, val highlight: Float)

/** Hex color "#RRGGBB" from the design spec. */
private fun hex(value: String): Int = Color.parseColor(value)

/** The flat color standing in for a [KeyFace] where only one color fits (pills, cards). */
private fun mid(face: KeyFace): Int = Color.rgb(
    (Color.red(face.top) + Color.red(face.bottom)) / 2,
    (Color.green(face.top) + Color.green(face.bottom)) / 2,
    (Color.blue(face.top) + Color.blue(face.bottom)) / 2,
)

/** Builds a Cherry-family dark palette from the spec's table. */
private fun cherryPalette(
    panel: String, keyTop: String, keyBottom: String, edge: String,
    accentTop: String, accentBottom: String, text: String, hint: String, toolbarSelected: String,
    toolbarTrack: String, surface: String, divider: String, accentText: String, encode: String,
    muted: String, panelText: String = text, highlight: Float,
): ImePalette {
    val keyFace = KeyFace(hex(keyTop), hex(keyBottom), hex(edge), highlight)
    val accentFace = KeyFace(hex(accentTop), hex(accentBottom), hex(edge), 0.10f)
    return ImePalette(
        panel = hex(panel), key = mid(keyFace), keyText = hex(text), divider = hex(divider),
        accent = mid(accentFace), accentText = hex(accentText), encode = hex(encode), muted = hex(muted),
        keyFace = keyFace, accentFace = accentFace, hint = hex(hint), panelText = hex(panelText),
        toolbarTrack = hex(toolbarTrack), toolbarSelected = hex(toolbarSelected), surface = hex(surface),
    )
}

/**
 * [LOCAL-ONLY] Letter keyboard sizes (sp) for one palette: the letters (English
 * and pinyin alike) and the two lines of the 拼音/EN key, the current mode
 * large and bold, the other small.
 */
internal data class LatinType(
    val letterSp: Float,
    val toggleActiveSp: Float,
    val toggleInactiveSp: Float,
    /** The current mode's line on the 拼音/EN key; null = [ImePalette.accentText]. */
    val toggleActiveColor: Int? = null,
)

/**
 * [LOCAL-ONLY] Classic Cherry 2.0 dark detail pass (DEV_SYNC 2026-12-11
 * 「暗色美化合并交付」). Present = also: Space/Sym in the regular weight, a
 * small chevron for "more candidates", stroke digits 0–9 all in the hint
 * weight and color, one size for the stroke number page's function labels,
 * and a lighter page indicator on its symbol pages.
 */
internal data class CherryPolish(
    /** Shift on for one letter; Caps Lock keeps the accent. */
    val shiftOnce: Int,
    /** Stroke panel's left punctuation rail, a step below the input keys. */
    val punctuationRail: Int,
    /** Clipboard entry "⋮" icon at rest; brightens to the key text when pressed. */
    val clipMenuIcon: Int,
    /** Backing of the selected clipboard filter icon (history / favorites). */
    val sideSelected: Int,
    /** Idle mic capsule outline (1dp, drawn inside) and icon; only with no swipe preview showing. */
    val micStroke: Int? = null,
    val micIcon: Int? = null,
    /**
     * Keycaps sink while held: the face drops into its own edge (depth to 0),
     * the label moves down with it, the face lightens by [pressLighten]; the
     * release fades back over [releaseMs]. Replaces the old scale/dim press.
     */
    val pressLighten: Float = 0.10f,
    val releaseMs: Long = 50L,
    /** Main-character size step for symbol keys (sp below the letters), with optical centring. */
    val symbolShrinkSp: Float = 4f,
    /** F/J homing bar: highlight line over a shadow line, on the QWERTY letter layer. */
    val homingLight: Int? = null,
    val homingShadow: Int? = null,
)

/** Font sizes (sp) the Cherry family sets; null keeps a key's own size. */
internal data class KeyType(val functionSp: Float, val spaceSp: Float)

/** How a key face is drawn. */
internal enum class KeyShape {
    /** Gradient face, border and a darker lower edge, with a small shadow. */
    RAISED,
    /** One solid rounded face, no edge, no shadow. */
    FLAT,
    /** One solid face over a 1dp shadow line, no rim, no gradient (iOS). */
    SHADOWED,
}

/**
 * [LOCAL-ONLY] A keyboard skin: palette + key style. Layout never changes
 * with the skin. Picked in keyboard settings (pref [PREF_KEY] in
 * `openless_ime_ui`); [CLASSIC] is the default. Ids stay "classic"/"flat"/"ios"
 * so saved choices keep working (a saved "graphite" or "retro", both since
 * removed, falls back to [CLASSIC]).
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
    /**
     * Corner radius of an ordinary keycap, in dp. Other rounded parts (rails,
     * pills, cards) keep their proportion to it: a part designed at r dp gets
     * r * keyCornerRadiusDp / [BASE_KEY_CORNER_DP].
     */
    val keyCornerRadiusDp: Float,
    val dark: ImePalette,
    val light: ImePalette,
    /** [LOCAL-ONLY] RAISED only: height of the keycap's lower step, in dp (the original look: 3). */
    val keyDepthDp: Int = 3,
    /** Bottom-row function key sizes (123 / Sym / Space); null keeps the original sizes. */
    val keyType: KeyType? = null,
    /**
     * [LOCAL-ONLY] True: the stroke panel's keys use [keyGapHorizontalDp] /
     * [keyGapVerticalDp] like the letter keyboard; false: its compact ~2dp gaps.
     */
    val strokeGapsFollowSkin: Boolean = false,
) {
    fun palette(darkTheme: Boolean): ImePalette = if (darkTheme) dark else light

    /** Multiplier for a rounded part designed against the [BASE_KEY_CORNER_DP] keycap. */
    val keyCornerScale: Float get() = keyCornerRadiusDp / BASE_KEY_CORNER_DP

    companion object {
        const val PREF_KEY = "keyboard_skin"

        /** The keycap radius every layout is drawn against (roundedButton(..., dp(5))). */
        const val BASE_KEY_CORNER_DP = 5f

        /** The original Cherry light palette (white keys), now the light placeholder for every Cherry skin. */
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

        /** [LOCAL-ONLY] Geometry and type every Cherry skin shares; only the palettes differ. */
        private fun cherry(id: String, labelZh: String, labelEn: String, dark: ImePalette, light: ImePalette = CLASSIC_LIGHT) = ImeSkin(
            id = id, labelZh = labelZh, labelEn = labelEn,
            shape = KeyShape.RAISED, keyElevationDp = 1, keyRestZDp = 0, keyPressZDp = 0,
            keyGapHorizontalDp = 3f, keyGapVerticalDp = 5f, keyCornerRadiusDp = 6f, strokeGapsFollowSkin = true,
            dark = dark,
            // Default light palette until one is designed: the original Cherry white keys.
            light = light,
            keyDepthDp = 2,
            keyType = KeyType(functionSp = 15f, spaceSp = 14f),
        )

        /**
         * Classic Cherry's light theme (Codex review 2026-12-10): a light warm
         * base, near-white input keys, light grey function keys and Cherry-red
         * action keys (backspace, Return and the stroke panels' right column). Keys keep a hairline rim and a 1dp edge, no heavy
         * dark step. Text colors keep 4.5:1 or better on their surfaces.
         */
        private val CHERRY_LIGHT_PALETTE = run {
            val keyFace = KeyFace(hex("#FFFCF8"), hex("#F8F4EF"), hex("#D6CFC6"), 0f)
            val functionFace = KeyFace(hex("#E8E3DD"), hex("#E0DAD3"), hex("#CBC3B9"), 0f)
            // Action keys a step lighter than the review's first red (#942D43), white text ~5.9:1.
            val accentFace = KeyFace(hex("#AD3B53"), hex("#A0354C"), hex("#83293D"), 0.06f)
            ImePalette(
                panel = hex("#F3F0EB"), key = mid(keyFace), keyText = hex("#252323"), divider = hex("#DDD6CD"),
                accent = mid(accentFace), accentText = hex("#942D43"), encode = hex("#2D68A8"), muted = hex("#6B6560"),
                keyFace = keyFace, accentFace = accentFace, hint = hex("#625B57"), panelText = hex("#252323"),
                toolbarTrack = hex("#E8E3DD"), toolbarSelected = hex("#FFFCF8"), surface = hex("#FFFCF8"),
                functionKey = mid(functionFace), functionFace = functionFace, keyDepthDp = 1,
                latinType = LatinType(letterSp = KeyFont.LETTER_TEXT_SIZE_SP + 2f, toggleActiveSp = 14f, toggleInactiveSp = 10f),
            )
        }

        /**
         * Classic Cherry 2.0 dark (Codex palette, 2026-12-11): a deeper base,
         * brighter caps over a near-black edge, a brighter berry for red text
         * on dark surfaces, brighter long-press hints, and the mic / voice
         * footer / clipboard entries on their own greys.
         */
        private val CLASSIC_DARK_PALETTE = cherryPalette(
            panel = "#242424", keyTop = "#444444", keyBottom = "#343434", edge = "#151515",
            // Hints (swipe symbols, stroke digits) fainter than #B2B2B2 (user, 2026-12-11).
            accentTop = "#A02C38", accentBottom = "#84232D", text = "#F0EFED", hint = "#9A9A9A",
            toolbarSelected = "#363636", toolbarTrack = "#191919", surface = "#303030",
            // accentText #E77D85 (review decision 2026-12-11): ~5.7:1 on the base, also the 拼音/EN current line.
            divider = "#3A3A3A", accentText = "#E77D85", encode = "#8CB8D8", muted = "#969696",
            highlight = 0.08f,
        ).copy(
            // Voice idle capsule: the settled grey, no outline (user, 2026-12-11).
            micPill = hex("#414141"),
            // Function keys (Shift, 123/ABC, 拼音/EN, Sym/符, 全角, page switches) one step darker.
            functionFace = KeyFace(hex("#383838"), hex("#2E2E2E"), hex("#151515"), 0.08f),
            functionKey = mid(KeyFace(hex("#383838"), hex("#2E2E2E"), hex("#151515"), 0.08f)),
            polish = CherryPolish(
                shiftOnce = hex("#6B6B6B"),
                punctuationRail = hex("#3A3A3A"),
                clipMenuIcon = hex("#A8A8A8"),
                sideSelected = hex("#363636"),
                homingLight = hex("#717171"),
                homingShadow = hex("#252525"),
            ),
            footerKey = hex("#333333"),
            listItem = hex("#303030"),
            // Letters 26sp like the light theme; the 拼音/EN key sizes its lines apart,
            // current mode in accentText.
            latinType = LatinType(
                letterSp = KeyFont.LETTER_TEXT_SIZE_SP + 2f, toggleActiveSp = 14f, toggleInactiveSp = 10f,
            ),
        )

        /** Classic Cherry: dark grey caps, Cherry-red action keys. Replaces the original Cherry (same id). */
        val CLASSIC = cherry(
            "classic", "经典 Cherry", "Classic Cherry",
            CLASSIC_DARK_PALETTE,
            light = CHERRY_LIGHT_PALETTE,
        )

        /**
         * [LOCAL-ONLY] 暮紫 Twilight Purple: one skin, two palettes, picked by the
         * system light/dark mode. Flat solid keys (no depth, shadow or gradient),
         * three key tiers (key / function / action), 9dp corners. Every color is
         * written once here, straight from the design table (2026-12-12).
         */
        private fun twilight(
            panel: String, key: String, modifier: String, action: String, accent: String,
            primaryText: String, secondaryText: String, actionText: String, toolbar: String,
            toolbarSelected: String, microphone: String, composing: String, clipboardItem: String,
            statusGreen: String,
        ) = ImePalette(
            panel = hex(panel), key = hex(key), keyText = hex(primaryText),
            // No divider/surface in the table: reuse modifier and key rather than invent colors.
            divider = hex(modifier), accent = hex(action), accentText = hex(accent),
            encode = hex(composing), muted = hex(secondaryText),
            hint = hex(secondaryText), panelText = hex(primaryText),
            toolbarTrack = hex(toolbar), toolbarSelected = hex(toolbarSelected), surface = hex(key),
            functionKey = hex(modifier), footerKey = hex(modifier),
            micPill = hex(microphone), listItem = hex(clipboardItem),
            actionText = hex(actionText), logoTint = hex(primaryText), statusReady = hex(statusGreen),
            iconOnKey = hex(primaryText), iconMuted = hex(secondaryText),
        )

        private val TWILIGHT_LIGHT = twilight(
            panel = "#E9E5EF", key = "#F6F3FA", modifier = "#DDD6E7", action = "#AA94CF",
            accent = "#65458E", primaryText = "#332D3C", secondaryText = "#716A7A", actionText = "#302041",
            toolbar = "#DDD7E6", toolbarSelected = "#C9BADF", microphone = "#CFC0E5", composing = "#7C6797",
            clipboardItem = "#F4F0F8", statusGreen = "#41966B",
        )

        private val TWILIGHT_DARK = twilight(
            panel = "#1B1A20", key = "#37343E", modifier = "#2D2B34", action = "#514078",
            accent = "#D2BDF5", primaryText = "#EFECF4", secondaryText = "#A39CAA", actionText = "#FFFFFF",
            toolbar = "#151419", toolbarSelected = "#423A50", microphone = "#3A3348", composing = "#B1A1C7",
            clipboardItem = "#37343E", statusGreen = "#78C99A",
        )

        /** Replaces "Modern" under the same id, so a saved choice keeps working. */
        val FLAT = ImeSkin(
            id = "flat", labelZh = "暮紫", labelEn = "Twilight Purple",
            shape = KeyShape.FLAT, keyElevationDp = 0, keyRestZDp = 0, keyPressZDp = 0,
            keyGapHorizontalDp = 4f, keyGapVerticalDp = 7f, keyCornerRadiusDp = 9f, strokeGapsFollowSkin = true,
            dark = TWILIGHT_DARK,
            light = TWILIGHT_LIGHT,
        )

        /**
         * iOS (2026-12-12, close to the real iOS keyboard): two greys, light
         * ordinary keys and darker function keys (backspace and Return included),
         * solid faces over a 1dp shadow line, 5dp corners. System blue only marks
         * the current 拼音/EN half, the selected clipboard filter and the code.
         */
        val IOS = ImeSkin(
            id = "ios", labelZh = "iOS", labelEn = "iOS",
            shape = KeyShape.SHADOWED, keyElevationDp = 0, keyRestZDp = 0, keyPressZDp = 0,
            keyGapHorizontalDp = 6f, keyGapVerticalDp = 10f, keyCornerRadiusDp = 5f,
            strokeGapsFollowSkin = true,
            dark = ios(
                panel = "#2C2C2E", key = "#6B6B6E", function = "#47474A", text = "#FFFFFF",
                hint = "#A0A0A5", accent = "#0A84FF", track = "#1C1C1E", selected = "#636366",
                list = "#3A3A3C", divider = "#3A3A3C", shadow = "#1A1A1C",
            ),
            light = ios(
                panel = "#D1D3D9", key = "#FFFFFF", function = "#ACB1BA", text = "#000000",
                hint = "#8E8E93", accent = "#007AFF", track = "#C4C7CE", selected = "#FFFFFF",
                list = "#FFFFFF", divider = "#BEC1C8", shadow = "#898A8D",
            ),
        )

        private fun ios(
            panel: String, key: String, function: String, text: String, hint: String, accent: String,
            track: String, selected: String, list: String, divider: String, shadow: String,
        ) = ImePalette(
            panel = hex(panel), key = hex(key), keyText = hex(text), divider = hex(divider),
            accent = hex(accent), accentText = hex(accent), encode = hex(accent), muted = hex(hint),
            hint = hex(hint), panelText = hex(text), toolbarTrack = hex(track), toolbarSelected = hex(selected),
            surface = hex(key), functionKey = hex(function), footerKey = hex(function), listItem = hex(list),
            actionText = hex(text), logoTint = hex(text), iconOnKey = hex(text), iconMuted = hex(hint),
            actionKey = hex(function), railKey = hex(function), keyShadow = hex(shadow),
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

/**
 * [LOCAL-ONLY] Every color a panel or key view draws with, resolved once from
 * the skin's [palette] for one theme. A palette leaves most roles optional;
 * the fallback for each role lives here and only here, so panels never write
 * `palette.x ?: …` themselves. Fallbacks reproduce the colors each place used
 * before, so a skin that leaves a role unset looks exactly as it did.
 *
 * [darkTheme] is the app/system theme (some built-in fallbacks follow it);
 * [ImePalette.darkPanel] decides colors drawn on the panel itself.
 */
internal class ImeColors(val palette: ImePalette, val darkTheme: Boolean) {
    private val darkPanel = palette.darkPanel

    /** Picks `dark` or `light` for colors drawn on the panel. */
    fun tone(dark: Int, light: Int): Int = if (darkPanel) dark else light

    /** Secondary characters on keys (swipe-up symbols, the inactive half of 拼音/EN). */
    val hint: Int = palette.hint ?: tone(Color.rgb(150, 150, 150), Color.rgb(140, 140, 145))
    /** Text and icons drawn on the panel itself, not on a key. */
    val panelText: Int = palette.panelText ?: palette.keyText
    /** Flat surfaces off the key grid; each caller names its own built-in pair. */
    fun surface(dark: Int, light: Int): Int = palette.surface ?: tone(dark, light)
    /** Function keys (shift, 123, language, symbol). */
    val functionKey: Int = palette.functionKey ?: palette.key
    /** Action keys (backspace, Return, clear, 123 on the stroke panel) and the text on them. */
    val actionKey: Int = palette.actionKey ?: palette.accent
    val actionText: Int = palette.actionText ?: Color.WHITE
    /** Stroke panel's left punctuation rail. */
    val rail: Int = palette.railKey ?: palette.polish?.punctuationRail
        ?: if (palette.keyFace != null) functionKey else tone(Color.rgb(45, 45, 45), Color.rgb(230, 230, 234))
    /** Voice panel footer keys (@ / Return / backspace). */
    val footerKey: Int = palette.footerKey ?: palette.functionKey
        ?: if (palette.keyFace != null) palette.key else tone(Color.rgb(60, 60, 60), Color.rgb(225, 225, 228))
    /** Clipboard history entries. */
    val listItem: Int = palette.listItem ?: palette.key
    /** Mode toggle capsule: track, selected segment, icons/labels. */
    val toolbarTrack: Int = palette.toolbarTrack ?: if (darkTheme) Color.rgb(28, 28, 28) else Color.rgb(222, 222, 226)
    val toolbarSelected: Int = palette.toolbarSelected ?: palette.key
    val toolbarIcon: Int = palette.panelText ?: if (darkTheme) Color.rgb(240, 240, 240) else Color.rgb(50, 50, 54)
    /** Key preview bubble: body and outline. */
    val bubbleFill: Int = if (palette.iconOnKey != null) palette.key else if (darkTheme) Color.rgb(96, 96, 100) else Color.rgb(246, 246, 249)
    val bubbleBorder: Int = palette.iconOnKey?.let { palette.functionKey ?: palette.divider }
        ?: if (darkTheme) Color.rgb(128, 128, 133) else Color.rgb(210, 210, 215)
    /** Idle microphone capsule, its icon, and the waveform bars. */
    val micPill: Int = palette.micPill ?: palette.panel.let { p ->
        val d = if (darkTheme) 12 else -17
        Color.rgb((Color.red(p) + d).coerceIn(0, 255), (Color.green(p) + d).coerceIn(0, 255), (Color.blue(p) + d).coerceIn(0, 255))
    }
    val micIcon: Int = palette.polish?.micIcon ?: palette.iconOnKey ?: if (darkTheme) Color.WHITE else Color.rgb(60, 60, 64)
    val waveform: Int = palette.iconOnKey ?: if (darkTheme) Color.rgb(222, 222, 222) else Color.rgb(70, 70, 74)
    /** Line under each key (SHADOWED shape). */
    val keyShadow: Int = palette.keyShadow ?: if (darkTheme) Color.argb(90, 0, 0, 0) else Color.argb(38, 0, 0, 0)
    /** OpenLess wordmark tint; null = the untinted (white) asset. */
    val logoTint: Int? = palette.logoTint ?: if (!darkPanel) Color.rgb(30, 30, 34) else null
    /** Voice status hint text when no gesture is armed. */
    val voiceHint: Int = palette.hint ?: Color.argb((0.8f * 255).toInt(), 0xB0, 0xB0, 0xB0)
    /** Status dot "ready"; [default] is the shared green. */
    fun statusReady(default: Int): Int = palette.statusReady ?: default
}
