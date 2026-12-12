package com.openless.app

/**
 * [LOCAL-ONLY] Key values for the letter keyboard's number and symbol pages
 * (DEV_SYNC 2026-12-11 「英文与拼音数字符号重规划」). The slots are the
 * existing ones: row 1 and row 2 ten keys each, row 3 the five keys between
 * the page switch and backspace. Each key taps its main character and swipes
 * up for the hint shown above it (null = no swipe). Full width is pinyin's
 * default set, half width EN's; the 半角/全角 key swaps them on either
 * language.
 */
internal object SubPageKeys {
    data class Row(val keys: List<String>, val swipes: List<String>?)
    data class Page(val rows: List<Row>)

    private fun row(keys: String, swipes: String? = null) =
        Row(keys.split(' '), swipes?.split(' '))

    private val DIGITS = row("1 2 3 4 5 6 7 8 9 0")

    // Strings are space-separated; "……" and "——" are two characters each
    // (U+2026 U+2026, U+2014 U+2014), "？！", "！？", "！！" two-character swipes.

    private val NUMBERS_FULL = Page(listOf(
        DIGITS,
        row("－ ／ ： ； （ ） ＋ “ ” .", "± ＼ ﹕ ｜ 【 】 ￥ ‘ ’ ％"),
        row("。 ， ？ ！ 、", "…… 、 ？！ ～ ；"),
    ))

    private val NUMBERS_HALF = Page(listOf(
        DIGITS,
        row("- / : ; ( ) $ & @ \"", "+ \\ | _ [ ] % * # `"),
        row(". , ? ! '", "… ; / ~ `"),
    ))

    private val SYMBOLS_FULL = Page(listOf(
        row("【 】 ｛ ｝ ＃ ％ ＾ ＊ ＋ ＝", "［ ］ 〈 〉 ＄ ‰ ∧ × ± ≠"),
        row("＿ ＼ ｜ ～ 《 》 ＠ ＆ —— ……", "－ ／ ‖ ≈ 「 」 ＄ ＂ — ·"),
        row("。 ， ？ ！ 、", "． ： ！？ ！！ ；"),
    ))

    private val SYMBOLS_HALF = Page(listOf(
        row("[ ] { } # % ^ * + =", "( ) < > $ & ~ @ - /"),
        row("_ \\ | ~ < > @ & \" `", "- / ¦ ≈ « » € £ ¥ •"),
        row(". , ? ! '", ": ; ~ # \""),
    ))

    fun page(numbers: Boolean, fullWidth: Boolean): Page = when {
        numbers && fullWidth -> NUMBERS_FULL
        numbers -> NUMBERS_HALF
        fullWidth -> SYMBOLS_FULL
        else -> SYMBOLS_HALF
    }
}
