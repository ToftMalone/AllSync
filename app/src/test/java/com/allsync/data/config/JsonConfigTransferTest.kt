package com.allsync.data.config

import android.app.Application
import com.allsync.data.SettingsRepository
import com.allsync.data.db.AllSyncDatabase
import com.allsync.data.db.JobEntity
import com.allsync.data.db.StorageEntity
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageType
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Export / import JSON de la configuration (docs/spec/etape2.md §10.2) sur une base Room en mémoire. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class JsonConfigTransferTest {
    private lateinit var db: AllSyncDatabase
    private lateinit var transfer: JsonConfigTransfer
    private var phoneId = 0L
    private var nasId = 0L

    @Before
    fun setUp() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        db = AllSyncDatabase.inMemory(app)
        transfer = JsonConfigTransfer(db, SettingsRepository(app), now = { Instant.parse("2026-12-20T21:30:00Z") })
        phoneId = db.storages().insert(StorageEntity(type = StorageType.PHONE.name, name = "Téléphone", auth = StorageAuth.None.name))
        nasId = db.storages().insert(
            StorageEntity(
                type = StorageType.SFTP.name, name = "NAS", host = "nas.local", port = 22, username = "thomas",
                auth = StorageAuth.Password.name, pinnedFingerprint = "SHA256:secret-fingerprint", position = 1,
            ),
        )
        db.storages().insert(
            StorageEntity(type = StorageType.FTP.name, name = "Boîte", host = "box.local", port = 21, auth = StorageAuth.None.name, position = 2),
        )
        db.jobs().insert(
            JobEntity(
                name = "Photos", sourceStorageId = phoneId, sourcePath = "/DCIM", destinationStorageId = nasId,
                destinationPath = "/Photos", mode = "Sauvegarde", includeGlobs = "*.jpg\n*.mp4", excludeGlobs = ".thumbnails/",
                lastRunId = 12, lastRunAt = 1_000, lastSuccessAt = 1_000, nextRunAt = 2_000,
            ),
        )
        Unit
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `l'export ne contient ni secret ni empreinte ni etat de synchro`() = runBlocking {
        val json = transfer.export()
        assertFalse(json.contains("secret-fingerprint"))
        assertFalse(json.contains("pinnedFingerprint"))
        assertFalse(json.contains("lastRun"))
        assertFalse(json.contains("nextRun"))
        val root = JSONObject(json)
        assertEquals("allsync-config", root.getString("format"))
        assertEquals(1, root.getInt("version"))
        assertEquals("2026-12-20T21:30:00Z", root.getString("exportedAt"))
        val storages = root.getJSONArray("storages")
        // Le téléphone n'est pas exporté : les jobs le désignent par « phone ».
        assertEquals(2, storages.length())
        for (i in 0 until storages.length()) {
            val keys = storages.getJSONObject(i).keys().asSequence().toSet()
            assertFalse(keys.any { it.contains("password", ignoreCase = true) || it.contains("key", ignoreCase = true) })
            assertFalse("status" in keys || "freeBytes" in keys || "lastSeenAt" in keys)
        }
        val job = root.getJSONArray("jobs").getJSONObject(0)
        assertEquals("phone", job.getJSONObject("source").getString("storage"))
        assertEquals(storages.getJSONObject(0).getString("ref"), job.getJSONObject("destination").getString("storage"))
        assertEquals(2, job.getJSONObject("filters").getJSONArray("include").length())
    }

    @Test
    fun `l'import ajoute, suffixe les doublons et liste les secrets a saisir`() = runBlocking {
        val json = transfer.export()
        val result = transfer.import(json)
        assertEquals(2, result.storages)
        assertEquals(1, result.jobs)

        val storages = db.storages().all()
        assertEquals(5, storages.size)
        val names = storages.map { it.name }
        assertTrue("NAS (2)" in names)
        assertTrue("Boîte (2)" in names)
        val nas2 = storages.first { it.name == "NAS (2)" }
        // Ni empreinte ni état repris : le nouveau stockage repart de zéro.
        assertEquals(null, nas2.pinnedFingerprint)
        assertEquals("Unknown", nas2.status)
        // Le NAS demande un mot de passe ; le FTP anonyme, non.
        assertEquals(listOf(nas2.id), result.storagesNeedingSecret)

        val jobs = db.jobs().all()
        assertEquals(2, jobs.size)
        val copy = jobs.first { it.name == "Photos (2)" }
        assertEquals(phoneId, copy.sourceStorageId)
        assertEquals(nas2.id, copy.destinationStorageId)
        assertEquals("*.jpg\n*.mp4", copy.includeGlobs)
        assertEquals(null, copy.lastRunId)
        assertEquals(null, copy.nextRunAt)
        // L'original n'est pas touché.
        assertEquals(nasId, jobs.first { it.name == "Photos" }.destinationStorageId)
    }

    @Test
    fun `un fichier invalide est refuse sans rien ecrire`() = runBlocking {
        val before = db.storages().all().size
        val jobsBefore = db.jobs().all().size
        val bad = listOf(
            "pas du json",
            """{"format":"autre","version":1}""",
            """{"format":"allsync-config","version":2,"storages":[],"jobs":[]}""",
            """{"format":"allsync-config","version":1,"storages":[{"ref":"s1","type":"SMB","name":"NAS","auth":"Password"}],
               "jobs":[{"name":"J","source":{"storage":"phone","path":"/a"},"destination":{"storage":"s9","path":"/b"},"mode":"Sauvegarde"}]}""",
            """{"format":"allsync-config","version":1,"storages":[{"ref":"s1","type":"USB","name":"Clé"}],"jobs":[]}""",
            // Réglage illisible : refusé avant d'écrire le stockage et le job (sinon un nouvel essai les doublerait).
            """{"format":"allsync-config","version":1,"settings":{"dynamicColor":"oui"},
               "storages":[{"ref":"s1","type":"SMB","name":"NAS","auth":"Password"}],
               "jobs":[{"name":"J","source":{"storage":"phone","path":"/a"},"destination":{"storage":"s1","path":"/b"},"mode":"Sauvegarde"}]}""",
        )
        for (json in bad) {
            try {
                transfer.import(json)
                fail("Accepté à tort : $json")
            } catch (_: ConfigFormatException) {
            }
        }
        assertEquals(before, db.storages().all().size)
        assertEquals(jobsBefore, db.jobs().all().size)
    }

    @Test
    fun `les noms deja pris recoivent le premier suffixe libre`() {
        assertEquals("NAS", JsonConfigTransfer.uniqueName("NAS", listOf("Serveur")))
        assertEquals("NAS (2)", JsonConfigTransfer.uniqueName("NAS", listOf("nas")))
        assertEquals("NAS (3)", JsonConfigTransfer.uniqueName("NAS", listOf("NAS", "NAS (2)")))
    }
}
