package com.allsync.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.allsync.R
import com.allsync.ui.theme.Motion
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf

/** Les deux tailles de champ des maquettes. */
enum class FieldSize(
    internal val height: Dp,
    internal val radius: Dp,
    internal val padding: Dp,
    internal val labelGap: Dp,
    internal val textSize: Int,
    internal val textWeight: Int,
) {
    /** Nom du job (Nouveau job 1) : 56 dp, rayon 20, padding 20, texte 17/500, 6 dp sous le libellé. */
    Large(56.dp, 20.dp, 20.dp, 6.dp, 17, 500),

    /** Formulaire d'un stockage : 52 dp, rayon 16, padding 16, texte 16, 4 dp sous le libellé. */
    Compact(52.dp, 16.dp, 16.dp, 4.dp, 16, 400),
}

/** Libellé posé au-dessus d'un champ : 13/20/600 `onSurfaceVariant`. */
@Composable
fun FieldLabel(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, style = rf(13, 20, 600), color = cs.onSurfaceVariant)
}

/**
 * Champ de saisie « plein » des maquettes (pas d'OutlinedTextField M3) : fond `surfaceContainerHigh`, sans bord au
 * repos, bord 2 dp `primary` quand il a le focus (fondu de 200 ms), libellé [label] au-dessus. [trailing] se place
 * au bout du champ, dans une zone de 48 dp à 4 dp du bord (l'œil du mot de passe). [containerColor] : un autre fond
 * quand le champ est posé sur `surfaceContainerHigh` (dans un dialogue).
 */
@Composable
fun FilledField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    size: FieldSize = FieldSize.Compact,
    placeholder: String? = null,
    enabled: Boolean = true,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    trailing: (@Composable () -> Unit)? = null,
    containerColor: Color = cs.surfaceContainerHigh,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val shape = RoundedCornerShape(size.radius)
    val edge by animateColorAsState(
        if (focused) cs.primary else cs.primary.copy(alpha = 0f),
        tween(200, easing = Motion.Emphasized), label = "fieldEdge",
    )
    val style = rf(size.textSize, size.textSize + 6, size.textWeight).copy(color = cs.onSurface)
    Column(modifier) {
        if (label != null) FieldLabel(label, Modifier.padding(bottom = size.labelGap))
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier
                .fillMaxWidth()
                .height(size.height)
                .then(if (label != null) Modifier.semantics { contentDescription = label } else Modifier),
            enabled = enabled,
            textStyle = style,
            singleLine = true,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            visualTransformation = visualTransformation,
            interactionSource = interaction,
            cursorBrush = SolidColor(cs.primary),
            decorationBox = { inner ->
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(size.height)
                        .clip(shape)
                        .background(containerColor)
                        .border(2.dp, edge, shape),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Box(
                        Modifier.fillMaxWidth()
                            .padding(start = size.padding, end = if (trailing != null) 56.dp else size.padding),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (value.isEmpty() && placeholder != null) {
                            Text(placeholder, style = style, color = cs.onSurfaceVariant, maxLines = 1)
                        }
                        inner()
                    }
                    if (trailing != null) {
                        Box(Modifier.align(Alignment.CenterEnd).padding(end = 4.dp)) { trailing() }
                    }
                }
            },
        )
    }
}

/**
 * Champ de mot de passe (Ajouter un stockage) : un [FilledField] compact masqué, avec au bout l'œil 48 dp
 * (`visibility` / `visibility_off` 20 `onSurfaceVariant`) qui affiche ou masque le texte.
 */
@Composable
fun PasswordField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    placeholder: String? = null,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
) {
    var shown by rememberSaveable { mutableStateOf(false) }
    FilledField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        label = label,
        size = FieldSize.Compact,
        placeholder = placeholder,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        keyboardActions = keyboardActions,
        visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
        trailing = {
            IconCircleButton(
                if (shown) Sym.VisibilityOff else Sym.Visibility,
                onClick = { shown = !shown },
                bg = Color.Transparent,
                tint = cs.onSurfaceVariant,
                iconSize = 20.dp,
                label = stringResource(if (shown) R.string.a11y_hide_password else R.string.a11y_show_password),
            )
        },
    )
}
