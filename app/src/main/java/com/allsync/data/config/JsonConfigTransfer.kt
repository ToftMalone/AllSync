package com.allsync.data.config

import com.allsync.data.SettingsRepository
import com.allsync.data.db.AllSyncDatabase

/**
 * Export / import JSON (lot E, format docs/spec/etape2.md §10.2). Signature du constructeur figée (AppContainer).
 */
class JsonConfigTransfer(
    private val db: AllSyncDatabase,
    private val settings: SettingsRepository,
) : ConfigTransfer {
    override suspend fun export(): String = throw UnsupportedOperationException("Export : lot E")

    override suspend fun import(json: String): ImportResult = throw ConfigFormatException("Import : lot E")
}
