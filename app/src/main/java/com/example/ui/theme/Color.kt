package com.example.ui.theme

import androidx.compose.ui.graphics.Color

// Brand & Cryptographic Accent Palette
val CyanAccent = Color(0xFF00C2E8)
val CyanAccentDark = Color(0xFF00E5FF)
val CyanContainerLight = Color(0xFFD5F6FF)
val CyanContainerDark = Color(0xFF003B4A)

val EmeraldShield = Color(0xFF10B981)
val EmeraldShieldDark = Color(0xFF34D399)
val EmeraldContainerLight = Color(0xFFD1FAE5)
val EmeraldContainerDark = Color(0xFF064E3B)

val IndigoAccent = Color(0xFF3B82F6)
val AmberWarning = Color(0xFFF59E0B)
val RoseAlert = Color(0xFFEF4444)

// App Light Surfaces
val LightBackground = Color(0xFFF4F7FB)
val LightSurface = Color(0xFFFFFFFF)
val LightSurfaceVariant = Color(0xFFE8EEF5)
val LightOnBackground = Color(0xFF0B1731)
val LightOnSurface = Color(0xFF0F172A)
val LightOnSurfaceVariant = Color(0xFF475569)
val LightOutline = Color(0xFFCBD5E1)

// App Dark Surfaces
val DarkBackground = Color(0xFF080F1E)
val DarkSurface = Color(0xFF0F172A)
val DarkSurfaceVariant = Color(0xFF1E293B)
val DarkOnBackground = Color(0xFFF1F5F9)
val DarkOnSurface = Color(0xFFF8FAFC)
val DarkOnSurfaceVariant = Color(0xFF94A3B8)
val DarkOutline = Color(0xFF334155)

// Pure AMOLED Surfaces
val AmoledBackground = Color(0xFF000000)
val AmoledSurface = Color(0xFF0A0A0D)
val AmoledSurfaceVariant = Color(0xFF17181E)

// Gboard-inspired Keyboard Palette
data class CboardKeyPalette(
    val boardBackground: Color,
    val toolbarBackground: Color,
    val keySurface: Color,
    val keyText: Color,
    val keyHint: Color,
    val specialKeySurface: Color,
    val specialKeyText: Color,
    val actionKeySurface: Color,
    val actionKeyText: Color,
    val suggestionChip: Color,
    val keyShadow: Color,
    val glideTrailColor: Color,
    val lockKeySurface: Color,
    val lockKeyContent: Color,
    val unlockKeySurface: Color,
    val unlockKeyContent: Color
)

val LightKeyboardPalette = CboardKeyPalette(
    boardBackground = Color(0xFFECEFF1),
    toolbarBackground = Color(0xFFE3E7EC),
    keySurface = Color(0xFFFFFFFF),
    keyText = Color(0xFF1F1F1F),
    keyHint = Color(0xFF5F6368),
    specialKeySurface = Color(0xFFD5D9DF),
    specialKeyText = Color(0xFF3C4043),
    actionKeySurface = Color(0xFF26A69A),
    actionKeyText = Color(0xFFFFFFFF),
    suggestionChip = Color(0xFFF8FAFC),
    keyShadow = Color(0x558E959E),
    glideTrailColor = Color(0xFF26A69A),
    lockKeySurface = Color(0xFFD1FAE5),
    lockKeyContent = Color(0xFF065F46),
    unlockKeySurface = Color(0xFFD3E3FD),
    unlockKeyContent = Color(0xFF0B57D0)
)

val DarkKeyboardPalette = CboardKeyPalette(
    boardBackground = Color(0xFF1B1C1E),
    toolbarBackground = Color(0xFF1B1C1E),
    keySurface = Color(0xFF3A3C3F),
    keyText = Color(0xFFFFFFFF),
    keyHint = Color(0xFFB0B3B8),
    specialKeySurface = Color(0xFF2B2D30),
    specialKeyText = Color(0xFFE8EAED),
    actionKeySurface = Color(0xFF7AD3C0),
    actionKeyText = Color(0xFF062923),
    suggestionChip = Color(0xFF2E3033),
    keyShadow = Color(0x99000000),
    glideTrailColor = Color(0xFF7AD3C0),
    lockKeySurface = Color(0xFF064E3B),
    lockKeyContent = Color(0xFF6EE7B7),
    unlockKeySurface = Color(0xFF004A77),
    unlockKeyContent = Color(0xFFC2E7FF)
)

val AmoledKeyboardPalette = CboardKeyPalette(
    boardBackground = Color(0xFF000000),
    toolbarBackground = Color(0xFF050507),
    keySurface = Color(0xFF1A1B1F),
    keyText = Color(0xFFF8FAFC),
    keyHint = Color(0xFF94A3B8),
    specialKeySurface = Color(0xFF111216),
    specialKeyText = Color(0xFFCBD5E1),
    actionKeySurface = Color(0xFF7AD3C0),
    actionKeyText = Color(0xFF000000),
    suggestionChip = Color(0xFF14151A),
    keyShadow = Color(0x00000000),
    glideTrailColor = Color(0xFF7AD3C0),
    lockKeySurface = Color(0xFF052E24),
    lockKeyContent = Color(0xFF34D399),
    unlockKeySurface = Color(0xFF042633),
    unlockKeyContent = Color(0xFF22D3EE)
)
