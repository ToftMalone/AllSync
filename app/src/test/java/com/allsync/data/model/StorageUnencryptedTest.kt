package com.allsync.data.model

import com.allsync.data.db.UNENCRYPTED_MARK
import com.allsync.data.db.toEntity
import com.allsync.data.db.toModel
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StorageUnencryptedTest {
    @Test
    fun `ftp sans tls, webdav en http et smb invite sont signales non chiffres`() {
        assertTrue(Storage(1, StorageType.FTP, "f", secure = false).unencrypted)
        assertFalse(Storage(1, StorageType.FTP, "f", secure = true).unencrypted)
        assertTrue(Storage(1, StorageType.WEBDAV, "w", secure = false).unencrypted)
        assertFalse(Storage(1, StorageType.WEBDAV, "w", secure = true).unencrypted)
        assertTrue(Storage(1, StorageType.SMB, "s", auth = StorageAuth.None).unencrypted)
        assertFalse(Storage(1, StorageType.SMB, "s").unencrypted)
        assertFalse(Storage(1, StorageType.SFTP, "p").unencrypted)
    }

    @Test
    fun `un repli smb sans chiffrement enregistre est relu`() {
        val entity = Storage(1, StorageType.SMB, "s").toEntity(null, 0, 0L).copy(lastError = UNENCRYPTED_MARK)
        assertTrue(entity.toModel().unencrypted)
        assertFalse(entity.copy(lastError = null).toModel().unencrypted)
    }
}
