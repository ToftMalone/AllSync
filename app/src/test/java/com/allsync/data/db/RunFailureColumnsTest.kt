package com.allsync.data.db

import com.allsync.data.model.RunFailure
import com.allsync.storage.StorageError
import com.allsync.storage.StorageError.KeyUnusable.Reason
import com.allsync.storage.StorageError.TlsError
import com.allsync.sync.DefaultSyncEngine
import org.junit.Assert.assertEquals
import org.junit.Test

/** D'une erreur de stockage à l'échec enregistré, puis relu : « jamais vérifié » n'est pas « identité changée ». */
class RunFailureColumnsTest {
    @Test
    fun storage_errors_become_the_right_failure_and_survive_the_database() {
        val expected = mapOf(
            StorageError.FingerprintUnknown("AA") to RunFailure.IdentityUnknown(7),
            StorageError.FingerprintChanged("AA", "BB") to RunFailure.IdentityChanged(7),
            TlsError(names = listOf("nas.exemple.fr", "192.168.1.20")) to
                RunFailure.CertificateMismatch(7, listOf("nas.exemple.fr", "192.168.1.20")),
            TlsError() to RunFailure.IdentityChanged(7),
            TlsError(TlsError.UNSUPPORTED) to RunFailure.Unexpected(RunFailure.TLS_UNSUPPORTED),
            StorageError.KeyUnusable(Reason.PassphraseWrong) to RunFailure.AuthRejected(7),
        )
        for ((error, failure) in expected) {
            assertEquals(failure, DefaultSyncEngine.failureOf(error, 7, "/photos"))
            val (kind, storage, detail) = failure.toColumns()
            assertEquals(failure, runFailureOf(kind, storage, detail))
        }
    }
}
