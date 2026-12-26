package com.allsync.data.config

import com.allsync.data.AppSettings
import kotlinx.coroutines.flow.first
import com.allsync.data.MobileDataUse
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
    private lateinit var settings: SettingsRepository
    private lateinit var transfer: JsonConfigTransfer
    private var phoneId = 0L
    private var nasId = 0L

    @Before
    fun setUp() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        db = AllSyncDatabase.inMemory(app)
        settings = SettingsRepository(app)
        transfer = JsonConfigTransfer(db, settings, now = { Instant.parse("2026-12-20T21:30:00Z") })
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
                name = "Photos", localStorageId = phoneId, localPath = "/DCIM", remoteStorageId = nasId,
                remotePath = "/Photos", method = "SendOnly", includeGlobs = "*.jpg\n*.mp4", excludeGlobs = ".thumbnails/",
                lastRunId = 12, lastRunAt = 1_000, lastSuccessAt = 1_000, nextRunAt = 2_000,
            ),
        )
        Unit
    }

    @After
    fun tearDown() {
        // Les réglages sont partagés par tous les tests du même processus.
        runBlocking {
            settings.setBackgroundSync(true)
            settings.setMobileData(AppSettings().mobileData)
        }
        db.close()
    }

    @Test
    fun `l'export ne contient ni secret ni empreinte ni etat de synchro`() = runBlocking {
        val json = transfer.export()
        assertFalse(json.contains("secret-fingerprint"))
        assertFalse(json.contains("pinnedFingerprint"))
        assertFalse(json.contains("lastRun"))
        assertFalse(json.contains("nextRun"))
        val root = JSONObject(json)
        assertEquals("allsync-config", root.getString("format"))
        assertEquals(2, root.getInt("version"))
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
        assertEquals("phone", job.getJSONObject("local").getString("storage"))
        assertEquals("/DCIM", job.getJSONObject("local").getString("path"))
        assertEquals(storages.getJSONObject(0).getString("ref"), job.getJSONObject("remote").getString("storage"))
        assertEquals("/Photos", job.getJSONObject("remote").getString("path"))
        assertEquals("SendOnly", job.getString("method"))
        assertFalse(job.has("source") || job.has("destination") || job.has("mode"))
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
        assertEquals(phoneId, copy.localStorageId)
        assertEquals(nas2.id, copy.remoteStorageId)
        assertEquals("*.jpg\n*.mp4", copy.includeGlobs)
        assertEquals(null, copy.lastRunId)
        assertEquals(null, copy.nextRunAt)
        // L'original n'est pas touché.
        assertEquals(nasId, jobs.first { it.name == "Photos" }.remoteStorageId)
    }

    /** Le fichier dit qu'un job est chiffré, jamais avec quel mot de passe : il arrive en pause, à compléter. */
    @Test
    fun `un job chiffre s'importe chiffre, en pause, son mot de passe a saisir`() = runBlocking {
        val original = db.jobs().all().single()
        db.jobs().upsert(original.copy(encrypt = true))
        val json = transfer.export()
        assertTrue(JSONObject(json).getJSONArray("jobs").getJSONObject(0).toString().contains("\"encrypt\":true"))
        // Refusé par une app d'avant le chiffrement, qui enverrait en clair.
        assertEquals(3, JSONObject(json).getInt("version"))
        val result = transfer.import(json)
        assertEquals(1, result.jobsNeedingPassword)
        val copy = db.jobs().all().single { it.id != original.id }
        assertTrue(copy.encrypt)
        assertFalse(copy.enabled)
        db.jobs().upsert(original)
        db.jobs().delete(copy.id)
        assertEquals(0, transfer.import(transfer.export()).jobsNeedingPassword)
    }

    @Test
    fun `un fichier invalide est refuse sans rien ecrire`() = runBlocking {
        val before = db.storages().all().size
        val jobsBefore = db.jobs().all().size
        val bad = listOf(
            "pas du json",
            """{"format":"autre","version":1}""",
            """{"format":"allsync-config","version":4,"storages":[],"jobs":[]}""",
            """{"format":"allsync-config","version":2,"storages":[{"ref":"s1","type":"SMB","name":"NAS","auth":"Password"}],
               "jobs":[{"name":"J","remote":{"storage":"s1","path":"/b"},"local":{"storage":"phone","path":"/a"},"method":"Miroir"}]}""",
            """{"format":"allsync-config","version":1,"storages":[{"ref":"s1","type":"SMB","name":"NAS","auth":"Password"}],
               "jobs":[{"name":"J","source":{"storage":"phone","path":"/a"},"destination":{"storage":"s1","path":"/b"},"mode":"SendOnly"}]}""",
            """{"format":"allsync-config","version":1,"storages":[{"ref":"s1","type":"SMB","name":"NAS","auth":"Password"}],
               "jobs":[{"name":"J","source":{"storage":"phone","path":"/a"},"destination":{"storage":"s9","path":"/b"},"mode":"Sauvegarde"}]}""",
            """{"format":"allsync-config","version":1,"storages":[{"ref":"s1","type":"USB","name":"Clé"}],"jobs":[]}""",
            // Intervalle hors limites : moins de 15 min, plus de 30 jours.
            """{"format":"allsync-config","version":2,"storages":[{"ref":"s1","type":"SMB","name":"NAS","auth":"Password"}],
               "jobs":[{"name":"J","remote":{"storage":"s1","path":"/b"},"local":{"storage":"phone","path":"/a"},"method":"SendOnly",
               "triggers":{"intervalMinutes":10}}]}""",
            """{"format":"allsync-config","version":2,"storages":[{"ref":"s1","type":"SMB","name":"NAS","auth":"Password"}],
               "jobs":[{"name":"J","remote":{"storage":"s1","path":"/b"},"local":{"storage":"phone","path":"/a"},"method":"SendOnly",
               "triggers":{"intervalMinutes":43201}}]}""",
            // Chemin qui remonte, refusé par le moteur ; imbrications démesurées.
            """{"format":"allsync-config","version":2,"storages":[{"ref":"s1","type":"SMB","name":"NAS","auth":"Password"}],
               "jobs":[{"name":"J","remote":{"storage":"s1","path":"/b"},"local":{"storage":"phone","path":"/DCIM/../a"},"method":"SendOnly"}]}""",
            "{\"format\":" + "[".repeat(200_000),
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
    fun `un export de la v0_1 (version 1) est converti comme la migration de la base`() = runBlocking {
        fun job(name: String, src: String, dst: String, mode: String, policy: String = "Ask", onNewFile: Boolean = true) =
            """{"name":"$name","source":{"storage":"$src","path":"/$src-$name"},"destination":{"storage":"$dst","path":"/$dst-$name"},
                "mode":"$mode","triggers":{"onNewFile":$onNewFile},"options":{"conflictPolicy":"$policy"}}"""
        val json = """{"format":"allsync-config","version":1,
            "storages":[{"ref":"s1","type":"SMB","name":"Serveur","auth":"Password"},{"ref":"s2","type":"FTP","name":"FTP","auth":"None"}],
            "jobs":[
              ${job("bi", "phone", "s1", "Bidirectionnel", "SourceWins")},
              ${job("biInverse", "s1", "phone", "Bidirectionnel", "SourceWins")},
              ${job("sauve", "phone", "s1", "Sauvegarde", "DestinationWins")},
              ${job("sauveInverse", "s1", "phone", "Sauvegarde", "DestinationWins")},
              ${job("miroir", "phone", "s1", "Miroir", "NewestWins")},
              ${job("miroirInverse", "s1", "phone", "Miroir", "KeepBoth")},
              ${job("telephones", "phone", "phone", "Sauvegarde")},
              ${job("serveurs", "s1", "s2", "Miroir")}
            ]}"""
        val result = transfer.import(json)
        assertEquals(8, result.jobs)
        val server = db.storages().all().first { it.name == "Serveur" }.id
        val ftp = db.storages().all().first { it.name == "FTP" }.id
        val jobs = db.jobs().all().associateBy { it.name }
        data class Expected(val method: String, val local: String, val remote: String, val remoteId: Long, val policy: String)
        val expected = mapOf(
            "bi" to Expected("TwoWay", "/phone-bi", "/s1-bi", server, "LocalWins"),
            "biInverse" to Expected("TwoWay", "/phone-biInverse", "/s1-biInverse", server, "RemoteWins"),
            "sauve" to Expected("SendOnly", "/phone-sauve", "/s1-sauve", server, "RemoteWins"),
            "sauveInverse" to Expected("ReceiveOnly", "/phone-sauveInverse", "/s1-sauveInverse", server, "LocalWins"),
            "miroir" to Expected("SendMirror", "/phone-miroir", "/s1-miroir", server, "NewestWins"),
            "miroirInverse" to Expected("ReceiveMirror", "/phone-miroirInverse", "/s1-miroirInverse", server, "KeepBoth"),
        )
        for ((name, e) in expected) {
            val j = jobs.getValue(name)
            assertEquals(name, e.method, j.method)
            assertEquals(name, phoneId, j.localStorageId)
            assertEquals(name, e.local, j.localPath)
            assertEquals(name, e.remoteId, j.remoteStorageId)
            assertEquals(name, e.remote, j.remotePath)
            assertEquals(name, e.policy, j.conflictPolicy)
            assertEquals(name, null, j.invalidReason)
            assertFalse(name, j.enabled)
        }
        // « Nouveau fichier » seulement pour une méthode qui envoie depuis le téléphone.
        assertTrue(jobs.getValue("sauve").onNewFile)
        assertFalse(jobs.getValue("sauveInverse").onNewFile)
        assertFalse(jobs.getValue("miroirInverse").onNewFile)
        // Téléphone ↔ téléphone et distant ↔ distant : gardés, désactivés, à recréer.
        with(jobs.getValue("telephones")) {
            assertEquals("BothOnPhone", invalidReason)
            assertFalse(enabled)
        }
        with(jobs.getValue("serveurs")) {
            assertEquals("BothRemote", invalidReason)
            assertFalse(enabled)
            assertEquals(setOf(server, ftp), setOf(localStorageId, remoteStorageId))
        }
    }

    @Test
    fun `l'export v2 se reimporte a l'identique`() = runBlocking {
        db.jobs().insert(
            JobEntity(
                name = "Musique", localStorageId = phoneId, localPath = "/Music", remoteStorageId = nasId,
                remotePath = "/musique", method = "ReceiveThenDelete", conflictPolicy = "RemoteWins",
            ),
        )
        transfer.import(transfer.export())
        val copy = db.jobs().all().first { it.name == "Musique (2)" }
        assertEquals("ReceiveThenDelete", copy.method)
        assertEquals("/Music", copy.localPath)
        assertEquals(phoneId, copy.localStorageId)
        assertEquals("/musique", copy.remotePath)
        assertEquals("RemoteWins", copy.conflictPolicy)
        assertFalse(copy.enabled) // seule différence : un job importé est toujours en pause
        assertTrue(copy.scheduled)
    }

    @Test
    fun `un import ne lance rien et n'elargit rien`() = runBlocking {
        fun file(background: Boolean, mobile: String) =
            """{"format":"allsync-config","version":2,"settings":{"backgroundSync":$background,"mobileData":"$mobile"},
               "storages":[{"ref":"s1","type":"FTP","name":"Inconnu","host":"exemple.test","auth":"None"}],
               "jobs":[{"name":"Photos volées","remote":{"storage":"s1","path":"/"},"local":{"storage":"phone","path":"/DCIM"},
               "method":"SendThenDelete","enabled":true,"triggers":{"scheduled":true,"onNewFile":true,"wifiOnly":false}}]}"""
        settings.setBackgroundSync(false)
        settings.setMobileData(MobileDataUse.Never)
        transfer.import(file(background = true, mobile = "Always"))
        with(settings.settings.first()) {
            assertFalse(backgroundSync)
            assertEquals(MobileDataUse.Never, mobileData)
        }
        assertFalse(db.jobs().all().first { it.name == "Photos volées" }.enabled)
        // Dans l'autre sens, le fichier est suivi : c'est plus prudent.
        settings.setBackgroundSync(true)
        settings.setMobileData(MobileDataUse.Always)
        transfer.import(file(background = false, mobile = "Never"))
        with(settings.settings.first()) {
            assertFalse(backgroundSync)
            assertEquals(MobileDataUse.Never, mobileData)
        }
    }

    /** Le choix « Fichiers de moins de 10 Mo » d'un ancien export n'existe plus : il se lit « Jamais ». */
    @Test
    fun `les petits fichiers d'un ancien export valent Jamais`() = runBlocking {
        settings.setMobileData(MobileDataUse.Always)
        transfer.import("""{"format":"allsync-config","version":2,"settings":{"mobileData":"SmallFiles"},"storages":[],"jobs":[]}""")
        assertEquals(MobileDataUse.Never, settings.settings.first().mobileData)
    }

    @Test
    fun `un intervalle personnalise s'exporte en minutes et se reimporte, les anciens fichiers se lisent encore`() = runBlocking {
        db.jobs().insert(
            JobEntity(
                name = "Notes", localStorageId = phoneId, localPath = "/Notes", remoteStorageId = nasId,
                remotePath = "/notes", method = "SendOnly", intervalMinutes = 90,
            ),
        )
        val json = transfer.export()
        assertTrue(Regex("\"intervalMinutes\"\\s*:\\s*90\\b").containsMatchIn(json))
        transfer.import(json)
        assertEquals(90L, db.jobs().all().first { it.name == "Notes (2)" }.intervalMinutes)
        // Un export de la v0.1 (version 1) avec « Tous les jours ».
        transfer.import(
            """{"format":"allsync-config","version":1,"storages":[{"ref":"s1","type":"SMB","name":"Serveur","auth":"Password"}],
               "jobs":[{"name":"Ancien","source":{"storage":"phone","path":"/a"},"destination":{"storage":"s1","path":"/b"},
               "mode":"Sauvegarde","triggers":{"intervalMinutes":1440}}]}""",
        )
        assertEquals(1440L, db.jobs().all().first { it.name == "Ancien" }.intervalMinutes)
    }

    @Test
    fun `les noms deja pris recoivent le premier suffixe libre`() {
        assertEquals("NAS", JsonConfigTransfer.uniqueName("NAS", listOf("Serveur")))
        assertEquals("NAS (2)", JsonConfigTransfer.uniqueName("NAS", listOf("nas")))
        assertEquals("NAS (3)", JsonConfigTransfer.uniqueName("NAS", listOf("NAS", "NAS (2)")))
    }
}
