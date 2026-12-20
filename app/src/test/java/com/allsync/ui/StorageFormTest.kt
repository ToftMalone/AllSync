package com.allsync.ui

import android.app.Application
import com.allsync.data.model.DiscoveredDevice
import com.allsync.data.model.Storage
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageType
import com.allsync.storage.StorageSecret
import com.allsync.ui.screens.config.FtpSecurity
import com.allsync.ui.screens.config.StorageForm
import com.allsync.ui.screens.config.TestState
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Le formulaire d'Ajouter un stockage : ce qu'il enregistre et le secret qu'il passe au coffre. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class StorageFormTest {
    private val names: (StorageType) -> String = { it.name }

    @Test
    fun `sans utilisateur la connexion est anonyme sauf en SFTP`() {
        val ftp = StorageForm.new(StorageType.FTP, "box.local", names)
        assertEquals(StorageAuth.None, ftp.toStorage(null).auth)
        ftp.updateUser("thomas")
        assertEquals(StorageAuth.Password, ftp.toStorage(null).auth)

        val sftp = StorageForm.new(StorageType.SFTP, "nas.local", names)
        assertEquals(StorageAuth.Password, sftp.toStorage(null).auth)
    }

    @Test
    fun `le FTPS implicite et le mode passif sont enregistres`() {
        val form = StorageForm.new(StorageType.FTP, "box.local", names)
        form.updateFtp(FtpSecurity.Implicit)
        form.updatePassive(false)
        val s = form.toStorage(null)
        assertTrue(s.secure)
        assertTrue(s.implicitTls)
        assertFalse(s.passiveMode)
        assertEquals(990, s.port)
        // Relu en modification, le mode FTPS vient du modèle et non du port.
        val back = StorageForm.from(s.copy(port = 2121))
        assertEquals(FtpSecurity.Implicit, back.ftp)
    }

    @Test
    fun `le secret vient du mot de passe ou de la cle choisie, sinon rien`() {
        val form = StorageForm.new(StorageType.SFTP, "nas.local", names)
        assertNull(form.secret())
        form.updatePassword("motdepasse")
        assertArrayEquals("motdepasse".toCharArray(), (form.secret() as StorageSecret.Password).value)
        form.updateAuth(StorageAuth.SshKey)
        assertNull(form.secret())
        form.updateKey("id_ed25519", byteArrayOf(1, 2, 3))
        form.updatePassphrase("phrase")
        val key = form.secret() as StorageSecret.SshKey
        assertArrayEquals(byteArrayOf(1, 2, 3), key.privateKey)
        assertArrayEquals("phrase".toCharArray(), key.passphrase)
    }

    @Test
    fun `l'empreinte acceptee est oubliee si l'adresse change`() {
        val form = StorageForm.from(
            Storage(id = 4, type = StorageType.SFTP, name = "NAS", host = "nas.local", pinnedFingerprint = "SHA256:abc"),
        )
        assertEquals("SHA256:abc", form.toStorage(null).pinnedFingerprint)
        form.updateHost("nas2.local")
        assertNull(form.toStorage(null).pinnedFingerprint)
    }

    @Test
    fun `un appareil trouve remplit port, chemin et HTTPS`() {
        val form = StorageForm.new(null, null, names)
        form.applyDevice(DiscoveredDevice("Nextcloud", StorageType.WEBDAV, "cloud.local", 8443, "/remote.php/dav", secure = true), names)
        val s = form.toStorage(null)
        assertEquals("cloud.local", s.host)
        assertEquals(8443, s.port)
        assertEquals("/remote.php/dav", s.share)
        assertTrue(s.secure)
        assertEquals("Nextcloud", s.name)

        val sftp = StorageForm.new(null, null, names)
        sftp.applyDevice(DiscoveredDevice("NAS", StorageType.SFTP, "10.0.0.2", 2222), names)
        assertEquals(2222, sftp.toStorage(null).port)
    }

    @Test
    fun `le domaine ne vaut que pour SMB`() {
        val form = StorageForm.new(StorageType.SMB, "nas.local", names)
        form.updateDomain("MAISON")
        assertEquals("MAISON", form.toStorage(null).domain)
        form.selectType(StorageType.SFTP, names)
        assertNull(form.toStorage(null).domain)
    }

    @Test
    fun `les connexions en clair sont signalees`() {
        val ftp = StorageForm.new(StorageType.FTP, "box.local", names)
        assertTrue(ftp.unencrypted(null))
        ftp.updateFtp(FtpSecurity.Explicit)
        assertFalse(ftp.unencrypted(null))

        val dav = StorageForm.new(StorageType.WEBDAV, null, names)
        dav.updateUrl("http://nas.local/dav")
        assertTrue(dav.unencrypted(null))
        dav.updateUrl("https://nas.local/dav")
        assertFalse(dav.unencrypted(null))

        val smb = StorageForm.new(StorageType.SMB, "nas.local", names)
        assertFalse(smb.unencrypted(null)) // formulaire à peine commencé : rien à dire encore
        smb.test = TestState.Ok(encrypted = false)
        assertTrue(smb.unencrypted(null)) // invité, joint
        smb.updateUser("thomas")
        assertFalse(smb.unencrypted(null))
        smb.test = TestState.Ok(encrypted = false)
        assertTrue(smb.unencrypted(null))
        smb.test = TestState.Ok(encrypted = true)
        assertFalse(smb.unencrypted(null))

        val saved = smb.toStorage(null).copy(id = 3, connectedUnencrypted = true)
        val edit = StorageForm.from(saved)
        assertTrue(edit.unencrypted(saved))
        edit.updateHost("autre.local")
        assertFalse(edit.unencrypted(saved))
        val guest = StorageForm.new(StorageType.SMB, "nas.local", names).toStorage(null).copy(id = 4)
        assertTrue(StorageForm.from(guest).unencrypted(guest))
        assertFalse(StorageForm.new(StorageType.SFTP, "nas.local", names).unencrypted(null))
    }
}
