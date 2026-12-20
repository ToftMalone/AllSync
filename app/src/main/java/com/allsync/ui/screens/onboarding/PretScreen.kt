// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12
package com.allsync.ui.screens.onboarding

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.ui.components.storageRef
import com.allsync.ui.theme.AccentRoles
import com.allsync.data.model.Endpoint
import com.allsync.data.model.JobDraft
import com.allsync.data.model.SyncMode
import com.allsync.nav.Screen
import com.allsync.ui.components.BottomActions
import com.allsync.ui.components.PillButton
import com.allsync.ui.components.IconShape
import com.allsync.ui.components.ShapedIcon
import com.allsync.ui.components.toShape
import com.allsync.ui.components.Symbol
import com.allsync.ui.components.TextPillButton
import com.allsync.ui.components.groupShape
import com.allsync.ui.components.pop
import com.allsync.ui.components.rise
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.gs
import com.allsync.ui.theme.rf
import com.allsync.util.NameForm

/** Racine d'un stockage, point de départ des idées (le dossier exact se choisit dans Nouveau job). */
private const val ROOT = "/"

/**
 * Prêt (maquette `Pret.dc.html`) : [storageId] = stockage ajouté juste avant, null après « Passer ».
 *
 * - Avec un stockage : son nom dans le texte, et trois idées de premier job qui ouvrent Nouveau job 1 pré-rempli
 *   (SPEC 10.A, Q9).
 * - Sans stockage : « Tu pourras ajouter un stockage depuis l’onglet Stockages. » et pas d'idées (Q8).
 *
 * « Créer un job vide » → Nouveau job 1 vide ; « Aller à l’accueil » → Accueil. Les deux terminent l'accueil.
 */
@Composable
fun PretScreen(storageId: Long?, vm: MainViewModel, flow: OnboardingFlow) {
    val storages by vm.repository.storages.collectAsStateWithLifecycle()
    val storage = storageId?.let { id -> storages.firstOrNull { it.id == id } }
    val phoneId = storages.firstOrNull { it.isPhone }?.id

    fun start(draft: JobDraft) {
        vm.startDraft(draft)
        flow.finish(Screen.Nouveau1())
    }

    Box(Modifier.fillMaxSize()) {
        OnboardingColumn(top = 24.dp, bottomSpace = TwoButtonsSpace) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                ShapedIcon(
                    Sym.Check, IconShape.Burst.toShape(112.dp), 112.dp, cs.primary, cs.onPrimary, 48.dp,
                    Modifier.pop(), spinMs = 30_000,
                )
                Text(
                    stringResource(R.string.onb_ready_title),
                    Modifier.padding(top = 20.dp).semantics { heading() },
                    style = gs(30, 36, 500), color = cs.onSurface, textAlign = TextAlign.Center,
                )
                Text(
                    if (storage != null) stringResource(R.string.onb_ready_body, storageRef(storage.name, NameForm.Capital))
                    else stringResource(R.string.onb_ready_body_no_storage),
                    Modifier.padding(top = 6.dp),
                    style = rf(15, 22), color = cs.onSurfaceVariant, textAlign = TextAlign.Center,
                )
            }

            if (storage != null && phoneId != null) {
                val name = storage.name
                val colors = AllSyncTheme.storage
                SectionLabel(
                    stringResource(R.string.onb_ready_ideas),
                    Modifier.padding(start = 4.dp, end = 4.dp, top = 28.dp),
                )
                val photosJob = stringResource(R.string.onb_idea_photos_job)
                val documentsJob = stringResource(R.string.onb_idea_documents_job)
                val musicJob = stringResource(R.string.onb_idea_music_job)
                Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    IdeaRow(
                        0, colors.phone, Sym.Image, RoundedCornerShape(15.dp), angle = -10f, iconSize = 24.dp,
                        title = stringResource(R.string.onb_idea_photos),
                        subtitle = stringResource(R.string.onb_idea_photos_sub, name),
                    ) {
                        start(
                            JobDraft(
                                name = photosJob,
                                source = Endpoint(phoneId, "/DCIM/Camera"),
                                destination = Endpoint(storage.id, ROOT),
                                mode = SyncMode.Sauvegarde,
                            ),
                        )
                    }
                    IdeaRow(
                        1, colors.webdav, Sym.Description, CircleShape, iconSize = 24.dp,
                        title = stringResource(R.string.onb_idea_documents),
                        subtitle = stringResource(R.string.onb_idea_documents_sub, name),
                    ) {
                        start(
                            JobDraft(
                                name = documentsJob,
                                source = Endpoint(phoneId, "/Documents"),
                                destination = Endpoint(storage.id, ROOT),
                                mode = SyncMode.Bidirectionnel,
                            ),
                        )
                    }
                    IdeaRow(
                        2, colors.sftp, Sym.MusicNote, IconShape.Clover.toShape(44.dp), iconSize = 20.dp,
                        title = stringResource(R.string.onb_idea_music),
                        subtitle = stringResource(R.string.onb_idea_music_sub, name),
                    ) {
                        start(
                            JobDraft(
                                name = musicJob,
                                source = Endpoint(storage.id, ROOT),
                                destination = Endpoint(phoneId, "/Music"),
                                mode = SyncMode.Miroir,
                            ),
                        )
                    }
                }
            }
        }
        BottomActions(Modifier.align(Alignment.BottomCenter)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton(
                    stringResource(R.string.onb_ready_empty_job), onClick = { start(JobDraft()) },
                    modifier = Modifier.fillMaxWidth(), icon = Sym.Add, cta = true,
                )
                TextPillButton(
                    stringResource(R.string.onb_ready_home), onClick = { flow.finish() },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/**
 * Une idée de premier job : 72 dp, padding 0 14, écart 14, aux couleurs d'un rôle (container / onContainer), groupe
 * 28 / 8 ; badge 44 fixe (forme `accent`, icône `onAccent`), titre 15/20/600, sous-titre 12/16, chevron 20.
 */
@Composable
private fun IdeaRow(
    index: Int,
    roles: AccentRoles,
    icon: String,
    shape: Shape,
    angle: Float = 0f,
    iconSize: Dp,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    CompositionLocalProvider(LocalContentColor provides roles.onContainer) {
        Row(
            Modifier
                .rise(index)
                .fillMaxWidth()
                .height(72.dp)
                .clip(groupShape(index, IDEAS, outer = 28.dp, inner = 8.dp))
                .background(roles.container)
                .clickable(role = Role.Button, onClick = onClick)
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            ShapedIcon(icon, shape, 44.dp, roles.accent, roles.onAccent, iconSize, angle = angle)
            Column(Modifier.weight(1f)) {
                Text(title, style = rf(15, 20, 600), color = roles.onContainer, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(subtitle, style = rf(12, 16), color = roles.onContainer, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Symbol(Sym.ChevronRight, size = 20.dp, tint = roles.onContainer, description = null)
        }
    }
}

private const val IDEAS = 3
