package com.allsync.storage.sftp

import com.allsync.storage.StorageError
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.SftpException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.SocketException
import java.net.UnknownHostException

class SftpErrorsTest {
    @Test
    fun `erreurs de session`() {
        assertEquals(StorageError.AuthFailed, SftpErrors.ofSession(JSchException("Auth fail for methods 'password'"), null, null))
        assertEquals(StorageError.AuthFailed, SftpErrors.ofSession(JSchException("invalid privatekey: [B@1"), null, null))
        assertTrue(SftpErrors.ofSession(JSchException("timeout: socket is not established"), null, null) is StorageError.Unreachable)
        assertTrue(SftpErrors.ofSession(JSchException("x", ConnectException("Connection refused")), null, null) is StorageError.Unreachable)
        assertTrue(SftpErrors.ofSession(JSchException("x", UnknownHostException("nas")), null, null) is StorageError.Unreachable)
        assertEquals(
            StorageError.LocalNetworkDenied,
            SftpErrors.ofSession(JSchException("x", SocketException("connect failed: EPERM (Operation not permitted)")), null, null),
        )
        assertEquals(
            StorageError.FingerprintUnknown("SHA256:abc"),
            SftpErrors.ofSession(JSchException("UnknownHostKey: nas. RSA key fingerprint is …"), "SHA256:abc", null),
        )
        assertEquals(
            StorageError.FingerprintChanged("SHA256:old", "SHA256:new"),
            SftpErrors.ofSession(JSchException("HostKey has been changed: nas"), "SHA256:new", "SHA256:old"),
        )
        assertTrue(SftpErrors.ofSession(JSchException("Algorithm negotiation fail"), null, null) is StorageError.Protocol)
    }

    @Test
    fun `erreurs SFTP`() {
        assertEquals(StorageError.NotFound("/a"), SftpErrors.ofSftp(SftpException(ChannelSftp.SSH_FX_NO_SUCH_FILE, "No such file"), "/a"))
        assertEquals(StorageError.AccessDenied("/a"), SftpErrors.ofSftp(SftpException(ChannelSftp.SSH_FX_PERMISSION_DENIED, "denied"), "/a"))
        assertEquals(StorageError.NoSpace, SftpErrors.ofSftp(SftpException(ChannelSftp.SSH_FX_FAILURE, "No space left on device"), "/a"))
        assertEquals(StorageError.NoSpace, SftpErrors.ofSftp(SftpException(ChannelSftp.SSH_FX_FAILURE, "Disk quota exceeded"), "/a"))
        assertEquals(StorageError.AlreadyExists("/a"), SftpErrors.ofSftp(SftpException(ChannelSftp.SSH_FX_FAILURE, "Failure"), "/a", targetExists = true))
        assertTrue(SftpErrors.ofSftp(SftpException(ChannelSftp.SSH_FX_FAILURE, "Failure"), "/a") is StorageError.Protocol)
        assertTrue(SftpErrors.ofSftp(SftpException(ChannelSftp.SSH_FX_OP_UNSUPPORTED, "unsupported"), "/a") is StorageError.Unsupported)
        assertTrue(SftpErrors.ofSftp(SftpException(ChannelSftp.SSH_FX_CONNECTION_LOST, "lost"), "/a") is StorageError.Unreachable)
        assertEquals(StorageError.DirectoryNotEmpty("/a"), SftpErrors.ofSftp(SftpException(18, "Directory not empty"), "/a"))
        assertEquals(StorageError.NoSpace, SftpErrors.ofSftp(SftpException(14, "full"), "/a"))
    }

    @Test
    fun `epinglage de la cle d'hote`() {
        val key = byteArrayOf(0, 0, 0, 7, 115, 115, 104, 45, 114, 115, 97, 1, 2, 3)
        val fp = PinnedHostKeyRepository.fingerprint(key)
        assertTrue(fp.startsWith("SHA256:") && !fp.endsWith("="))

        val first = PinnedHostKeyRepository(null)
        assertEquals(HostKeyRepository.NOT_INCLUDED, first.check("nas", key))
        assertEquals(fp, first.observed)

        assertEquals(HostKeyRepository.OK, PinnedHostKeyRepository(fp).check("nas", key))
        assertEquals(HostKeyRepository.OK, PinnedHostKeyRepository(fp.removePrefix("SHA256:") + "=").check("nas", key))
        assertEquals(HostKeyRepository.CHANGED, PinnedHostKeyRepository("SHA256:autre").check("nas", key))
        assertNull(PinnedHostKeyRepository(null).observed)
    }
}
