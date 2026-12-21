package com.allsync.storage.smb

import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.allsync.storage.smb.SmbErrors.Stage
import com.hierynomus.msdtyp.FileTime
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.smbj.common.SMBRuntimeException
import com.hierynomus.smbj.session.SMB2GuestSigningRequiredException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ExecutionException

class SmbErrorsTest {
    private fun op(s: NtStatus) = SmbErrors.ofStatus(s, s.value, "/a", Stage.Operation, "Photos")

    @Test
    fun `statuts pendant les operations`() {
        assertEquals(StorageError.NotFound("/a"), op(NtStatus.STATUS_OBJECT_NAME_NOT_FOUND))
        assertEquals(StorageError.NotFound("/a"), op(NtStatus.STATUS_OBJECT_PATH_NOT_FOUND))
        assertEquals(StorageError.AlreadyExists("/a"), op(NtStatus.STATUS_OBJECT_NAME_COLLISION))
        assertEquals(StorageError.AccessDenied("/a"), op(NtStatus.STATUS_ACCESS_DENIED))
        assertEquals(StorageError.NoSpace, op(NtStatus.STATUS_DISK_FULL))
        assertEquals(StorageError.NotADirectory("/a"), op(NtStatus.STATUS_NOT_A_DIRECTORY))
        assertEquals(StorageError.IsADirectory("/a"), op(NtStatus.STATUS_FILE_IS_A_DIRECTORY))
        assertEquals(StorageError.DirectoryNotEmpty("/a"), op(NtStatus.STATUS_DIRECTORY_NOT_EMPTY))
        assertEquals(StorageError.NameNotAllowed("/a"), op(NtStatus.STATUS_OBJECT_NAME_INVALID))
        assertEquals(StorageError.Busy("/a"), op(NtStatus.STATUS_SHARING_VIOLATION))
        assertTrue(op(NtStatus.STATUS_NETWORK_NAME_DELETED) is StorageError.Unreachable)
        assertTrue(op(NtStatus.STATUS_INVALID_PARAMETER) is StorageError.Protocol)
        assertEquals(StorageError.NoSpace, SmbErrors.ofStatus(null, 0xC0000044L, "/a"))
    }

    @Test
    fun `statuts a la connexion`() {
        assertEquals(StorageError.AuthFailed, SmbErrors.ofStatus(NtStatus.STATUS_LOGON_FAILURE, 0, "/", Stage.Authenticate))
        assertEquals(StorageError.AuthFailed, SmbErrors.ofStatus(NtStatus.STATUS_ACCESS_DENIED, 0, "/", Stage.Authenticate))
        assertEquals(StorageError.ShareNotFound("Photos"), SmbErrors.ofStatus(NtStatus.STATUS_BAD_NETWORK_NAME, 0, "/", Stage.TreeConnect, "Photos"))
        assertEquals(StorageError.AuthFailed, SmbErrors.ofStatus(NtStatus.STATUS_ACCESS_DENIED, 0, "/", Stage.TreeConnect, "Photos"))
    }

    @Test
    fun `erreurs reseau`() {
        assertTrue(SmbErrors.of(ConnectException("refused"), "/", Stage.Connect) is StorageError.Unreachable)
        assertTrue(SmbErrors.of(UnknownHostException("nas"), "/", Stage.Connect) is StorageError.Unreachable)
        assertTrue(SmbErrors.of(SocketTimeoutException(), "/", Stage.Connect) is StorageError.Unreachable)
        assertEquals(StorageError.LocalNetworkDenied, SmbErrors.of(SocketException("EPERM (Operation not permitted)"), "/", Stage.Connect))
        assertTrue(SmbErrors.of(SMBRuntimeException(TransportException(ExecutionException(SocketException("reset")))), "/a") is StorageError.Unreachable)
        assertTrue(SmbErrors.of(TransportException("closed"), "/a") is StorageError.Unreachable)
    }

    @Test
    fun `chemins smbj`() {
        assertEquals("", SmbStorageClient.smbPathOf("", "/"))
        assertEquals("DCIM\\Camera\\a.jpg", SmbStorageClient.smbPathOf("", "/DCIM/Camera/a.jpg"))
        assertEquals("Sauvegardes", SmbStorageClient.smbPathOf("Sauvegardes", "/"))
        assertEquals("Sauvegardes\\Tel\\a", SmbStorageClient.smbPathOf("Sauvegardes\\Tel", "/a"))
    }

    @Test
    fun `dates Windows`() {
        assertNull(SmbStorageClient.timeOf(null))
        assertNull(SmbStorageClient.timeOf(FileTime(0)))
        assertEquals(1_600_000_000_123L, SmbStorageClient.timeOf(FileTime.ofEpochMillis(1_600_000_000_123L)))
    }

    @Test
    fun `un nom avec barre inverse est refuse, pas lu comme deux dossiers`() {
        for (p in listOf("/a\\b", "/a\\b/f.txt")) {
            val e = runCatching { SmbStorageClient.smbPathOf("Sauvegardes", p) }.exceptionOrNull() as StorageException
            assertEquals(StorageError.NameNotAllowed(p), e.error)
        }
    }

    @Test
    fun `un compte exige la signature et demande le chiffrement, sans baux de dossier`() {
        val account = SmbStorageClient.config(account = true, SmbWire())
        assertTrue(account.isEncryptData && account.isSigningRequired)
        assertFalse(account.isDirectoryLeasingEnabled)
        val guest = SmbStorageClient.config(account = false, SmbWire())
        assertTrue(!guest.isEncryptData && !guest.isSigningRequired)
    }

    @Test
    fun `liens d'une liste, signales et non suivis`() {
        val file = FileAttributes.FILE_ATTRIBUTE_ARCHIVE.value
        val dir = FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value
        val reparse = FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.value
        assertTrue(SmbStorageClient.isUnfollowed(dir or reparse, 0xA0000003L)) // jonction
        assertTrue(SmbStorageClient.isUnfollowed(file or reparse, 0xA000000CL)) // lien vers un fichier
        assertFalse(SmbStorageClient.isUnfollowed(file or reparse, 0x80000013L)) // fichier dédupliqué
        assertFalse(SmbStorageClient.isUnfollowed(file, 0xA000000CL)) // simple taille d'attributs étendus
        assertFalse(SmbStorageClient.isUnfollowed(dir, 0))
    }

    @Test
    fun `session invitee a la place du compte`() {
        assertEquals(StorageError.AuthFailed, SmbErrors.of(SMB2GuestSigningRequiredException(), "/", Stage.Authenticate))
    }
}
