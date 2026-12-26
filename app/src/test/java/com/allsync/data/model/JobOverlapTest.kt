package com.allsync.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Quels jobs peuvent se supprimer des fichiers, et lesquels peuvent partager un dossier sans risque. */
class JobOverlapTest {
    private val storages = listOf(
        Storage(1, StorageType.PHONE, "Téléphone"),
        Storage(2, StorageType.SMB, "NAS", host = "nas.lan", share = "photos"),
        Storage(3, StorageType.SMB, "NAS bis", host = " NAS.lan", port = null, share = "\\Photos\\2026"),
        Storage(4, StorageType.SMB, "Autre partage", host = "nas.lan", share = "musique"),
        Storage(5, StorageType.SFTP, "Serveur", host = "pi", username = "a"),
        Storage(6, StorageType.SFTP, "Serveur bis", host = "pi", username = "b"),
        Storage(7, StorageType.SFTP, "Autre port", host = "pi", port = 2222),
    )

    private fun job(id: Long, method: SyncMethod, local: String, remote: String, storage: Long = 2, filters: Filters = Filters()) =
        Job(id, "job $id", remote = Endpoint(storage, remote), local = Endpoint(1, local), method = method, filters = filters)

    private fun found(a: Job, b: Job) = a.overlaps(listOf(a, b), storages).map { Triple(it.side, it.deletes, it.deleted) }

    /** Le scénario signalé : un miroir au-dessus du dossier où un autre job range des captures. */
    @Test
    fun `un miroir supprime ce qu'un autre job envoie dans son dossier`() {
        val photos = job(1, SyncMethod.SendMirror, "/DCIM/Camera", "/Photos")
        val screenshots = job(2, SyncMethod.SendThenDelete, "/Pictures/Screenshots", "/Photos/Captures")
        assertEquals(listOf(Triple(Side.Remote, false, true)), found(screenshots, photos))
        assertEquals(listOf(Triple(Side.Remote, true, false)), found(photos, screenshots))
        assertEquals("/Photos/Captures", photos.overlaps(listOf(screenshots), storages).single().folder.path)
        assertTrue("soi-même", photos.overlaps(listOf(photos), storages).isEmpty())
    }

    /** Du côté [side], les deux jobs dans le même dossier, l'autre dossier à part. */
    private fun together(side: Side, a: SyncMethod, b: SyncMethod): Pair<Boolean, Boolean>? {
        val jobs = listOf(a, b).mapIndexed { i, m ->
            if (side == Side.Remote) job(i + 1L, m, "/L$i", "/Commun") else job(i + 1L, m, "/Commun", "/R$i")
        }
        return found(jobs[0], jobs[1]).singleOrNull()?.let { it.second to it.third }
    }

    @Test
    fun `sans suppression possible du cote partage, rien n'est demande`() {
        for (side in Side.entries) for (a in SyncMethod.entries) for (b in SyncMethod.entries) {
            val result = together(side, a, b)
            val deletesThere = { m: SyncMethod ->
                when (m) {
                    SyncMethod.TwoWay -> true
                    SyncMethod.SendMirror, SyncMethod.ReceiveThenDelete -> side == Side.Remote
                    SyncMethod.ReceiveMirror, SyncMethod.SendThenDelete -> side == Side.Local
                    SyncMethod.SendOnly, SyncMethod.ReceiveOnly -> false
                }
            }
            if (!deletesThere(a) && !deletesThere(b)) assertEquals("$side $a $b", null, result)
            if (result != null) assertTrue("$side $a $b", (!result.first || deletesThere(a)) && (!result.second || deletesThere(b)))
        }
        assertEquals("deux copies de la même source", null, together(Side.Local, SyncMethod.SendMirror, SyncMethod.SendMirror))
        assertEquals("deux envois rangés ensemble", null, together(Side.Remote, SyncMethod.SendThenDelete, SyncMethod.SendOnly))
        // Les jobs des maquettes : Documents à double sens, et une sauvegarde du même dossier ailleurs.
        assertEquals(null, together(Side.Local, SyncMethod.TwoWay, SyncMethod.SendOnly))
        assertEquals(true to false, together(Side.Remote, SyncMethod.TwoWay, SyncMethod.SendOnly))
        assertEquals(true to true, together(Side.Local, SyncMethod.TwoWay, SyncMethod.TwoWay))
        assertEquals(true to false, together(Side.Local, SyncMethod.SendThenDelete, SyncMethod.SendOnly))
        assertEquals(true to false, together(Side.Local, SyncMethod.ReceiveMirror, SyncMethod.SendOnly))
    }

    @Test
    fun `le meme endroit sous deux stockages, avec la casse de ce stockage`() {
        fun shared(first: Pair<Long, String>, second: Pair<Long, String>) = found(
            job(1, SyncMethod.SendMirror, "/A", first.second, first.first), job(2, SyncMethod.SendOnly, "/B", second.second, second.first),
        ).isNotEmpty()
        assertTrue("même partage, base plus profonde", shared(2L to "/2026", 3L to "/"))
        assertTrue("SMB ignore la casse et la forme Unicode", shared(2L to "/\u00C9t\u00E9", 2L to "/e\u0301te\u0301/Mer"))
        assertEquals("un nom qui commence pareil", false, shared(2L to "/Photos", 2L to "/Photos2"))
        assertEquals("autre partage", false, shared(2L to "/", 4L to "/"))
        assertTrue("autre compte du même serveur", shared(5L to "/data", 6L to "/data/x"))
        assertEquals("SFTP distingue la casse", false, shared(5L to "/data", 6L to "/Data"))
        assertEquals("autre port", false, shared(5L to "/data", 7L to "/data"))
    }

    @Test
    fun `un sous-dossier exclu par le job du dessus n'est pas partage`() {
        val inside = job(2, SyncMethod.SendOnly, "/B", "/Photos/Captures/2026")
        fun mirror(f: Filters) = job(1, SyncMethod.SendMirror, "/A", "/Photos", filters = f)
        assertTrue(found(mirror(Filters(exclude = listOf("captures/"))), inside).isEmpty())
        assertTrue(found(mirror(Filters(exclude = listOf("*.tmp"))), inside).isNotEmpty())
        assertTrue(found(mirror(Filters(include = listOf("*.jpg"))), inside).isNotEmpty())
        // Les filtres du job du dessous ne changent rien au chemin qui y mène.
        assertTrue(found(mirror(Filters()), inside.copy(filters = Filters(exclude = listOf("Captures/")))).isNotEmpty())
    }

    @Test
    fun `un job a recreer ne compte pas`() {
        val old = job(1, SyncMethod.SendMirror, "/A", "/Photos").copy(invalidReason = JobInvalidReason.BothRemote)
        assertTrue(found(job(2, SyncMethod.SendOnly, "/B", "/Photos"), old).isEmpty())
    }
}
