package com.allsync.util

import com.allsync.R
import org.junit.Assert.assertEquals
import org.junit.Test

class StorageArticleTest {
    @Test
    fun `noms communs avec article`() {
        assertEquals(StorageArticle.Le, storageArticle("NAS"))
        assertEquals(StorageArticle.Le, storageArticle("Serveur"))
        assertEquals(StorageArticle.Le, storageArticle("Serveur FTP"))
        assertEquals(StorageArticle.Le, storageArticle("Cloud perso"))
        assertEquals(StorageArticle.Le, storageArticle("Téléphone"))
        assertEquals(StorageArticle.La, storageArticle("Box"))
        assertEquals(StorageArticle.Elided, storageArticle("Ordinateur du salon"))
    }

    @Test
    fun `noms propres sans article`() {
        assertEquals(StorageArticle.None, storageArticle("Nextcloud"))
        assertEquals(StorageArticle.None, storageArticle("NAS-MAISON"))
        assertEquals(StorageArticle.None, storageArticle("Synology"))
    }

    @Test
    fun `gabarit selon la place du nom`() {
        assertEquals(R.string.storage_ref_le, storageRefFormat("NAS"))
        assertEquals(R.string.storage_ref_de_le, storageRefFormat("NAS", NameForm.De))
        assertEquals(R.string.storage_ref_le_capital, storageRefFormat("NAS", NameForm.Capital))
        assertEquals(R.string.storage_ref_none, storageRefFormat("Nextcloud", NameForm.Capital))
        assertEquals(R.string.storage_ref_de_none, storageRefFormat("Nextcloud", NameForm.De))
        assertEquals(R.string.storage_ref_de_elided, storageRefFormat("Ordinateur", NameForm.De))
    }
}
