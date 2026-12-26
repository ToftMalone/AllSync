package com.allsync.data.db

import android.content.Context
import androidx.room3.Database
import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.room3.migration.Migration
import androidx.sqlite.driver.AndroidSQLiteDriver
import kotlinx.coroutines.Dispatchers

/**
 * La base d'AllSync (`allsync.db`). Politique de migration (docs/spec/etape2.md §3.8) : jamais de migration
 * destructive ; chaque nouvelle version ajoute une [Migration] écrite à la main dans [MIGRATIONS], son schéma est
 * exporté dans `app/schemas/` et un test de migration l'accompagne.
 */
@Database(
    entities = [
        StorageEntity::class,
        JobEntity::class,
        FileStateEntity::class,
        RunEntity::class,
        RunItemEntity::class,
        ConflictEntity::class,
    ],
    version = 3,
    exportSchema = true,
)
abstract class AllSyncDatabase : RoomDatabase() {
    abstract fun storages(): StorageDao
    abstract fun jobs(): JobDao
    abstract fun fileStates(): FileStateDao
    abstract fun runs(): RunDao
    abstract fun conflicts(): ConflictDao

    companion object {
        const val NAME = "allsync.db"

        /** Migrations écrites à la main, de la plus ancienne à la plus récente. */
        val MIGRATIONS: Array<Migration> = arrayOf(Migration1To2, Migration2To3)

        fun create(context: Context): AllSyncDatabase =
            Room.databaseBuilder(context.applicationContext, AllSyncDatabase::class.java, NAME)
                .setDriver(AndroidSQLiteDriver())
                .setQueryCoroutineContext(Dispatchers.IO)
                .addMigrations(*MIGRATIONS)
                .build()

        /** Base en mémoire pour les tests (Robolectric). */
        fun inMemory(context: Context): AllSyncDatabase =
            Room.inMemoryDatabaseBuilder(context.applicationContext, AllSyncDatabase::class.java)
                .setDriver(AndroidSQLiteDriver())
                .setQueryCoroutineContext(Dispatchers.IO)
                .build()
    }
}
