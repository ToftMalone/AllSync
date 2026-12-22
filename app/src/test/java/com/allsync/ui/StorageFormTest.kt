package com.allsync.ui

import android.app.Application
import com.allsync.data.model.DiscoveredDevice
import com.allsync.data.model.Storage
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageTestResult
import com.allsync.data.model.StorageType
import com.allsync.storage.StorageError
import com.allsync.storage.StorageSecret
import com.allsync.ui.screens.config.FtpSecurity
import com.allsync.ui.screens.config.StorageForm
import com.allsync.ui.screens.config.TestState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
    fun `la cle d'un SFTP enregistre survit au changement d'adresse, pas les autres empreintes`() {
        val form = StorageForm.from(
            Storage(id = 4, type = StorageType.SFTP, name = "NAS", host = "nas.local", pinnedFingerprint = "SHA256:abc"),
        )
        assertEquals("SHA256:abc", form.toStorage(null).pinnedFingerprint)
        // Une clé acceptée pendant la modification est oubliée avec l'adresse qui l'a présentée : on revient à l'enregistrée.
        form.pinnedFingerprint = "SHA256:def"
        form.updateHost("nas2.local")
        assertEquals("SHA256:abc", form.toStorage(null).pinnedFingerprint)
        form.selectType(StorageType.FTP, names)
        assertNull(form.toStorage(null).pinnedFingerprint)

        val dav = StorageForm.from(
            Storage(id = 5, type = StorageType.WEBDAV, name = "Cloud", host = "a.lan", secure = true, pinnedFingerprint = "SHA256:abc"),
        )
        dav.updateUrl("https://b.lan")
        assertNull(dav.toStorage(null).pinnedFingerprint)

        // Nouveau stockage : rien d'enregistré à garder.
        val new = StorageForm.new(StorageType.SFTP, "nas.local", names)
        new.pinnedFingerprint = "SHA256:abc"
        new.updateHost("nas2.local")
        assertNull(new.toStorage(null).pinnedFingerprint)
    }

    @Test
    fun `autre serveur ou chiffrement retire, le mot de passe est a retaper`() = runBlocking {
        val saved = Storage(
            id = 3, type = StorageType.FTP, name = "Box", host = "box.lan", port = 21, secure = true, username = "t", auth = StorageAuth.Password,
        )
        val form = StorageForm.from(saved)
        form.updateHost("BOX.lan ")
        form.updateName("Autre nom")
        assertFalse(form.missingSecret(saved))
        form.updateHost("autre.lan")
        assertTrue(form.missingSecret(saved))
        assertTrue(form.retypeSecret(saved))
        form.updatePassword("x")
        assertFalse(form.missingSecret(saved))

        val clear = StorageForm.from(saved)
        clear.updateFtp(FtpSecurity.None)
        assertTrue(clear.retypeSecret(saved))
        clear.updateUser("") // anonyme : rien à envoyer
        assertFalse(clear.missingSecret(saved))

        form.startTest(CoroutineScope(Dispatchers.Unconfined)) { StorageTestResult.RetypeSecret }
        assertEquals(TestState.RetypeSecret, form.test)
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
    fun `le resultat d'un test ancien ou d'avant une modification est ignore`() = runBlocking {
        val form = StorageForm.new(StorageType.SMB, "nas.local", names)
        val scope = CoroutineScope(Dispatchers.Unconfined)
        // Un client bloqué dans sa connexion n'entend pas l'annulation.
        val first = CompletableDeferred<StorageTestResult>()
        form.startTest(scope) { withContext(NonCancellable) { first.await() } }
        assertEquals(TestState.Testing, form.test)
        form.updateHost("autre.local")
        first.complete(StorageTestResult.Ok(null, null))
        assertEquals(TestState.Idle, form.test)

        val old = CompletableDeferred<StorageTestResult>()
        form.startTest(scope) { withContext(NonCancellable) { old.await() } }
        form.updatePassword("x")
        form.startTest(scope) { StorageTestResult.Ok(null, null, encrypted = true) }
        old.complete(StorageTestResult.Failed(StorageError.AuthFailed))
        assertTrue(form.test is TestState.Ok)

        // L'empreinte à confirmer disparaît avec l'adresse qui l'a présentée.
        form.startTest(scope) { StorageTestResult.ConfirmFingerprint("SHA256:abc", changed = false) }
        assertNotNull(form.fingerprint)
        form.updateHost("encore.local")
        assertNull(form.fingerprint)
    }

    @Test
    fun `enregistrer sans secret n'est permis que si le coffre en a un du meme genre`() {
        val form = StorageForm.new(StorageType.SFTP, "nas.local", names)
        assertTrue(form.missingSecret(null))
        form.updatePassword("x")
        assertFalse(form.missingSecret(null))
        val saved = Storage(id = 3, type = StorageType.SFTP, name = "NAS", host = "nas.local", auth = StorageAuth.Password)
        val edit = StorageForm.from(saved)
        assertFalse(edit.missingSecret(saved))
        edit.updateAuth(StorageAuth.SshKey)
        assertTrue(edit.missingSecret(saved))
        assertFalse(StorageForm.new(StorageType.FTP, "box.local", names).missingSecret(null)) // anonyme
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
