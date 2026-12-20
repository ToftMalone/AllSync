// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12
package com.allsync.ui.screens.onboarding

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import com.allsync.ui.components.TextPillButton
import com.allsync.ui.screens.config.rememberConfigImport
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.ui.components.BottomActions
import com.allsync.ui.components.PillButton
import com.allsync.ui.components.IconShape
import com.allsync.ui.components.ShapedIcon
import com.allsync.ui.components.toShape
import com.allsync.ui.components.StepDots
import com.allsync.ui.components.Symbol
import com.allsync.ui.components.pop
import com.allsync.ui.components.rememberSpin
import com.allsync.ui.components.spinning
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Shadows
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.gs
import com.allsync.ui.theme.rf

/**
 * Bienvenue (maquette `Bienvenue.dc.html`) : l'illustration en formes expressives, le nom et la promesse d'AllSync, le
 * premier des trois points d'étape, et « Commencer » → Autorisations.
 *
 * « Importer une configuration », sous « Commencer », ajoute les stockages et jobs d'un export (étape 2, §10.2) ; le
 * parcours continue ensuite normalement. Texte : la clé USB laisse place au serveur FTP (Q2).
 */
@Composable
fun BienvenueScreen(vm: MainViewModel, flow: OnboardingFlow) {
    val importConfig = rememberConfigImport(vm)
    Box(Modifier.fillMaxSize()) {
        OnboardingColumn(horizontal = 24.dp, bottomSpace = OneButtonSpace + ImportButtonSpace) {
            WelcomeIllustration(Modifier.padding(top = 24.dp))
            Text(
                stringResource(R.string.onb_welcome_title),
                // Ligne de 52 comme la maquette : Compose garderait les 58 dp de la police (interligne plus petit).
                Modifier.fillMaxWidth().padding(top = 32.dp).height(52.dp).wrapContentHeight(unbounded = true)
                    .semantics { heading() },
                style = gs(45, 52, 500, tracking = -0.5f), color = cs.onSurface, textAlign = TextAlign.Center,
                maxLines = 1,
            )
            Text(
                stringResource(R.string.onb_welcome_slogan),
                Modifier.fillMaxWidth().padding(top = 8.dp),
                style = gs(20, 28, 500), color = cs.onSurface, textAlign = TextAlign.Center,
            )
            Text(
                stringResource(R.string.onb_welcome_body),
                Modifier.fillMaxWidth().padding(top = 12.dp),
                style = rf(15, 22), color = cs.onSurfaceVariant, textAlign = TextAlign.Center,
            )
            StepDots(0, Modifier.padding(top = 20.dp).align(Alignment.CenterHorizontally))
        }
        BottomActions(Modifier.align(Alignment.BottomCenter)) {
            Column(
                Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                PillButton(
                    stringResource(R.string.onb_start), onClick = flow::next, modifier = Modifier.fillMaxWidth(),
                    icon = Sym.ArrowForward, iconAfter = true, cta = true,
                )
                TextPillButton(stringResource(R.string.cfg_settings_import), onClick = importConfig, icon = Sym.Download)
            }
        }
    }
}

/**
 * L'illustration de 320 dp (maquette : boîte de 342 de large) : téléphone, serveur, cloud perso et NAS sur leurs
 * formes, autour du logo. Comme le Welcome d'ART, chaque forme entre avec `pop` échelonné de 90 ms et tourne lentement
 * (24 s + 6 s par forme, une sur deux à l'envers) ; les icônes restent droites.
 */
@Composable
private fun WelcomeIllustration(modifier: Modifier = Modifier) {
    val storage = AllSyncTheme.storage
    Box(modifier.fillMaxWidth().height(320.dp).clearAndSetSemantics {}) {
        ShapedIcon(
            Sym.Smartphone, RoundedCornerShape(34.dp), 104.dp, storage.phone.container, storage.phone.accent, 40.dp,
            Modifier.align(Alignment.TopStart).offset(x = 6.dp, y = 20.dp).pop(0),
            angle = -14f, spinMs = spinOf(0), reverse = false,
        )
        ShapedIcon(
            Sym.Terminal, IconShape.Clover.toShape(112.dp), 112.dp, storage.sftp.container, storage.sftp.accent, 36.dp,
            Modifier.align(Alignment.TopEnd).offset(x = (-10).dp).pop(90),
            spinMs = spinOf(1), reverse = true,
        )
        ShapedIcon(
            Sym.Cloud, IconShape.Burst.toShape(108.dp), 108.dp, storage.webdav.container, storage.webdav.accent, 36.dp,
            Modifier.align(Alignment.BottomStart).offset(x = 24.dp, y = (-6).dp).pop(180),
            spinMs = spinOf(2), reverse = false,
        )
        // Un cercle qui tourne ne se voit pas : pas de rotation.
        ShapedIcon(
            Sym.Dns, CircleShape, 100.dp, storage.smb.container, storage.smb.accent, 38.dp,
            Modifier.align(Alignment.BottomEnd).offset(x = (-18).dp, y = (-16).dp).pop(270),
        )
        WelcomeLogo(Modifier.align(Alignment.Center).pop(360))
    }
}

/** Hauteur ajoutée sous « Commencer » par « Importer une configuration » (écart 4 + bouton texte 48). */
private val ImportButtonSpace = 52.dp

private fun spinOf(i: Int) = 24_000 + i * 6_000

private val LogoShape = RoundedCornerShape(44.dp)

/** Le logo : carré arrondi de 132 dp (rayon 44) `primary` tourné de 18°, ombre 0 12 32 à 30 %, `sync` 56 droit. */
@Composable
private fun WelcomeLogo(modifier: Modifier = Modifier) {
    val spin = rememberSpin(spinOf(4))
    Box(modifier.size(132.dp), contentAlignment = Alignment.Center) {
        Box(
            Modifier
                .matchParentSize()
                .spinning(spin, base = 18f)
                .dropShadow(LogoShape, Shadow(radius = 32.dp, color = Shadows.Logo, offset = DpOffset(0.dp, 12.dp)))
                .clip(LogoShape)
                .background(cs.primary),
        )
        Symbol(Sym.Sync, size = 56.dp, filled = true, tint = cs.onPrimary, description = null)
    }
}
