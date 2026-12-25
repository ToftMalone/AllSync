package com.allsync.ui.components

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.union
import androidx.compose.runtime.Composable

/**
 * Ce que prennent la barre de navigation à 3 boutons et l'encoche de l'appareil photo sur les côtés de l'écran, en
 * paysage. Rien en portrait. À ajouter aux marges de 16 dp du contenu, pas à la racine : la transformation de conteneur
 * se calcule sur l'écran entier.
 */
val SideInsets: WindowInsets
    @Composable get() = WindowInsets.navigationBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Horizontal)
