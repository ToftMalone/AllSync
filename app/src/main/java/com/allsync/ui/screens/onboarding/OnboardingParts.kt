package com.allsync.ui.screens.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.allsync.ui.components.SideInsets
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.gs
import com.allsync.ui.theme.rf

/** Hauteur réservée sous le contenu pour un bouton pilule de 56 dp posé à 24 dp du bas, plus un peu d'air. */
internal val OneButtonSpace: Dp = 56.dp + 24.dp + 16.dp

/** Idem pour le bouton pilule et le bouton texte de 48 dp de Prêt (écart 8). */
internal val TwoButtonsSpace: Dp = 56.dp + 8.dp + 48.dp + 24.dp + 16.dp

/**
 * Le corps défilant des écrans d'accueil : sous la barre d'état (les 48 dp des maquettes) plus [top], marges
 * [horizontal], et [bottomSpace] au-dessus de la barre de navigation pour ne pas finir sous les boutons du bas.
 */
@Composable
internal fun OnboardingColumn(
    modifier: Modifier = Modifier,
    top: Dp = 0.dp,
    horizontal: Dp = 16.dp,
    bottomSpace: Dp = OneButtonSpace,
    horizontalAlignment: Alignment.Horizontal = Alignment.Start,
    content: @Composable ColumnScope.() -> Unit,
) {
    val status = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val nav = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .windowInsetsPadding(SideInsets)
            .padding(start = horizontal, end = horizontal, top = status + top, bottom = nav + bottomSpace),
        verticalArrangement = Arrangement.Top,
        horizontalAlignment = horizontalAlignment,
        content = content,
    )
}

/** Titre d'étape (Google Sans Flex 30/36/500, 20 dp sous l'en-tête) et son texte (15/22 `onSurfaceVariant`, 8 dp). */
@Composable
internal fun StepTitle(title: String, body: String) {
    Text(
        title,
        Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 20.dp).semantics { heading() },
        style = gs(30, 36, 500), color = cs.onSurface,
    )
    Text(
        body,
        Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 8.dp),
        style = rf(15, 22), color = cs.onSurfaceVariant,
    )
}

/** En-tête de section des écrans d'accueil : 13/20/600 `primary`, 4 dp de marge (« Trouvés sur ton Wi-Fi »). */
@Composable
internal fun SectionLabel(text: String, modifier: Modifier = Modifier, textAlign: TextAlign? = null) {
    Text(
        text,
        modifier.semantics { heading() },
        style = rf(13, 20, 600), color = cs.primary, textAlign = textAlign,
    )
}
