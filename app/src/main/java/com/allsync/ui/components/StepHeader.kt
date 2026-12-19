// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12
package com.allsync.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.allsync.R
import com.allsync.ui.theme.Motion
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.gs
import com.allsync.ui.theme.rf

/** Les en-têtes d'étapes : premier lancement (points) et assistant « Nouveau job » (segments). */
object StepHeader {

    /**
     * Premier lancement (Autorisations, Premier stockage) : rangée de 48 dp, écart 8 : bouton Retour rond tonal,
     * points d'étape centrés, puis une place vide de 48 dp pour l'équilibre. Sans [onBack], le bouton laisse aussi
     * place au vide. [step] va de 0 à 2.
     */
    @Composable
    fun Onboarding(step: Int, onBack: (() -> Unit)?, modifier: Modifier = Modifier) {
        Row(
            modifier.fillMaxWidth().height(48.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (onBack != null) IconCircleButton(Sym.ChevronLeft, onClick = onBack)
            else Spacer(Modifier.size(48.dp))
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { StepDots(step) }
            Spacer(Modifier.size(48.dp))
        }
    }

    /**
     * Assistant « Nouveau job » : rangée de 48 dp (bouton Annuler rond tonal `close`, [title] `gs(24,32,500)` à 4 dp,
     * compteur « 1 / 3 » 13/600 `onSurfaceVariant`), puis, 12 dp plus bas, [total] segments de 6 dp (rayon 3, écart
     * 4) : faits et courant en `primary`, à venir en `surfaceContainerHighest`, couleur en 250 ms. [step] va de 1 à
     * [total].
     */
    @Composable
    fun Wizard(
        step: Int,
        onClose: () -> Unit,
        modifier: Modifier = Modifier,
        title: String = stringResource(R.string.new_job),
        total: Int = 3,
    ) {
        Column(modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().height(48.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                IconCircleButton(
                    Sym.Close, onClick = onClose,
                    label = stringResource(R.string.action_cancel),
                )
                Text(
                    title,
                    Modifier.padding(start = 4.dp).weight(1f).semantics { heading() },
                    style = gs(24, 32, 500), color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                val a11y = stringResource(R.string.chrome_step_of, step, total)
                Text(
                    stringResource(R.string.chrome_step_counter, step, total),
                    Modifier.clearAndSetSemantics { contentDescription = a11y },
                    style = rf(13, 18, 600, tnum = true), color = cs.onSurfaceVariant,
                )
            }
            Row(
                Modifier.fillMaxWidth().padding(top = 12.dp).clearAndSetSemantics {},
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                repeat(total) { i ->
                    val color by animateColorAsState(
                        if (i < step) cs.primary else cs.surfaceContainerHighest,
                        tween(250, easing = Motion.Emphasized), label = "segment",
                    )
                    Box(Modifier.weight(1f).height(6.dp).clip(RoundedCornerShape(3.dp)).background(color))
                }
            }
        }
    }
}

/**
 * Points d'étape du premier lancement (ART Onboarding) : 8 dp de haut, rayon 4, écart 6 ; le point actif s'allonge
 * à 24 dp en `primary` (ressort 0,7 / 450), les autres restent à 8 dp `outlineVariant` (couleur en 250 ms). Seuls sur
 * Bienvenue, centrés sous le texte.
 */
@Composable
fun StepDots(step: Int, modifier: Modifier = Modifier, count: Int = 3) {
    val a11y = stringResource(R.string.chrome_step_of, step + 1, count)
    Row(
        modifier.clearAndSetSemantics { contentDescription = a11y },
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(count) { i ->
            val active = i == step
            val w by animateDpAsState(if (active) 24.dp else 8.dp, spring(0.7f, 450f), label = "dot")
            val c: Color by animateColorAsState(
                if (active) cs.primary else cs.outlineVariant,
                tween(250, easing = Motion.Emphasized), label = "dotColor",
            )
            Box(Modifier.width(w).height(8.dp).clip(RoundedCornerShape(4.dp)).background(c))
        }
    }
}
