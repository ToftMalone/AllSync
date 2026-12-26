package com.allsync.data.db

import android.app.Application
import androidx.room3.Room
import androidx.room3.testing.MigrationTestHelper
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.sqlite.execSQL
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Migration Room 2 → 3 : une base de la v0.7 garde ses jobs, leur état et leur historique, sans rien activer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class Migration2To3Test {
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

    @Test
    fun `une base v2 garde tout et rien ne s'active`() = runBlocking {
        helper.createDatabase(2).use { c ->
            for ((id, type) in listOf(1 to "PHONE", 2 to "SMB")) c.execSQL(
                """INSERT INTO storages (id, type, name, secure, implicit_tls, passive_mode, auth, status, position, created_at)
                   VALUES ($id, '$type', 'S$id', 0, 0, 1, 'None', 'Online', $id, 0)""",
            )
            c.execSQL(
                """INSERT INTO jobs (id, name, remote_storage_id, remote_path, local_storage_id, local_path, method, enabled,
                     scheduled, interval_minutes, wifi_only, charging_only, on_new_file, include_globs, exclude_globs,
                     conflict_policy, keep_versions, compare_by_hash, notify_when, position, created_at, last_success_at)
                   VALUES (7, 'Photos', 2, '/photos', 1, '/DCIM', 'SendMirror', 1, 1, 90, 1, 0, 0, '', '', 'Ask', 5, 1, 'OnError',
                     0, 0, 42)""",
            )
            c.execSQL(
                """INSERT INTO job_file_state (job_id, key, path, is_directory, src_size, src_modified, dst_size, dst_modified, synced_at)
                   VALUES (7, 'a.jpg', 'a.jpg', 0, 10, 100, 10, 100, 7)""",
            )
            c.execSQL(
                """INSERT INTO runs (id, job_id, trigger, state, phase, started_at, ended_at, total_files, done_files, total_bytes,
                     done_bytes, sent, sent_bytes, received, received_bytes, deleted, moved, conflicts, errors, unchanged, ignored,
                     source_files, source_bytes, destination_bytes)
                   VALUES (3, 7, 'Manual', 'Success', 'Finalizing', 1, 2, 5, 5, 50, 50, 5, 50, 0, 0, 0, 2, 0, 0, 0, 0, 5, 50, 50)""",
            )
        }
        helper.runMigrationsAndValidate(3, AllSyncDatabase.MIGRATIONS.toList()).close()
        val db = Room.databaseBuilder(app, AllSyncDatabase::class.java, file.absolutePath)
            .setDriver(AndroidSQLiteDriver()).setQueryCoroutineContext(Dispatchers.IO)
            .addMigrations(*AllSyncDatabase.MIGRATIONS).build()
        try {
            val job = checkNotNull(db.jobs().get(7))
            assertEquals("Photos", job.name)
            assertEquals(90L, job.intervalMinutes)
            assertEquals(42L, job.lastSuccessAt)
            assertNull(job.dailyAt)
            assertFalse(job.encrypt)
            assertEquals(listOf("a.jpg"), db.fileStates().forJob(7).map { it.key })
            with(checkNotNull(db.runs().get(3))) {
                assertEquals(2, moved)
                assertEquals(0, renamed)
            }
        } finally {
            db.close()
        }
    }
}
