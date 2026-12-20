// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12
package com.allsync.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.allsync.R
import com.allsync.data.model.SyncMethod
import com.allsync.data.model.SyncRun
import com.allsync.sync.SyncPhase
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import com.allsync.ui.theme.Motion
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.gs
import com.allsync.ui.theme.heroTrack
import com.allsync.ui.theme.rf
import com.allsync.util.formatBytes
import com.allsync.util.formatCount
import java.time.Duration

/** Compact : barre de 6 dp du hero de l'Accueil. Large : barre de 10 dp de Synchro en cours. */
enum class SyncProgressVariant(internal val height: Dp) { Compact(6.dp), Large(10.dp) }

/**
 * Une barre d'avancement plate (`LevelBar` d'ART), remplie en `primary`, qui suit [fraction] avec le ressort
 * standard. Piste par défaut : rose du hero (sur `primaryContainer`) en Compact, `surfaceContainerHighest` en Large.
 */
@Composable
fun SyncProgress(
    fraction: Float,
    modifier: Modifier = Modifier,
    variant: SyncProgressVariant = SyncProgressVariant.Compact,
    track: Color = if (variant == SyncProgressVariant.Compact) heroTrack(cs) else cs.surfaceContainerHighest,
    color: Color = cs.primary,
) {
    val target = fraction.coerceIn(0f, 1f)
    val f by animateFloatAsState(target, Motion.standard(), label = "progress")
    val shape = RoundedCornerShape(variant.height / 2)
    Box(
        modifier
            .fillMaxWidth()
            .height(variant.height)
            .semantics { progressBarRangeInfo = ProgressBarRangeInfo(target, 0f..1f) }
            .clip(shape)
            .background(track),
    ) {
        Box(Modifier.fillMaxWidth(f).fillMaxHeight().clip(shape).background(color))
    }
}

/**
 * La carte d'avancement de Synchro en cours : « Synchronisation en cours » et le pourcentage qui roule, la barre
 * Large, « 184 / 296 fichiers · 12,4 Mo/s · reste ~1 min » et les puces envoyés / reçus / conflits.
 *
 * @param remaining temps restant estimé par l'écran, omis s'il est inconnu. Débit et temps restant sont masqués
 *   pendant une pause.
 * @param method méthode du job : seules les puces de son sens sont montrées (« envoyés » pour un envoi, « reçus » pour
 *   une réception), et « … puis supprimer » dit que les fichiers transférés ont quitté le côté qui envoie. Null : toutes.
 */
@Composable
fun SyncProgressCard(
    run: SyncRun,
    modifier: Modifier = Modifier,
    remaining: Duration? = null,
    method: SyncMethod? = null,
    onClick: (() -> Unit)? = null,
) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(28.dp))
            .background(cs.surfaceContainer)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(20.dp),
    ) {
        // Avant le plan (connexion, lecture des dossiers, comparaison), le nombre de fichiers n'est pas encore connu.
        val planned = run.phase == SyncPhase.Transferring || run.phase == SyncPhase.Finalizing
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
            Text(
                when {
                    run.paused -> stringResource(R.string.contenu_progress_paused)
                    run.phase == SyncPhase.Connecting -> stringResource(R.string.contenu_phase_connecting)
                    run.phase == SyncPhase.Scanning -> stringResource(R.string.contenu_phase_scanning)
                    run.phase == SyncPhase.Comparing -> stringResource(R.string.contenu_phase_comparing)
                    run.phase == SyncPhase.Finalizing -> stringResource(R.string.contenu_phase_finalizing)
                    else -> stringResource(R.string.contenu_progress_running)
                },
                // Ramène la ligne de base du titre sur celle du pourcentage (44/48).
                Modifier.weight(1f).padding(bottom = 4.dp),
                style = rf(14, 20, 600), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            RollingText(
                stringResource(R.string.contenu_percent, if (planned) run.percent else 0),
                style = gs(44, 48, 500, tnum = true), color = cs.primary,
            )
        }
        SyncProgress(if (planned) run.fraction else 0f, Modifier.padding(top = 12.dp), SyncProgressVariant.Large)
        if (planned) {
            Text(
                detailLine(run, remaining), Modifier.padding(top = 10.dp),
                style = rf(13, 18), color = cs.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            Modifier.padding(top = 14.dp).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val moves = method?.deletesAfterTransfer == true
            if (method == null || method.sendsFromPhone) {
                CountChip(
                    if (moves) Sym.MoveUp else Sym.ArrowUpward,
                    pluralStringResource(
                        if (moves) R.plurals.contenu_sent_then_deleted else R.plurals.contenu_sent,
                        run.sentFiles, formatCount(run.sentFiles),
                    ),
                )
            }
            if (method == null || method.receivesOnPhone) {
                CountChip(
                    if (moves) Sym.MoveDown else Sym.ArrowDownward,
                    pluralStringResource(
                        if (moves) R.plurals.contenu_received_then_deleted else R.plurals.contenu_received,
                        run.receivedFiles, formatCount(run.receivedFiles),
                    ),
                )
            }
            CountChip(null, pluralStringResource(R.plurals.contenu_conflicts, run.conflicts, run.conflicts))
            if (run.deletedFiles > 0) {
                CountChip(Sym.Delete, pluralStringResource(R.plurals.contenu_deleted, run.deletedFiles, formatCount(run.deletedFiles)))
            }
            if (run.errors > 0) {
                CountChip(Sym.Warning, pluralStringResource(R.plurals.dash_not_copied_short, run.errors, run.errors))
            }
        }
    }
}

@Composable
private fun detailLine(run: SyncRun, remaining: Duration?): String {
    val parts = buildList {
        add(pluralStringResource(R.plurals.contenu_progress_files, run.totalFiles, formatCount(run.doneFiles), formatCount(run.totalFiles)))
        if (!run.paused) {
            if (run.bytesPerSecond > 0) {
                add(stringResource(R.string.contenu_progress_rate, formatBytes(run.bytesPerSecond, oneDecimalBelow = 100.0)))
            }
            if (remaining != null) add(stringResource(R.string.contenu_progress_remaining, durationText(remaining)))
        }
    }
    return parts.joinToString(stringResource(R.string.contenu_separator))
}

/** « 1 min » (au moins une minute, arrondi au-dessus), « 1 h 5 min ». */
@Composable
private fun durationText(d: Duration): String {
    val minutes = ((d.seconds + 59) / 60).coerceAtLeast(1)
    return if (minutes < 60) stringResource(R.string.contenu_duration_minutes, minutes)
    else stringResource(R.string.contenu_duration_hours_minutes, minutes / 60, minutes % 60)
}

@Composable
private fun CountChip(icon: String?, text: String) {
    BadgeRow(cs.surfaceContainerLowest, height = 32.dp, padding = 12.dp) {
        if (icon != null) Symbol(icon, size = 16.dp, filled = true, tint = cs.onSurface, description = null)
        Text(text, style = rf(13, 18, 600), color = cs.onSurface, maxLines = 1)
    }
}
