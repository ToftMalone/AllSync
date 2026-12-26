package com.allsync.data.db

import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/** v0.8 : heure fixe et chiffrement d'un job, fichiers renommés d'une exécution. Que des ajouts, rien n'est réécrit. */
object Migration2To3 : Migration(2, 3) {
    override suspend fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE jobs ADD COLUMN daily_at INTEGER")
        connection.execSQL("ALTER TABLE jobs ADD COLUMN encrypt INTEGER NOT NULL DEFAULT 0")
        connection.execSQL("ALTER TABLE runs ADD COLUMN renamed INTEGER NOT NULL DEFAULT 0")
    }
}
