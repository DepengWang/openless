package com.openless.app

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.TextView
import kotlin.math.roundToInt

/*
 * [LOCAL-ONLY] Key appearance, split out of OpenLessImeService.kt: keycap
 * drawables for every KeyShape, the action-key styling, press feedback and
 * the encode strip background. Extension functions on the service, so call
 * sites (`roundedButton(...)`, `service.roundedButton(...)`) are unchanged;
 * colors come from the service's palette / ImeColors.
 */
/**
 * One styling for every action key (backspace, Return, clear, panel switches):
 * the accent face with white text, set together so no red key gets dark text.
 */
internal fun OpenLessImeService.styleActionKey(view: TextView, radius: Int = dp(5)) {
    view.background = roundedButton(actionKeyColor, radius)
    view.setTextColor(actionTextColor)
}

/**
 * Purely visual 0.98x press-scale via StateListAnimator, which reacts to
 * the view's own pressed drawable-state — it doesn't add or replace any
 * click/touch listener, so a key's existing action/repeat wiring is
 * untouched.
 */
/** [LOCAL-ONLY] Classic Cherry 2.0 dark: keycaps sink while held (see [CherryPolish]). */
internal val OpenLessImeService.polishPress: Boolean get() = palette.polish != null && skin.shape == KeyShape.RAISED

/**
 * [LOCAL-ONLY] Moves a key's content (label, icon, hint) down with its
 * sinking face while the view is pressed, and back over the release time.
 * Only the view's scroll changes: no transform or layout on the touch
 * host, and the background (the keycap) stays put. Driven by the view's
 * own pressed state, so no extra touch listener.
 */
internal fun OpenLessImeService.attachPolishPress(view: View) {
    val polish = palette.polish ?: return
    val travel = -dp(palette.keyDepthDp ?: skin.keyDepthDp)
    view.stateListAnimator = android.animation.StateListAnimator().apply {
        addState(intArrayOf(android.R.attr.state_pressed), android.animation.ObjectAnimator.ofInt(view, "scrollY", travel).setDuration(0))
        addState(intArrayOf(), android.animation.ObjectAnimator.ofInt(view, "scrollY", 0).setDuration(polish.releaseMs))
    }
}

internal fun OpenLessImeService.attachPressScale(view: View) {
    if (polishPress) {
        attachPolishPress(view)
        return
    }
    val down = android.animation.ObjectAnimator.ofPropertyValuesHolder(
        view,
        android.animation.PropertyValuesHolder.ofFloat(View.SCALE_X, 0.98f),
        android.animation.PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.98f),
    ).setDuration(100)
    val up = android.animation.ObjectAnimator.ofPropertyValuesHolder(
        view,
        android.animation.PropertyValuesHolder.ofFloat(View.SCALE_X, 1f),
        android.animation.PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f),
    ).setDuration(100)
    view.stateListAnimator = android.animation.StateListAnimator().apply {
        addState(intArrayOf(android.R.attr.state_pressed), down)
        addState(intArrayOf(), up)
    }
}

internal fun OpenLessImeService.roundedButton(color: Int, baseRadius: Int): android.graphics.drawable.Drawable {
    val radius = (baseRadius * skin.keyCornerScale).toInt()
    when (skin.shape) {
        KeyShape.FLAT -> return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius.toFloat()
            setColor(color)
        }
        KeyShape.SHADOWED -> {
            // iOS key: a solid face over a 1dp shadow line; a held key goes a step darker.
            fun layers(faceColor: Int): android.graphics.drawable.Drawable {
                val drop = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = radius.toFloat()
                    setColor(imeColors.keyShadow)
                }
                val face = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = radius.toFloat()
                    setColor(faceColor)
                }
                return android.graphics.drawable.LayerDrawable(arrayOf(drop, face)).apply {
                    setLayerInset(0, 0, dp(1), 0, 0)
                    setLayerInset(1, 0, 0, 0, dp(1))
                }
            }
            return android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), layers(mixColor(color, if (isDarkTheme) Color.WHITE else Color.BLACK, 0.12f)))
                addState(intArrayOf(), layers(color))
            }
        }
        KeyShape.RAISED -> Unit
    }
    return raisedKeycap(color, radius)
}

/**
 * [LOCAL-ONLY] The raised keycap every RAISED (Cherry family) key shares,
 * ordinary and action keys alike, built from four flat layers (no images,
 * no shadows to compute): the edge color filling the key and showing as
 * the lower step ([ImeSkin.keyDepthDp]); a hairline rim of edge blended
 * into the face's bottom color (low contrast, no black outline); a 1dp
 * lighter line along the top; and the face, top-to-bottom gradient.
 * Colors come from the palette's [KeyFace] when [color] is its key or
 * accent color, otherwise they are derived from [color] alone.
 */
private fun OpenLessImeService.raisedKeycap(color: Int, radius: Int): android.graphics.drawable.Drawable {
    val p = palette
    val face = when (color) {
        p.key -> p.keyFace
        p.accent -> p.accentFace
        p.functionKey -> p.functionFace
        else -> null
    } ?: KeyFace(
        top = mixColor(color, Color.WHITE, 0.09f),
        bottom = mixColor(color, Color.BLACK, 0.18f),
        edge = mixColor(color, Color.BLACK, 0.72f),
        highlight = 0.08f,
    )
    val depth = dp(p.keyDepthDp ?: skin.keyDepthDp)
    // A held key shows a face a step darker (clear press feedback, no animation needed).
    // [LOCAL-ONLY] Polish: instead the cap sinks into its edge and lightens; release fades back.
    val polish = palette.polish
    val pressed = if (polish != null) face.copy(
        top = mixColor(face.top, Color.WHITE, polish.pressLighten),
        bottom = mixColor(face.bottom, Color.WHITE, polish.pressLighten),
    ) else face.copy(
        top = mixColor(face.top, Color.BLACK, 0.10f),
        bottom = mixColor(face.bottom, Color.BLACK, 0.10f),
        highlight = 0f,
    )
    return android.graphics.drawable.StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), keycapLayers(pressed, radius, depth, sunk = polish != null))
        addState(intArrayOf(), keycapLayers(face, radius, depth))
        if (polish != null) setExitFadeDuration(polish.releaseMs.toInt())
    }
}

/**
 * @param sunk [LOCAL-ONLY] Held state of a polish keycap: the whole cap sits
 *   [depth] lower with no depth below it (its top edge drops, the bottom
 *   stays), so the face lands where its edge was.
 */
private fun OpenLessImeService.keycapLayers(face: KeyFace, radius: Int, depth: Int, sunk: Boolean = false): android.graphics.drawable.Drawable {
    val rim = (resources.displayMetrics.density * 0.75f).roundToInt().coerceAtLeast(1)
    val inner = (radius - rim).coerceAtLeast(0).toFloat()
    fun layer(fill: Int, corner: Float) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = corner
        setColor(fill)
    }
    val faceLayer = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = inner
        orientation = GradientDrawable.Orientation.TOP_BOTTOM
        colors = intArrayOf(face.top, face.bottom)
    }
    return android.graphics.drawable.LayerDrawable(arrayOf(
        layer(face.edge, radius.toFloat()),
        layer(mixColor(face.bottom, face.edge, 0.5f), radius.toFloat()),
        layer(mixColor(face.top, Color.WHITE, face.highlight), inner),
        faceLayer,
    )).apply {
        if (sunk) {
            setLayerInset(0, 0, depth, 0, 0)
            setLayerInset(1, 0, depth, 0, 0)
            setLayerInset(2, rim, depth + rim, rim, rim)
            setLayerInset(3, rim, depth + rim + dp(1), rim, rim)
        } else {
            setLayerInset(1, 0, 0, 0, depth)
            setLayerInset(2, rim, rim, rim, depth)
            setLayerInset(3, rim, rim + dp(1), rim, depth)
        }
    }
}

// Flat (no keycap relief) background for the encode+candidate strip: a
// rounded rect a touch lighter than the panel, plus a hairline divider
// baked in at the fixed 24dp encode/candidate boundary. Since `top`'s
// height is always exactly dp(60), this offset never drifts.
internal fun OpenLessImeService.buildEncodeAreaBackground(): android.graphics.drawable.Drawable {
    val panel = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(6).toFloat()
        setColor(surfaceColor(Color.rgb(58, 58, 58), Color.rgb(228, 228, 232)))
    }
    val divider = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(if (palette.surface != null) palette.divider else tone(Color.rgb(82, 82, 82), Color.rgb(205, 205, 210)))
    }
    val dividerBottomInset = (dp(60) - dp(24) - dp(1)).coerceAtLeast(0)
    return android.graphics.drawable.LayerDrawable(arrayOf(panel, divider)).apply {
        setLayerInset(1, dp(8), dp(24), dp(8), dividerBottomInset)
    }
}

internal fun OpenLessImeService.mixColor(first: Int, second: Int, amount: Float): Int {
    val ratio = amount.coerceIn(0f, 1f)
    return Color.rgb(
        (Color.red(first) + (Color.red(second) - Color.red(first)) * ratio).toInt(),
        (Color.green(first) + (Color.green(second) - Color.green(first)) * ratio).toInt(),
        (Color.blue(first) + (Color.blue(second) - Color.blue(first)) * ratio).toInt(),
    )
}

// ---- Theme and colors (moved from OpenLessImeService.kt) ----

// Single source of truth for the encode row's blue text, reused as-is
// (not a new similar blue) for the selected/first candidate. A property,
// not a val, since it must track the live system theme, not whatever it
// resolved to when the service was first created.
internal val OpenLessImeService.strokeEncodeAccentColor: Int
    get() = palette.encode

/** [LOCAL-ONLY] The keyboard skin picked in keyboard settings; re-read on every panel build. */
internal val OpenLessImeService.skin: ImeSkin
    get() = ImeSkin.current(this)

/** The current skin's colors for the current theme. */
internal val OpenLessImeService.palette: ImePalette
    get() = skin.palette(isDarkTheme)

/** [LOCAL-ONLY] [palette] with every optional role resolved (see [ImeColors]). */
internal val OpenLessImeService.imeColors: ImeColors
    get() = ImeColors(palette, isDarkTheme)

/**
 * True when the keyboard should render its dark palette — follows the
 * OpenLess app's OWN Settings > Appearance choice (mirrored into
 * `openless_ime_ui`'s "theme_mode" by OpenLessApplication's WebView
 * poll), not the raw OS dark-mode setting. Falls back to the OS setting
 * only if the app's WebView has never resolved a theme yet (fresh
 * install before Settings was opened once) — the app's own default
 * preference is itself "system", so this fallback agrees with it.
 * Re-read on every call, never cached, so a change is picked up on the
 * next panel rebuild.
 */
internal val OpenLessImeService.isDarkTheme: Boolean
    get() {
        val mirrored = getSharedPreferences("openless_ime_ui", android.content.Context.MODE_PRIVATE).getString("theme_mode", null)
        return when (mirrored) {
            "light" -> false
            "dark" -> true
            else -> (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) != android.content.res.Configuration.UI_MODE_NIGHT_NO
        }
    }

/**
 * [LOCAL-ONLY] True when the skin's panel is dark. Same as [isDarkTheme]
 * for every skin except a dark-panel palette used in the light theme
 * (Classic Cherry's retro trial), where text on the panel must stay light.
 */
internal val OpenLessImeService.darkPanel: Boolean
    get() = palette.darkPanel

/** Picks `dark` or `light` for colors drawn on the panel — the one place every themed color in this file goes through. */
internal fun OpenLessImeService.tone(dark: Int, light: Int): Int = if (darkPanel) dark else light

/**
 * [LOCAL-ONLY] Like [tone], but for colors drawn ON a key: follows how dark
 * the skin's keys are, not the theme (Cherry Retro has light keys on a
 * dark panel). Same answer as [tone] for every skin with dark keys in dark theme.
 */
internal val OpenLessImeService.darkKeys: Boolean
    get() = palette.darkKeys

internal fun OpenLessImeService.keyTone(dark: Int, light: Int): Int = if (darkKeys) dark else light

/** Secondary characters on keys (swipe-up symbols, the inactive half of 拼音/EN). */
internal val OpenLessImeService.hintColor: Int
    get() = imeColors.hint

/** Text and icons drawn on the panel itself, not on a key. */
internal val OpenLessImeService.panelTextColor: Int
    get() = imeColors.panelText

/** Flat surfaces off the key grid (popups, the stroke code card, round editor buttons). */
internal fun OpenLessImeService.surfaceColor(dark: Int, light: Int): Int = imeColors.surface(dark, light)

/** [LOCAL-ONLY] Function keys (shift, 123, language, symbol, side rails); the ordinary key color unless the palette sets one. */
internal val OpenLessImeService.functionKeyColor: Int
    get() = imeColors.functionKey

/** [LOCAL-ONLY] Action keys' face: the accent unless the palette sets its own. */
internal val OpenLessImeService.actionKeyColor: Int
    get() = imeColors.actionKey

/** [LOCAL-ONLY] Text/icons on the accent (action) face; white unless the palette sets it. */
internal val OpenLessImeService.actionTextColor: Int
    get() = imeColors.actionText

/** Hairline between parts of one key surface (the stroke punctuation rail). */
internal fun OpenLessImeService.keySeparatorColor(dark: Int, light: Int): Int =
    palette.keyFace?.let { mixColor(it.bottom, it.edge, 0.5f) } ?: tone(dark, light)

internal fun OpenLessImeService.buildDivider(): View = View(this).apply { setBackgroundColor(palette.divider) }

internal fun OpenLessImeService.flatCircleButton(icon: String, sizeDp: Int, description: String, action: () -> Unit): TextView {
    return TextView(this).apply {
        text = icon
        textSize = sizeDp * 0.45f
        gravity = android.view.Gravity.CENTER
        setTextColor(tone(Color.WHITE, Color.rgb(40, 40, 44)))
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(surfaceColor(Color.rgb(60, 60, 60), Color.rgb(225, 225, 228)))
        }
        contentDescription = description
        setOnClickListener { action() }
    }
}
