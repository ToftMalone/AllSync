// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12
package com.allsync.ui.components

import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.allsync.R
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.SymbolsFilled
import com.allsync.ui.theme.SymbolsOutlined

/**
 * Ce que dit un lecteur d'écran pour une icône d'action (« Retour », « Fermer »…), ou null pour une icône décorative.
 * Les glyphes sont des ligatures : sans libellé, TalkBack lirait leur nom (« chevron_left »).
 */
@Composable
fun symbolLabel(name: String): String? = when (name) {
    Sym.ChevronLeft, Sym.ArrowBack, Sym.ArrowBackIos -> stringResource(R.string.a11y_back)
    Sym.Close -> stringResource(R.string.a11y_close)
    Sym.Home -> stringResource(R.string.a11y_home)
    Sym.Tune -> stringResource(R.string.a11y_settings)
    Sym.Edit -> stringResource(R.string.a11y_edit)
    Sym.MoreVert -> stringResource(R.string.a11y_more)
    Sym.Add -> stringResource(R.string.a11y_add)
    Sym.Search -> stringResource(R.string.a11y_search)
    Sym.Delete -> stringResource(R.string.a11y_delete)
    Sym.Refresh -> stringResource(R.string.a11y_refresh)
    Sym.Visibility -> stringResource(R.string.a11y_show_password)
    Sym.VisibilityOff -> stringResource(R.string.a11y_hide_password)
    else -> null
}

/**
 * Un glyphe Material Symbols Rounded tiré de la police variable embarquée. Un lecteur d'écran entend [description]
 * (par défaut l'action que représente l'icône), ou rien pour une icône décorative.
 *
 * Plein ou au trait, comme dans All Radio Tools :
 * - plein ([filled]) sur une forme ou une pastille de couleur (badges de stockage, vignettes de liste, ronds d'icône),
 *   dans un bouton plein ou tonal, une puce d'état, un bandeau d'erreur, et sur l'onglet actif du dock ;
 * - au trait partout ailleurs : onglets inactifs du dock, boutons d'en-tête, boutons au trait ou texte, icônes nues
 *   des lignes de liste, chevrons.
 * Graisse et grade sont ceux de la police (400, grade 0), sans réglage par icône.
 */
@Composable
fun Symbol(
    name: String,
    modifier: Modifier = Modifier,
    size: Dp = 24.dp,
    filled: Boolean = false,
    tint: Color = LocalContentColor.current,
    description: String? = symbolLabel(name),
) {
    val sp = with(LocalDensity.current) { size.toSp() }
    Text(
        text = name,
        modifier = modifier.clearAndSetSemantics { if (description != null) contentDescription = description },
        style = TextStyle(
            fontFamily = if (filled) SymbolsFilled else SymbolsOutlined,
            fontSize = sp,
            lineHeight = sp,
            color = tint,
            textAlign = TextAlign.Center,
        ),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        softWrap = false,
    )
}
