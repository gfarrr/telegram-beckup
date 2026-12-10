package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

enum class LiquidColorPreset(
    val displayName: String,
    val pairLabel: String,
    val previewPrimary: Color,
    val previewSecondary: Color
) {
    AURORA(
        displayName = "Aurora",
        pairLabel = "Ungu • Hijau",
        previewPrimary = Color(0xFFA78BFA),
        previewSecondary = Color(0xFF34D399)
    ),
    EMERALD_GOLD(
        displayName = "Zamrud",
        pairLabel = "Hijau • Emas",
        previewPrimary = Color(0xFF34D399),
        previewSecondary = Color(0xFFE5B85C)
    ),
    ROSE_VIOLET(
        displayName = "Sakura",
        pairLabel = "Mawar • Ungu",
        previewPrimary = Color(0xFFF48FB1),
        previewSecondary = Color(0xFFA78BFA)
    ),
    SUNSET_AMBER(
        displayName = "Senja",
        pairLabel = "Koral • Berry",
        previewPrimary = Color(0xFFF6995C),
        previewSecondary = Color(0xFFE07A9A)
    ),
    FOREST_TEAL(
        displayName = "Rimba",
        pairLabel = "Toska • Mint",
        previewPrimary = Color(0xFF2DD4BF),
        previewSecondary = Color(0xFF86EFAC)
    ),
    OCEAN_BLUE(
        displayName = "Samudra",
        pairLabel = "Biru • Indigo",
        previewPrimary = Color(0xFF38BDF8),
        previewSecondary = Color(0xFF818CF8)
    );

    companion object {
        fun fromNameOrDefault(name: String?): LiquidColorPreset {
            return entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: AURORA
        }
    }
}

@Immutable
data class LiquidGlassColors(
    val isDark: Boolean,
    val bgTop: Color,
    val bgMiddle: Color,
    val bgBottom: Color,
    val orbCyan: Color,
    val orbViolet: Color,
    val glassSurface: Color,
    val glassSurfaceElevated: Color,
    val glassBorderTop: Color,
    val glassBorderBottom: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val accentCyan: Color,
    val accentViolet: Color,
    val statusSuccess: Color,
    val statusWarning: Color,
    val statusError: Color,
    val fieldSurface: Color = if (isDark) Color(0xB80E1B2D) else Color(0xBFD8DFDC),
    val fieldBorder: Color = if (isDark) Color(0x3393B4D4) else Color(0x47455B66),
    val dockSurface: Color = if (isDark) Color(0xEE0D1829) else Color(0xEDE2E6E2),
    val dialogSurface: Color = if (isDark) Color(0xF6111F34) else Color(0xF5E8EBE7),
    val divider: Color = if (isDark) Color(0x1FD0E4F7) else Color(0x26344955),
    val onAccent: Color = if (isDark) Color(0xFF061523) else Color(0xFFF3F6F5),
    val badgeCloudOnly: Color = if (isDark) Color(0xFF5EEAD4) else Color(0xFF14726A),
    val badgeInfo: Color = if (isDark) Color(0xFF60A5FA) else Color(0xFF23648E)
)

// ==================== 1. AURORA (Ungu & Hijau Mint) ====================
private val AuroraDarkPalette = LiquidGlassColors(
    isDark = true,
    bgTop = Color(0xFF120F21),
    bgMiddle = Color(0xFF131926),
    bgBottom = Color(0xFF0C1818),
    orbCyan = Color(0x24A78BFA),
    orbViolet = Color(0x2034D399),
    glassSurface = Color(0xB81B1B2E),
    glassSurfaceElevated = Color(0xDB22233A),
    glassBorderTop = Color(0x30ECE9FF),
    glassBorderBottom = Color(0x1834D399),
    textPrimary = Color(0xFFF0EFF8),
    textSecondary = Color(0xFFA7A9C2),
    accentCyan = Color(0xFFA78BFA),
    accentViolet = Color(0xFF34D399),
    statusSuccess = Color(0xFF34D399),
    statusWarning = Color(0xFFFBBF24),
    statusError = Color(0xFFF87171),
    fieldSurface = Color(0xC4151526),
    fieldBorder = Color(0x369C98C9),
    dockSurface = Color(0xF0131324),
    dialogSurface = Color(0xF718192C),
    divider = Color(0x1FE0DCFF),
    onAccent = Color(0xFF120E21),
    badgeCloudOnly = Color(0xFF5EEAD4),
    badgeInfo = Color(0xFFA78BFA)
)

private val AuroraLightPalette = LiquidGlassColors(
    isDark = false,
    bgTop = Color(0xFFD5D1DC),
    bgMiddle = Color(0xFFD9DBD6),
    bgBottom = Color(0xFFCAD6D1),
    orbCyan = Color(0x266A48A8),
    orbViolet = Color(0x241B7A5C),
    glassSurface = Color(0xCCE7E4EB),
    glassSurfaceElevated = Color(0xE0ECEAEF),
    glassBorderTop = Color(0x8CF4F2F6),
    glassBorderBottom = Color(0x3B453F59),
    textPrimary = Color(0xFF231F30),
    textSecondary = Color(0xFF544F66),
    accentCyan = Color(0xFF6A48A8),
    accentViolet = Color(0xFF1B7A5C),
    statusSuccess = Color(0xFF1C734B),
    statusWarning = Color(0xFFA65B12),
    statusError = Color(0xFFB33232),
    fieldSurface = Color(0xBFDAD7E0),
    fieldBorder = Color(0x47554D6B),
    dockSurface = Color(0xEDE4E1E8),
    dialogSurface = Color(0xF5EAE7EE),
    divider = Color(0x263E3852),
    onAccent = Color(0xFFF5F3F8),
    badgeCloudOnly = Color(0xFF15756A),
    badgeInfo = Color(0xFF5E489C)
)

// ==================== 2. ZAMRUD (Hijau & Emas Hangat) ====================
private val EmeraldGoldDarkPalette = LiquidGlassColors(
    isDark = true,
    bgTop = Color(0xFF0C1A15),
    bgMiddle = Color(0xFF10201A),
    bgBottom = Color(0xFF151C13),
    orbCyan = Color(0x2234D399),
    orbViolet = Color(0x1EE5B85C),
    glassSurface = Color(0xB8142720),
    glassSurfaceElevated = Color(0xDB1B3229),
    glassBorderTop = Color(0x2EE3F7EE),
    glassBorderBottom = Color(0x18E5B85C),
    textPrimary = Color(0xFFECF5F0),
    textSecondary = Color(0xFF98B5A8),
    accentCyan = Color(0xFF34D399),
    accentViolet = Color(0xFFE5B85C),
    statusSuccess = Color(0xFF4ADE80),
    statusWarning = Color(0xFFFBBF24),
    statusError = Color(0xFFF87171),
    fieldSurface = Color(0xC410201A),
    fieldBorder = Color(0x3686B8A3),
    dockSurface = Color(0xF00F1E18),
    dialogSurface = Color(0xF714261F),
    divider = Color(0x1FD2F0E2),
    onAccent = Color(0xFF081912),
    badgeCloudOnly = Color(0xFF5EEAD4),
    badgeInfo = Color(0xFF60A5FA)
)

private val EmeraldGoldLightPalette = LiquidGlassColors(
    isDark = false,
    bgTop = Color(0xFFCED8D1),
    bgMiddle = Color(0xFFDADBD0),
    bgBottom = Color(0xFFD0D6CB),
    orbCyan = Color(0x261E734E),
    orbViolet = Color(0x229E6E1F),
    glassSurface = Color(0xCCE4EAE3),
    glassSurfaceElevated = Color(0xE0EAEFE8),
    glassBorderTop = Color(0x8CF2F5F0),
    glassBorderBottom = Color(0x3B3A5246),
    textPrimary = Color(0xFF1E2D26),
    textSecondary = Color(0xFF4B6056),
    accentCyan = Color(0xFF1E734E),
    accentViolet = Color(0xFF9A6B1E),
    statusSuccess = Color(0xFF1B7246),
    statusWarning = Color(0xFFA65B12),
    statusError = Color(0xFFB33232),
    fieldSurface = Color(0xBFD6DFD6),
    fieldBorder = Color(0x47455E52),
    dockSurface = Color(0xEDE1E7E0),
    dialogSurface = Color(0xF5E8EDE6),
    divider = Color(0x26354C41),
    onAccent = Color(0xFFF4F7F3),
    badgeCloudOnly = Color(0xFF14726A),
    badgeInfo = Color(0xFF23648E)
)

// ==================== 3. SAKURA (Mawar & Ungu) ====================
private val RoseVioletDarkPalette = LiquidGlassColors(
    isDark = true,
    bgTop = Color(0xFF1B101C),
    bgMiddle = Color(0xFF1E1426),
    bgBottom = Color(0xFF141021),
    orbCyan = Color(0x22F48FB1),
    orbViolet = Color(0x20A78BFA),
    glassSurface = Color(0xB82A1C30),
    glassSurfaceElevated = Color(0xDB34223D),
    glassBorderTop = Color(0x2EFCE8F3),
    glassBorderBottom = Color(0x18A78BFA),
    textPrimary = Color(0xFFF7EEF5),
    textSecondary = Color(0xFFBCA0B8),
    accentCyan = Color(0xFFF48FB1),
    accentViolet = Color(0xFFA78BFA),
    statusSuccess = Color(0xFF34D399),
    statusWarning = Color(0xFFFBBF24),
    statusError = Color(0xFFF87171),
    fieldSurface = Color(0xC4221628),
    fieldBorder = Color(0x36BF92B8),
    dockSurface = Color(0xF01F1324),
    dialogSurface = Color(0xF727192E),
    divider = Color(0x1FF5D8EE),
    onAccent = Color(0xFF240B18),
    badgeCloudOnly = Color(0xFF5EEAD4),
    badgeInfo = Color(0xFFA78BFA)
)

private val RoseVioletLightPalette = LiquidGlassColors(
    isDark = false,
    bgTop = Color(0xFFDBD0D7),
    bgMiddle = Color(0xFFDCD6DA),
    bgBottom = Color(0xFFD2CEDB),
    orbCyan = Color(0x24A83B67),
    orbViolet = Color(0x226A4A9C),
    glassSurface = Color(0xCCEAE3E8),
    glassSurfaceElevated = Color(0xE0EFE9ED),
    glassBorderTop = Color(0x8CF6F0F4),
    glassBorderBottom = Color(0x3B573D4E),
    textPrimary = Color(0xFF2C1E28),
    textSecondary = Color(0xFF614D5B),
    accentCyan = Color(0xFFA63A66),
    accentViolet = Color(0xFF6A4A9C),
    statusSuccess = Color(0xFF1E7047),
    statusWarning = Color(0xFFA65B12),
    statusError = Color(0xFFB33232),
    fieldSurface = Color(0xBFDFD6DC),
    fieldBorder = Color(0x47664B5E),
    dockSurface = Color(0xEDE7DFE5),
    dialogSurface = Color(0xF5EDE6EB),
    divider = Color(0x2652394A),
    onAccent = Color(0xFFF9F2F6),
    badgeCloudOnly = Color(0xFF14726A),
    badgeInfo = Color(0xFF634894)
)

// ==================== 4. SENJA (Koral & Berry Hangat) ====================
private val SunsetAmberDarkPalette = LiquidGlassColors(
    isDark = true,
    bgTop = Color(0xFF1C1310),
    bgMiddle = Color(0xFF211716),
    bgBottom = Color(0xFF181117),
    orbCyan = Color(0x22F6995C),
    orbViolet = Color(0x1EE07A9A),
    glassSurface = Color(0xB82B1E1B),
    glassSurfaceElevated = Color(0xDB362622),
    glassBorderTop = Color(0x2EFCEEE5),
    glassBorderBottom = Color(0x18E07A9A),
    textPrimary = Color(0xFFF7EFEA),
    textSecondary = Color(0xFFC2A89D),
    accentCyan = Color(0xFFF6995C),
    accentViolet = Color(0xFFE07A9A),
    statusSuccess = Color(0xFF34D399),
    statusWarning = Color(0xFFFBBF24),
    statusError = Color(0xFFF87171),
    fieldSurface = Color(0xC4231816),
    fieldBorder = Color(0x36C49A8A),
    dockSurface = Color(0xF0201513),
    dialogSurface = Color(0xF72A1C19),
    divider = Color(0x1FF5DFD3),
    onAccent = Color(0xFF241106),
    badgeCloudOnly = Color(0xFF5EEAD4),
    badgeInfo = Color(0xFFF6995C)
)

private val SunsetAmberLightPalette = LiquidGlassColors(
    isDark = false,
    bgTop = Color(0xFFDDD3CA),
    bgMiddle = Color(0xFFDFD8D0),
    bgBottom = Color(0xFFD7CECF),
    orbCyan = Color(0x24B24F24),
    orbViolet = Color(0x209A3D64),
    glassSurface = Color(0xCCECE5DE),
    glassSurfaceElevated = Color(0xE0F0EAE4),
    glassBorderTop = Color(0x8CF7F2EC),
    glassBorderBottom = Color(0x3B5C443B),
    textPrimary = Color(0xFF2E221D),
    textSecondary = Color(0xFF635048),
    accentCyan = Color(0xFFB24F24),
    accentViolet = Color(0xFF9A3D64),
    statusSuccess = Color(0xFF1E7047),
    statusWarning = Color(0xFFA65B12),
    statusError = Color(0xFFB33232),
    fieldSurface = Color(0xBFE0D7CF),
    fieldBorder = Color(0x476B5247),
    dockSurface = Color(0xEDE8E1DA),
    dialogSurface = Color(0xF5EFE8E1),
    divider = Color(0x26543E35),
    onAccent = Color(0xFFFAF5F0),
    badgeCloudOnly = Color(0xFF14726A),
    badgeInfo = Color(0xFF9C4B2A)
)

// ==================== 5. RIMBA (Toska & Mint) ====================
private val ForestTealDarkPalette = LiquidGlassColors(
    isDark = true,
    bgTop = Color(0xFF0A181A),
    bgMiddle = Color(0xFF0E2020),
    bgBottom = Color(0xFF0C1A15),
    orbCyan = Color(0x222DD4BF),
    orbViolet = Color(0x1E86EFAC),
    glassSurface = Color(0xB8132729),
    glassSurfaceElevated = Color(0xDB193234),
    glassBorderTop = Color(0x2EE0FAF7),
    glassBorderBottom = Color(0x1886EFAC),
    textPrimary = Color(0xFFEAF6F5),
    textSecondary = Color(0xFF93B5B2),
    accentCyan = Color(0xFF2DD4BF),
    accentViolet = Color(0xFF86EFAC),
    statusSuccess = Color(0xFF4ADE80),
    statusWarning = Color(0xFFFBBF24),
    statusError = Color(0xFFF87171),
    fieldSurface = Color(0xC40F2022),
    fieldBorder = Color(0x3684B8B5),
    dockSurface = Color(0xF00D1D1F),
    dialogSurface = Color(0xF7122527),
    divider = Color(0x1FD0F2EE),
    onAccent = Color(0xFF051A18),
    badgeCloudOnly = Color(0xFF5EEAD4),
    badgeInfo = Color(0xFF38BDF8)
)

private val ForestTealLightPalette = LiquidGlassColors(
    isDark = false,
    bgTop = Color(0xFFCCD8D6),
    bgMiddle = Color(0xFFD5DDD7),
    bgBottom = Color(0xFFCBD8D0),
    orbCyan = Color(0x2612736D),
    orbViolet = Color(0x223B7A4B),
    glassSurface = Color(0xCCE3ECEA),
    glassSurfaceElevated = Color(0xE0E8F0ED),
    glassBorderTop = Color(0x8CF0F6F4),
    glassBorderBottom = Color(0x3B34524F),
    textPrimary = Color(0xFF1C2E2C),
    textSecondary = Color(0xFF49615E),
    accentCyan = Color(0xFF12736D),
    accentViolet = Color(0xFF3B7A4B),
    statusSuccess = Color(0xFF1E7047),
    statusWarning = Color(0xFFA65B12),
    statusError = Color(0xFFB33232),
    fieldSurface = Color(0xBFD3DFDC),
    fieldBorder = Color(0x47425E5B),
    dockSurface = Color(0xEDE0E9E7),
    dialogSurface = Color(0xF5E6EFED),
    divider = Color(0x26314D4A),
    onAccent = Color(0xFFF2F7F6),
    badgeCloudOnly = Color(0xFF12736D),
    badgeInfo = Color(0xFF23648E)
)

// ==================== 6. SAMUDRA (Biru & Indigo) ====================
private val OceanBlueDarkPalette = LiquidGlassColors(
    isDark = true,
    bgTop = LiquidDeepNavy,
    bgMiddle = LiquidMidnightBlue,
    bgBottom = Color(0xFF09111E),
    orbCyan = Color(0x1E38BDF8),
    orbViolet = Color(0x1A818CF8),
    glassSurface = Color(0xB8152338),
    glassSurfaceElevated = Color(0xDB1A2C46),
    glassBorderTop = Color(0x2EE2F1FF),
    glassBorderBottom = Color(0x1438BDF8),
    textPrimary = Color(0xFFEAF1F8),
    textSecondary = Color(0xFF96ADC7),
    accentCyan = LiquidElectricCyan,
    accentViolet = LiquidRoyalViolet,
    statusSuccess = LiquidEmerald,
    statusWarning = LiquidAmber,
    statusError = LiquidCoralRed,
    fieldSurface = Color(0xC40F1C2F),
    fieldBorder = Color(0x338EB2D6),
    dockSurface = Color(0xF00D1829),
    dialogSurface = Color(0xF7111F34),
    divider = Color(0x1FD0E4F7),
    onAccent = Color(0xFF061523),
    badgeCloudOnly = Color(0xFF5EEAD4),
    badgeInfo = Color(0xFF60A5FA)
)

private val OceanBlueLightPalette = LiquidGlassColors(
    isDark = false,
    bgTop = Color(0xFFD0D7D4),
    bgMiddle = Color(0xFFD9DCD6),
    bgBottom = Color(0xFFCCD4D7),
    orbCyan = Color(0x2B1E7584),
    orbViolet = Color(0x2263568F),
    glassSurface = Color(0xCCE5E9E5),
    glassSurfaceElevated = Color(0xE0EBEDE8),
    glassBorderTop = Color(0x8CF2F4F0),
    glassBorderBottom = Color(0x3B3B505C),
    textPrimary = FrostedInkDark,
    textSecondary = FrostedMutedSlate,
    accentCyan = FrostedPrimaryBlue,
    accentViolet = FrostedSecondaryIndigo,
    statusSuccess = Color(0xFF1E7047),
    statusWarning = Color(0xFFA65B12),
    statusError = Color(0xFFB33232),
    fieldSurface = Color(0xBFD8DFDC),
    fieldBorder = Color(0x47455B66),
    dockSurface = Color(0xEDE2E6E2),
    dialogSurface = Color(0xF5E8EBE7),
    divider = Color(0x26344955),
    onAccent = Color(0xFFF3F6F5),
    badgeCloudOnly = Color(0xFF14726A),
    badgeInfo = Color(0xFF23648E)
)

val LocalLiquidGlassColors = staticCompositionLocalOf { AuroraDarkPalette }

val LocalLowEndRenderMode = staticCompositionLocalOf { false }

private fun resolveGlassPalette(preset: LiquidColorPreset, useDark: Boolean): LiquidGlassColors {
    return when (preset) {
        LiquidColorPreset.AURORA -> if (useDark) AuroraDarkPalette else AuroraLightPalette
        LiquidColorPreset.EMERALD_GOLD -> if (useDark) EmeraldGoldDarkPalette else EmeraldGoldLightPalette
        LiquidColorPreset.ROSE_VIOLET -> if (useDark) RoseVioletDarkPalette else RoseVioletLightPalette
        LiquidColorPreset.SUNSET_AMBER -> if (useDark) SunsetAmberDarkPalette else SunsetAmberLightPalette
        LiquidColorPreset.FOREST_TEAL -> if (useDark) ForestTealDarkPalette else ForestTealLightPalette
        LiquidColorPreset.OCEAN_BLUE -> if (useDark) OceanBlueDarkPalette else OceanBlueLightPalette
    }
}

private fun buildMaterialColorScheme(glass: LiquidGlassColors): ColorScheme {
    return if (glass.isDark) {
        darkColorScheme(
            primary = glass.accentCyan,
            onPrimary = glass.onAccent,
            primaryContainer = glass.accentCyan.copy(alpha = 0.24f),
            onPrimaryContainer = glass.textPrimary,
            secondary = glass.accentViolet,
            onSecondary = glass.onAccent,
            background = glass.bgTop,
            onBackground = glass.textPrimary,
            surface = glass.bgMiddle,
            onSurface = glass.textPrimary,
            surfaceVariant = glass.glassSurfaceElevated,
            onSurfaceVariant = glass.textSecondary,
            outline = glass.fieldBorder,
            error = glass.statusError
        )
    } else {
        lightColorScheme(
            primary = glass.accentCyan,
            onPrimary = glass.onAccent,
            primaryContainer = glass.accentCyan.copy(alpha = 0.18f),
            onPrimaryContainer = glass.textPrimary,
            secondary = glass.accentViolet,
            onSecondary = glass.onAccent,
            background = glass.bgMiddle,
            onBackground = glass.textPrimary,
            surface = glass.dialogSurface,
            onSurface = glass.textPrimary,
            surfaceVariant = glass.fieldSurface,
            onSurfaceVariant = glass.textSecondary,
            outline = glass.fieldBorder,
            error = glass.statusError
        )
    }
}

@Composable
fun TelegramAutoBackupTheme(
    themeMode: String = "DARK",
    colorPresetName: String = LiquidColorPreset.AURORA.name,
    isLowEndDevice: Boolean = false,
    content: @Composable () -> Unit
) {
    val useDark = when (themeMode) {
        "LIGHT" -> false
        "SYSTEM" -> isSystemInDarkTheme()
        else -> true
    }

    val preset = remember(colorPresetName) { LiquidColorPreset.fromNameOrDefault(colorPresetName) }
    val glassColors = remember(preset, useDark) { resolveGlassPalette(preset, useDark) }
    val colorScheme = remember(glassColors) { buildMaterialColorScheme(glassColors) }

    CompositionLocalProvider(
        LocalLiquidGlassColors provides glassColors,
        LocalLowEndRenderMode provides isLowEndDevice
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = Typography,
            content = content
        )
    }
}
