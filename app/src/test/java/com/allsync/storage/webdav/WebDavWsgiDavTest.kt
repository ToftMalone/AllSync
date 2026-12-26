package com.allsync.storage.webdav

import com.allsync.data.model.Storage
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageType
import com.allsync.storage.StorageClient
import com.allsync.storage.StorageError
import com.allsync.storage.StorageSecret
import com.allsync.storage.contract.StorageClientContract
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File

/** Contrat complet contre un vrai serveur WebDAV (wsgidav), à la façon de Nextcloud : chemin de base, Digest. */
open class WebDavWsgiDavTest : StorageClientContract() {
    protected open val share = "/remote.php/dav/files/thomas"
    protected open val digest = true
    private var server: WsgiDavServer? = null

    override val unicodeNames = true
    override val setModifiedMustWork = true

    protected fun storage(s: WsgiDavServer, user: String = WsgiDavServer.USER) = Storage(
        id = 3,
        type = StorageType.WEBDAV,
        name = "Nextcloud",
        host = "127.0.0.1",
        port = s.port,
        username = user,
        share = share,
        secure = false,
        auth = StorageAuth.Password,
    )

    protected val srv: WsgiDavServer get() = server!!

    override fun newClient(): StorageClient {
        server = WsgiDavServer(share, digest)
        return anotherClient()
    }

    override fun anotherClient(): StorageClient {
        return WebDavStorageClient(storage(srv), StorageSecret.Password(WsgiDavServer.PASSWORD.toCharArray()))
    }

    override fun cleanup() {
        server?.close()
    }

    @Test
    fun wrongPasswordIsAuthFailed() {
        val c = WebDavStorageClient(storage(srv), StorageSecret.Password("faux".toCharArray()))
        expect<StorageError.AuthFailed> { runBlocking { c.testConnection() } }
    }

    @Test
    fun wrongBasePathIsShareNotFound() {
        val c = WebDavStorageClient(storage(srv).copy(share = "/remote.php/dav/files/personne"), StorageSecret.Password(WsgiDavServer.PASSWORD.toCharArray()))
        expect<StorageError.ShareNotFound> { runBlocking { c.testConnection() } }
    }

    @Test
    fun filesLandOnTheServerDisk(): Unit = runBlocking {
        client.mkdirs("/Mes notes")
        put("/Mes notes/note 1.txt", "bonjour")
        assertEquals("bonjour", File(srv.root, "Mes notes/note 1.txt").readText())
        assertTrue(client.list("/Mes notes").single().path == "/Mes notes/note 1.txt")
    }

    companion object {
        @JvmStatic
        @BeforeClass
        fun needsServer() = WsgiDavServer.assumeInstalled()
    }
}

/** Même contrat en Basic, chemin de base avec espace et accent. */
class WebDavWsgiDavBasicTest : WebDavWsgiDavTest() {
    override val share = "/mon partage é"
    override val digest = false
}
