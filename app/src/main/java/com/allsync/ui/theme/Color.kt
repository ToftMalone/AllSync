// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12
package com.allsync.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import com.allsync.data.model.StorageType
import com.google.android.material.color.MaterialColors

/** Graine #8C4A5A : palette des maquettes, utilisée quand les couleurs dynamiques sont coupées. */
val RoseLight = lightColorScheme(
    primary = Color(0xFF8C4A5A), onPrimary = Color.White,
    primaryContainer = Color(0xFFFFD9E0), onPrimaryContainer = Color(0xFF3A0718),
    secondary = Color(0xFF75565C), onSecondary = Color.White,
    secondaryContainer = Color(0xFFFFD9E0), onSecondaryContainer = Color(0xFF2B151A),
    tertiary = Color(0xFF7B5733), onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFFDCBE), onTertiaryContainer = Color(0xFF2C1600),
    error = Color(0xFFBA1A1A), onError = Color.White,
    errorContainer = Color(0xFFFFDAD6), onErrorContainer = Color(0xFF410002),
    background = Color(0xFFFFF8F7), onBackground = Color(0xFF22191B),
    surface = Color(0xFFFFF8F7), onSurface = Color(0xFF22191B),
    surfaceVariant = Color(0xFFF3DDE0), onSurfaceVariant = Color(0xFF524345),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFFCF0F1),
    surfaceContainer = Color(0xFFF6EAEB), surfaceContainerHigh = Color(0xFFF1E4E5),
    surfaceContainerHighest = Color(0xFFEBDEE0),
    outline = Color(0xFF847375), outlineVariant = Color(0xFFD7C1C4),
    inverseSurface = Color(0xFF382E30), inverseOnSurface = Color(0xFFFEEDEF),
    inversePrimary = Color(0xFFFFB1C1),
)

/** Thème sombre dérivé de la même graine rosée. */
val RoseDark = darkColorScheme(
    primary = Color(0xFFFFB1C1), onPrimary = Color(0xFF551D2D),
    primaryContainer = Color(0xFF713343), onPrimaryContainer = Color(0xFFFFD9E0),
    secondary = Color(0xFFE4BDC3), onSecondary = Color(0xFF43292E),
    secondaryContainer = Color(0xFF5C3F44), onSecondaryContainer = Color(0xFFFFD9E0),
    tertiary = Color(0xFFEDBD91), onTertiary = Color(0xFF462A09),
    tertiaryContainer = Color(0xFF60401E), onTertiaryContainer = Color(0xFFFFDCBE),
    error = Color(0xFFFFB4AB), onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A), onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF191113), onBackground = Color(0xFFEFDFE1),
    surface = Color(0xFF191113), onSurface = Color(0xFFEFDFE1),
    surfaceVariant = Color(0xFF524345), onSurfaceVariant = Color(0xFFD7C1C4),
    surfaceContainerLowest = Color(0xFF140C0E), surfaceContainerLow = Color(0xFF22191B),
    surfaceContainer = Color(0xFF261D1F), surfaceContainerHigh = Color(0xFF312829),
    surfaceContainerHighest = Color(0xFF3C3234),
    outline = Color(0xFF9F8C8F), outlineVariant = Color(0xFF524345),
    inverseSurface = Color(0xFFEFDFE1), inverseOnSurface = Color(0xFF382E30),
    inversePrimary = Color(0xFF8C4A5A),
)

/** Palette de repli quand les couleurs dynamiques sont coupées (ART renvoyait une palette neutre bleue). */
fun staticColorScheme(dark: Boolean): ColorScheme = if (dark) RoseDark else RoseLight

/**
 * Les 4 rôles d'une couleur d'accent (variables --acc du prototype), plus [track] : la piste d'une barre posée sur
 * [container] (capacité d'un stockage), absente du schéma M3.
 */
@Immutable
data class AccentRoles(
    val accent: Color,
    val onAccent: Color,
    val container: Color,
    val onContainer: Color,
    val track: Color = lerp(container, accent, 0.25f),
)

/** Couleurs propres à AllSync : une par type de stockage, plus les états et l'ombre teintée. */
@Immutable
data class StorageColors(
    val phone: AccentRoles,
    val smb: AccentRoles,
    val sftp: AccentRoles,
    val webdav: AccentRoles,
    val ftp: AccentRoles,
    /**
     * Orange « léger souci » du tableau de bord (conflits, fichiers non copiés…), distinct de l'ambre WebDAV et du
     * rouge des erreurs.
     */
    val warning: AccentRoles,
    /** Succès (coche verte de l'historique, pastille « Dernière synchro »). */
    val good: Color,
    val fair: Color,
    val poor: Color,
    /** Ombre du FAB (#461423 à 28 %). */
    val shadow: Color,
) {
    operator fun get(type: StorageType): AccentRoles = when (type) {
        StorageType.PHONE -> phone
        StorageType.SMB -> smb
        StorageType.SFTP -> sftp
        StorageType.WEBDAV -> webdav
        StorageType.FTP -> ftp
    }
}

/** Ombres des maquettes, toutes teintées #461423. */
object Shadows {
    /** Dock et barre d'actions flottante : 0 8 24, 22 %. */
    val Dock = Color(0x38461423)
    /** FAB : 28 %. */
    val Fab = Color(0x47461423)
    /** Pastille centrale d'EndpointPair, bouton inverser : 0 2 8, 18 %. */
    val Chip = Color(0x2E461423)
    /** Logo de Bienvenue : 0 12 32, 30 %. */
    val Logo = Color(0x4D461423)
}

/** Teintes de base de chaque type, harmonisées vers le primaire dynamique. */
private val BaseAccents = mapOf(
    StorageType.PHONE to Color(0xFF3A5BA9),
    StorageType.SMB to Color(0xFF2F6A3E),
    StorageType.SFTP to Color(0xFF5E4DB2),
    StorageType.WEBDAV to Color(0xFF7F5700),
    StorageType.FTP to Color(0xFF006A6A),
)

/** Teinte de base de [StorageColors.warning], harmonisée comme celles des stockages. */
private val WarningBase = Color(0xFFC25E00)

val StorageColorsLight = StorageColors(
    phone = AccentRoles(Color(0xFF3A5BA9), Color.White, Color(0xFFDAE2FF), Color(0xFF001946), track = Color(0xFFB9C8F5)),
    smb = AccentRoles(Color(0xFF2F6A3E), Color.White, Color(0xFFB2F1BA), Color(0xFF00210C), track = Color(0xFF8FD49B)),
    sftp = AccentRoles(Color(0xFF5E4DB2), Color.White, Color(0xFFE6DEFF), Color(0xFF1A0063)),
    webdav = AccentRoles(Color(0xFF7F5700), Color.White, Color(0xFFFFDEA6), Color(0xFF281800)),
    ftp = AccentRoles(Color(0xFF006A6A), Color.White, Color(0xFF9CF1F0), Color(0xFF002020)),
    warning = AccentRoles(WarningBase, Color.White, Color(0xFFFFDCBE), Color(0xFF2D1600)),
    good = Color(0xFF2F6A3E), fair = Color(0xFF8A5A00), poor = Color(0xFFBA1A1A),
    shadow = Shadows.Fab,
)

val StorageColorsDark = StorageColors(
    phone = AccentRoles(Color(0xFFB1C5FF), Color(0xFF002C71), Color(0xFF23438F), Color(0xFFDAE2FF)),
    smb = AccentRoles(Color(0xFF97D5A0), Color(0xFF003919), Color(0xFF155129), Color(0xFFB2F1BA)),
    sftp = AccentRoles(Color(0xFFCBBEFF), Color(0xFF2F1A83), Color(0xFF46339A), Color(0xFFE6DEFF)),
    webdav = AccentRoles(Color(0xFFF8BD49), Color(0xFF432C00), Color(0xFF604100), Color(0xFFFFDEA6)),
    ftp = AccentRoles(Color(0xFF80D5D4), Color(0xFF003737), Color(0xFF004F4F), Color(0xFF9CF1F0)),
    warning = AccentRoles(Color(0xFFFFB870), Color(0xFF4A2800), Color(0xFF6A3C00), Color(0xFFFFDCBE)),
    good = Color(0xFF97D5A0), fair = Color(0xFFF8BD49), poor = Color(0xFFFFB4AB),
    shadow = Color(0x99000000),
)

/** Accents des stockages décalés vers le primaire dynamique, chacun décliné en ses 4 rôles Compose. */
fun harmonizedStorageColors(primary: Color, dark: Boolean): StorageColors {
    val base = if (dark) StorageColorsDark else StorageColorsLight
    fun roles(base: Color): AccentRoles {
        val harmonized = MaterialColors.harmonize(base.toArgb(), primary.toArgb())
        val r = MaterialColors.getColorRoles(harmonized, !dark)
        return AccentRoles(Color(r.accent), Color(r.onAccent), Color(r.accentContainer), Color(r.onAccentContainer))
    }
    return base.copy(
        phone = roles(BaseAccents.getValue(StorageType.PHONE)),
        smb = roles(BaseAccents.getValue(StorageType.SMB)),
        sftp = roles(BaseAccents.getValue(StorageType.SFTP)),
        webdav = roles(BaseAccents.getValue(StorageType.WEBDAV)),
        ftp = roles(BaseAccents.getValue(StorageType.FTP)),
        // En clair, l'accent tonal 40 tire sur le brun : on garde la teinte harmonisée elle-même, plus vive.
        warning = roles(WarningBase).let { r ->
            if (dark) r else r.copy(accent = Color(MaterialColors.harmonize(WarningBase.toArgb(), primary.toArgb())), onAccent = Color.White)
        },
    )
}

/** Piste de la barre de progression du hero de l'Accueil (#F3C3CE en palette statique). */
fun heroTrack(scheme: ColorScheme): Color = lerp(scheme.primaryContainer, scheme.primary, 0.13f)
