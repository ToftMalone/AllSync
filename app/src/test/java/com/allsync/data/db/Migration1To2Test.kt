package com.allsync.data.db

import android.app.Application
import androidx.room3.Room
import androidx.room3.testing.MigrationTestHelper
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.sqlite.execSQL
import androidx.test.platform.app.InstrumentationRegistry
import com.allsync.data.model.ConflictChoice
import com.allsync.data.model.ConflictPolicy
import com.allsync.data.model.JobInvalidReason
import com.allsync.data.model.SyncInterval
import com.allsync.data.model.SyncMethod
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Migration Room 1 → 2 (docs/spec/etape2.md §3.8) : une base v0.1 remplie à la main avec le schéma exporté
 * `1.json`, migrée, validée contre `2.json`, puis relue par Room comme le fera l'app.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class Migration1To2Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val file: File by lazy { app.getDatabasePath("migration-test.db") }

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        RuntimeEnvironment.getApplication().getDatabasePath("migration-test.db"),
        AndroidSQLiteDriver(),
        AllSyncDatabase::class,
    )

    @Before
    fun clean() {
        file.parentFile?.mkdirs()
        file.delete()
    }

    // ---- Remplissage v1 -----------------------------------------------------------------------------------------

    private fun SQLiteConnection.storage(id: Long, type: String) = execSQL(
        """INSERT INTO storages (id, type, name, secure, implicit_tls, passive_mode, auth, status, position, created_at)
           VALUES ($id, '$type', 'S$id', 0, 0, 1, 'None', 'Online', $id, 0)""",
    )

    private fun SQLiteConnection.job(
        id: Long, src: Long, srcPath: String, dst: Long, dstPath: String, mode: String, policy: String = "Ask",
        interval: Long = 60,
    ) =
        execSQL(
            """INSERT INTO jobs (id, name, source_storage_id, source_path, destination_storage_id, destination_path, mode,
                 enabled, scheduled, interval_minutes, wifi_only, charging_only, on_new_file, include_globs, exclude_globs,
                 conflict_policy, keep_versions, compare_by_hash, notify_when, position, created_at, next_run_at)
               VALUES ($id, 'J$id', $src, '$srcPath', $dst, '$dstPath', '$mode', 1, 1, $interval, 1, 0, 0, '', '', '$policy', 5, 0,
                 'OnError', $id, 0, 5000)""",
        )

    private fun SQLiteConnection.state(job: Long, key: String) = execSQL(
        """INSERT INTO job_file_state (job_id, key, path, is_directory, src_size, src_modified, src_hash, src_etag,
             dst_size, dst_modified, dst_hash, dst_etag, synced_at)
           VALUES ($job, '$key', '$key', 0, 10, 100, 'hash-src', 'etag-src', 20, 200, 'hash-dst', 'etag-dst', 7)""",
    )

    private fun SQLiteConnection.conflict(id: Long, job: Long, choice: String?) = execSQL(
        """INSERT INTO conflicts (id, job_id, key, path, reason, src_size, src_modified, dst_size, dst_modified, choice, detected_at)
           VALUES ($id, $job, 'c$id.txt', 'c$id.txt', 'ModifiedBothSides', 1, 11, 2, 22, ${choice?.let { "'$it'" } ?: "NULL"}, 0)""",
    )

    private fun SQLiteConnection.run(id: Long, job: Long, state: String, endedAt: Long? = 900) = execSQL(
        """INSERT INTO runs (id, job_id, trigger, state, phase, started_at, ended_at, total_files, done_files, total_bytes,
             done_bytes, sent, sent_bytes, received, received_bytes, deleted, conflicts, errors, unchanged, ignored,
             source_files, source_bytes, destination_bytes, failure_detail)
           VALUES ($id, $job, 'Manual', '$state', 'Transferring', 800, ${endedAt ?: "NULL"}, 6, 6, 60, 60, 1, 10, 5, 50, 0, 0, 0,
             0, 0, 3, 100, 200, 'détail')""",
    )

    private fun SQLiteConnection.item(id: Long, run: Long, status: String) = execSQL(
        """INSERT INTO run_items (id, run_id, seq, path, action, status, size, bytes_done, updated_at)
           VALUES ($id, $run, $id, 'f$id', 'CopyToDestination', '$status', 1, 0, 0)""",
    )

    private fun <T> SQLiteConnection.rows(sql: String, read: (androidx.sqlite.SQLiteStatement) -> T): List<T> =
        prepare(sql).use { st -> buildList { while (st.step()) add(read(st)) } }

    private fun migratedDatabase(): AllSyncDatabase =
        Room.databaseBuilder(app, AllSyncDatabase::class.java, file.absolutePath)
            .setDriver(AndroidSQLiteDriver())
            .setQueryCoroutineContext(Dispatchers.IO)
            .addMigrations(*AllSyncDatabase.MIGRATIONS)
            .build()

    /** Téléphone 1, SMB 2, FTP 3, et un job par ligne de la table de conversion. */
    private fun fillV1() = runBlocking {
        helper.createDatabase(1).apply {
            storage(1, "PHONE")
            storage(2, "SMB")
            storage(3, "FTP")
            job(1, 1, "/DCIM", 2, "/Photos", "Bidirectionnel", "SourceWins", interval = 15)
            job(2, 2, "/Docs", 1, "/Documents", "Bidirectionnel", "SourceWins")
            job(3, 1, "/DCIM", 2, "/Sauvegarde", "Sauvegarde", "DestinationWins", interval = 360)
            job(4, 2, "/musique", 1, "/Music", "Sauvegarde", "DestinationWins")
            job(5, 1, "/Pictures", 3, "/miroir", "Miroir", "NewestWins", interval = 1440)
            job(6, 3, "/films", 1, "/Movies", "Miroir", "KeepBoth")
            job(7, 1, "/DCIM", 1, "/Copie", "Sauvegarde")
            job(8, 2, "/a", 3, "/b", "Miroir")
            for (j in 1L..8L) state(j, "f.txt")
            conflict(1, 1, "Source")
            conflict(2, 2, "Destination")
            conflict(3, 3, "Destination")
            conflict(4, 4, "Source")
            conflict(5, 4, null)
            run(1, 1, "Success")
            run(4, 4, "Success")
            run(5, 3, "Interrupted", endedAt = null)
            item(1, 5, "Done")
            item(2, 5, "Pending")
            item(3, 5, "Failed")
            run(6, 6, "Paused", endedAt = null)
            close()
        }
    }

    @Test
    fun `chaque ligne de la table de conversion, et le schema v2 est valide`() = runBlocking {
        fillV1()
        val c = helper.runMigrationsAndValidate(2, AllSyncDatabase.MIGRATIONS.toList())
        data class J(
            val local: Long, val localPath: String, val remote: Long, val remotePath: String, val method: String,
            val policy: String, val enabled: Boolean, val invalid: String?, val nextRunAt: Long?,
        )
        val jobs = c.rows(
            "SELECT id, local_storage_id, local_path, remote_storage_id, remote_path, method, conflict_policy, enabled, " +
                "invalid_reason, next_run_at FROM jobs ORDER BY id",
        ) {
            it.getLong(0) to J(
                it.getLong(1), it.getText(2), it.getLong(3), it.getText(4), it.getText(5), it.getText(6), it.getLong(7) == 1L,
                if (it.isNull(8)) null else it.getText(8), if (it.isNull(9)) null else it.getLong(9),
            )
        }.toMap()
        val tw = SyncMethod.TwoWay.name
        assertEquals(J(1, "/DCIM", 2, "/Photos", tw, "LocalWins", true, null, 5000), jobs[1])
        assertEquals(J(1, "/Documents", 2, "/Docs", tw, "RemoteWins", true, null, 5000), jobs[2])
        assertEquals(J(1, "/DCIM", 2, "/Sauvegarde", "SendOnly", "RemoteWins", true, null, 5000), jobs[3])
        assertEquals(J(1, "/Music", 2, "/musique", "ReceiveOnly", "LocalWins", true, null, 5000), jobs[4])
        assertEquals(J(1, "/Pictures", 3, "/miroir", "SendMirror", "NewestWins", true, null, 5000), jobs[5])
        assertEquals(J(1, "/Movies", 3, "/films", "ReceiveMirror", "KeepBoth", true, null, 5000), jobs[6])
        // Téléphone ↔ téléphone et distant ↔ distant : gardés, désactivés, sans prochaine exécution.
        assertEquals(J(1, "/DCIM", 1, "/Copie", "SendOnly", "Ask", false, "BothOnPhone", null), jobs[7])
        // Invalides : jamais échangés (source v1 → local, destination v1 → distant).
        assertEquals(J(2, "/a", 3, "/b", "SendMirror", "Ask", false, "BothRemote", null), jobs[8])
        val indices = c.rows("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'jobs'") { it.getText(0) }
        assertEquals(setOf("index_jobs_remote_storage_id", "index_jobs_local_storage_id"), indices.filter { it.startsWith("index_") }.toSet())
        assertTrue(c.rows("SELECT name FROM sqlite_temp_master WHERE name = 'allsync_m12'") { it.getText(0) }.isEmpty())
        c.close()
    }

    @Test
    fun `l'etat de synchro est garde et range cote local et cote distant`() = runBlocking {
        fillV1()
        val c = helper.runMigrationsAndValidate(2, AllSyncDatabase.MIGRATIONS.toList())
        val states = c.rows(
            "SELECT job_id, src_size, src_modified, src_hash, src_etag, dst_size, dst_modified, dst_hash, dst_etag, synced_at " +
                "FROM job_file_state ORDER BY job_id",
        ) { st -> st.getLong(0) to (1..9).map { st.getText(it) } }.toMap()
        assertEquals("rien n'est perdu", (1L..8L).toSet(), states.keys)
        val kept = listOf("10", "100", "hash-src", "etag-src", "20", "200", "hash-dst", "etag-dst", "7")
        val swapped = listOf("20", "200", "hash-dst", "etag-dst", "10", "100", "hash-src", "etag-src", "7")
        for (j in listOf(1L, 3L, 5L, 7L, 8L)) assertEquals("job $j", kept, states[j])
        // Source v1 = le distant : ce qui était « source » passe côté distant (dst), et inversement.
        for (j in listOf(2L, 4L, 6L)) assertEquals("job $j", swapped, states[j])
        c.close()
    }

    @Test
    fun `conflits, historique et executions non finies`() = runBlocking {
        fillV1()
        val c = helper.runMigrationsAndValidate(2, AllSyncDatabase.MIGRATIONS.toList())
        val conflicts = c.rows("SELECT id, choice, src_size, src_modified, dst_size, dst_modified FROM conflicts ORDER BY id") { st ->
            st.getLong(0) to listOf(if (st.isNull(1)) null else st.getText(1), st.getText(2), st.getText(3), st.getText(4), st.getText(5))
        }.toMap()
        assertEquals(listOf("Local", "1", "11", "2", "22"), conflicts[1])
        assertEquals(listOf("Local", "2", "22", "1", "11"), conflicts[2]) // échangé : « destination » v1 = téléphone
        assertEquals(listOf("Remote", "1", "11", "2", "22"), conflicts[3])
        assertEquals(listOf("Remote", "2", "22", "1", "11"), conflicts[4]) // échangé : « source » v1 = distant
        assertEquals(listOf(null, "2", "22", "1", "11"), conflicts[5])

        val runs = c.rows(
            "SELECT id, state, ended_at, sent, sent_bytes, received, received_bytes, source_bytes, destination_bytes, failure_detail FROM runs ORDER BY id",
        ) { st -> st.getLong(0) to (1..9).map { if (st.isNull(it)) null else st.getText(it) } }.toMap()
        assertEquals(listOf("Success", "900", "1", "10", "5", "50", "100", "200", "détail"), runs[1])
        // Job échangé : ce qui était « envoyé » depuis le distant est en fait reçu sur le téléphone.
        assertEquals(listOf("Success", "900", "5", "50", "1", "10", "200", "100", "détail"), runs[4])
        // Non finies : abandonnées (leur plan suit l'ancien sens), seules les erreurs restent consultables.
        assertEquals(listOf("Cancelled", "800", "1", "10", "5", "50", "100", "200", null), runs[5])
        assertEquals("Cancelled", runs[6]!![0])
        // Le compteur des fichiers déplacés existe, à 0 pour l'historique de la v0.1.
        assertEquals(listOf("0"), c.rows("SELECT DISTINCT moved FROM runs") { st -> st.getText(0) })
        assertEquals(listOf(3L), c.rows("SELECT id FROM run_items ORDER BY id") { it.getLong(0) })
        c.close()
    }

    @Test
    fun `Room ouvre la base migree et la relit comme l'app`() = runBlocking {
        fillV1()
        helper.runMigrationsAndValidate(2, AllSyncDatabase.MIGRATIONS.toList()).close()
        val db = migratedDatabase()
        try {
            val jobs = db.jobs().all().associateBy { it.id }
            val music = jobs.getValue(4).toModel()
            assertEquals(SyncMethod.ReceiveOnly, music.method)
            assertEquals(1L, music.local.storageId)
            assertEquals("/Music", music.local.path)
            assertEquals(2L, music.remote.storageId)
            assertEquals(ConflictPolicy.LocalWins, music.options.conflictPolicy)
            assertTrue(music.isValid)
            val copy = jobs.getValue(7).toModel()
            assertFalse(copy.isValid)
            assertFalse(copy.enabled)
            assertEquals(JobInvalidReason.BothOnPhone, copy.invalidReason)
            assertEquals(JobInvalidReason.BothRemote, jobs.getValue(8).toModel().invalidReason)
            assertEquals(ConflictChoice.Remote, db.conflicts().forJob(4).first { it.choice != null }.toModel().choice)
            assertEquals(1, db.fileStates().forJob(4).size)
            assertNull(db.runs().unfinishedForJob(3))
            // Les quatre intervalles de la v0.1 (en minutes, colonne inchangée) gardent leur valeur.
            assertEquals(SyncInterval.Every15Minutes, jobs.getValue(1).toModel().triggers.interval)
            assertEquals(SyncInterval.Hourly, music.triggers.interval)
            assertEquals(SyncInterval.Every6Hours, jobs.getValue(3).toModel().triggers.interval)
            assertEquals(SyncInterval.Daily, jobs.getValue(5).toModel().triggers.interval)
            // Les jobs qui utilisent le téléphone, d'un côté ou de l'autre.
            assertEquals(7, db.storages().jobCount(1))
        } finally {
            db.close()
        }
    }
}
