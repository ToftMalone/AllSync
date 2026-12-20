package com.allsync.util

import androidx.annotation.StringRes
import com.allsync.R
import java.util.Locale

/**
 * L'article à mettre devant le nom d'un stockage dans une phrase (« Copie vers le NAS », « Racine du NAS »,
 * « Envoi vers Nextcloud »).
 *
 * La règle porte sur le nom que l'utilisateur a donné, pas sur le type : un nom commun prend son article, un nom propre
 * n'en prend pas.
 * - Le premier mot du nom (jusqu'à la première espace, casse ignorée) est cherché parmi les noms communs connus
 *   ([Masculine], [Feminine]) : « NAS », « Serveur », « Serveur FTP », « Cloud perso », « Téléphone » prennent « le »,
 *   « Box » prend « la ».
 * - Devant une voyelle ou un h, l'article s'élide (« l’Ordinateur », « de l’Ordinateur »).
 * - Tout autre nom est un nom propre, sans article : « Nextcloud », « NAS-MAISON », « Synology ».
 * Le nom reste écrit tel que l'utilisateur l'a saisi.
 *
 * Seules les phrases prennent l'article. Les libellés brefs (« NAS gagne », « NAS injoignable » dans l'Historique,
 * « Téléphone → NAS ») gardent le nom seul, comme les maquettes.
 */
enum class StorageArticle { Le, La, Elided, None }

/** Où se place le nom : complément (« vers le NAS »), début de phrase (« Le NAS… ») ou après « de » (« du NAS »). */
enum class NameForm { Plain, Capital, De }

private val Masculine = setOf("nas", "serveur", "cloud", "téléphone", "telephone", "disque", "pc", "mac", "ordinateur")
private val Feminine = setOf("box", "freebox", "livebox", "bbox")

fun storageArticle(name: String): StorageArticle {
    val word = name.trim().substringBefore(' ').lowercase(Locale.FRENCH)
    val article = when (word) {
        in Masculine -> StorageArticle.Le
        in Feminine -> StorageArticle.La
        else -> return StorageArticle.None
    }
    return if (word.first() in "aàâeéèêëiîïoôuùûyh") StorageArticle.Elided else article
}

/** Le gabarit (« le %1$s », « du %1$s »…) qui place [name] sous la [form] voulue. */
@StringRes
fun storageRefFormat(name: String, form: NameForm = NameForm.Plain): Int = when (form) {
    NameForm.Plain -> when (storageArticle(name)) {
        StorageArticle.Le -> R.string.storage_ref_le
        StorageArticle.La -> R.string.storage_ref_la
        StorageArticle.Elided -> R.string.storage_ref_elided
        StorageArticle.None -> R.string.storage_ref_none
    }
    NameForm.Capital -> when (storageArticle(name)) {
        StorageArticle.Le -> R.string.storage_ref_le_capital
        StorageArticle.La -> R.string.storage_ref_la_capital
        StorageArticle.Elided -> R.string.storage_ref_elided_capital
        StorageArticle.None -> R.string.storage_ref_none
    }
    NameForm.De -> when (storageArticle(name)) {
        StorageArticle.Le -> R.string.storage_ref_de_le
        StorageArticle.La -> R.string.storage_ref_de_la
        StorageArticle.Elided -> R.string.storage_ref_de_elided
        StorageArticle.None -> R.string.storage_ref_de_none
    }
}
