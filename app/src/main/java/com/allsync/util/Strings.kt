// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12
package com.allsync.util

import android.annotation.SuppressLint
import android.content.Context
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes

/**
 * Les textes de l'app, accessibles de partout (composables ou non) pour que les libellés construits dans la couche
 * données viennent aussi de strings.xml. L'application renseigne [context] au démarrage.
 */
// Seul le contexte de l'application est gardé : il vit aussi longtemps que le processus, rien ne fuit.
@SuppressLint("StaticFieldLeak")
object Res {
    @Volatile var context: Context? = null

    private fun requireContext(): Context = context ?: error("Res.context non initialisé")

    fun string(@StringRes id: Int, args: Array<out Any?>): String {
        val c = requireContext()
        return if (args.isEmpty()) c.getString(id) else c.getString(id, *args)
    }

    fun plural(@PluralsRes id: Int, count: Int, args: Array<out Any?>): String =
        requireContext().resources.getQuantityString(id, count, *args)
}

/** Un texte de l'app. */
fun S(@StringRes id: Int, vararg args: Any?): String = Res.string(id, args)

/** Un texte accordé avec [count] (« 0 conflit », « 2 conflits »). */
fun P(@PluralsRes id: Int, count: Int, vararg args: Any?): String = Res.plural(id, count, args)
