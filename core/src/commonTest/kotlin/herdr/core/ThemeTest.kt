package herdr.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ThemeTest {
    @Test
    fun presetsAreDarkExceptPaper() {
        assertEquals(listOf("paper"), PRESETS.filterValues { isLight(it.background) }.keys.toList())
    }

    @Test
    fun graphiteResolvesLikeTheDesktop() {
        val t = resolve(PRESETS.getValue("graphite"))
        assertEquals("#17191d", t.hex("background"))
        assertEquals("#eeeeef", t.hex("foreground"))
        assertEquals("#96b2d7", t.hex("accent"))
        assertEquals("#f0705f", t.hex("blocked"))
        assertEquals("#ffffff18", t.hex("border"))
        assertEquals("#f0f0f2", t.hex("ansi15"))
        // The rest of what the desktop's generated CSS says for graphite.
        assertEquals("#131518", t.hex("canvas"))
        assertEquals("#101114", t.hex("chrome"))
        assertEquals("#25272b", t.hex("popover"))
        assertEquals("#2c2e31", t.hex("raised"))
        assertEquals("#98999b", t.hex("muted"))
        assertEquals("#696a6d", t.hex("dim"))
        assertEquals("#111215", t.hex("solid_foreground"))
        assertEquals("#aeaeb0", t.hex("ring"))
        assertEquals(0x18ffffffL, t["border"])
        assertEquals(0xff17191dL, t["background"])
    }

    @Test
    fun paperUsesTranslucentBlackForChromeStates() {
        val t = resolve(PRESETS.getValue("paper"))
        assertEquals("#ffffff", t.hex("popover"))
        assertEquals("#0000000c", t.hex("hover"))
        assertEquals("#ffffff", t.hex("solid_foreground"))
        assertEquals("#fafaf9", t.hex("canvas"))
        assertEquals("#f1f1ee", t.hex("chrome"))
        assertEquals("#f6f6f6", t.hex("raised"))
    }

    @Test
    fun themeFilesTakeStatusFromAnsiAndApplyOverrides() {
        val (palette, overrides) = parseThemeFile(
            ThemeFile(
                background = "#21252b",
                foreground = "#abb2bf",
                selection = "#323844",
                ansi = listOf(
                    "#454c59", "#e06c75", "#98c379", "#e5c07b", "#61afef", "#c678dd", "#56b6c2", "#abb2bf",
                    "#767676", "#e06c75", "#98c379", "#e5c07b", "#61afef", "#c678dd", "#56b6c2", "#abb2bf",
                ),
                colors = mapOf("accent" to "#123456", "hover" to "#11223344"),
            ),
        )
        val t = resolve(palette, overrides)
        assertEquals("#e5c07b", t.hex("working"))
        assertEquals("#123456", t.hex("accent"))
        assertEquals(0x44112233L, t["hover"])
        assertEquals("#11223344", t.hex("hover"))
    }

    @Test
    fun badThemeFilesAreRefused() {
        assertFailsWith<IllegalArgumentException> {
            parseThemeFile(ThemeFile(background = "red", foreground = "#000000", selection = "#000000", ansi = emptyList()))
        }
        assertFailsWith<IllegalArgumentException> {
            parseThemeFile(
                ThemeFile("#000000", "#000000", "#000000", ansi = List(16) { "#000000" }, colors = mapOf("x" to "nope")),
            )
        }
    }

    // dotfiles kanagawa.json, the desktop's own file.
    @Test
    fun kanagawaIsTheDesktopsFile() {
        val t = resolve(PRESETS.getValue("kanagawa"))
        val colors = mapOf(
            "background" to "#1f1f28",
            "terminal_foreground" to "#dcd7ba",
            "foreground" to "#dcd7ba",
            "canvas" to "#16161d",
            "chrome" to "#181820",
            "surface" to "#22222d",
            "popover" to "#242430",
            "hover" to "#2a2a37",
            "raised" to "#323241",
            "selected" to "#363646",
            "border" to "#363646",
            "input" to "#54546d",
            "muted" to "#a6a28c",
            "dim" to "#727169",
            "accent" to "#7e9cd8",
            "accent_foreground" to "#16161d",
            "solid" to "#dcd7ba",
            "solid_foreground" to "#16161d",
            "selection" to "#2d4f67",
            "working" to "#53c63b",
            "blocked" to "#e46876",
            "done" to "#7e9cd8",
            "idle" to "#727169",
            "unknown" to "#727169",
        )
        assertEquals(colors, colors.mapValues { t.hex(it.key) })
        val ansi = listOf(
            "#16161d", "#c34043", "#76946a", "#c0a36e", "#7e9cd8", "#957fb8", "#6a9589", "#c8c093",
            "#727169", "#e82424", "#98bb6c", "#e6c384", "#7fb4ca", "#938aa9", "#7aa89f", "#dcd7ba",
        )
        assertEquals(ansi, List(16) { t.hex("ansi$it") })
        assertEquals("#c8c093", t.hex("cursor"))
        assertEquals("kanagawa", PRESET_NAMES.last())
    }

    @Test
    fun aPalettesOwnOverridesApplyUnlessOthersAreGiven() {
        val p = PRESETS.getValue("graphite").copy(overrides = mapOf("accent" to "#123456"))
        assertEquals("#123456", resolve(p).hex("accent"))
        assertEquals("#96b2d7", resolve(p, emptyMap()).hex("accent"))
        assertEquals(emptyMap(), PRESETS.getValue("graphite").overrides)
    }
}
