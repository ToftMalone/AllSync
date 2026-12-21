package com.allsync.update

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.pm.PackageInstaller
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** La machine à états de la mise à jour : vérifier, télécharger, installer, contre un faux GitHub. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class GitHubAppUpdaterFlowTest {
    private lateinit var app: Application
    private lateinit var server: MockWebServer
    private lateinit var updater: GitHubAppUpdater
    private lateinit var activity: ActivityController<Activity>
    private val apk = ByteArray(200_000) { (it % 251).toByte() }
    private val sha = MessageDigest.getInstance("SHA-256").digest(apk).joinToString("") { "%02x".format(it) }

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        shadowOf(app.packageManager).setCanRequestPackageInstalls(true)
        server = MockWebServer().apply { start() }
        activity = Robolectric.buildActivity(Activity::class.java).create().start()
        updater = GitHubAppUpdater(app, "0.1", apiBase = server.url("/").toString().trimEnd('/'))
        activity.resume()
    }

    @After
    fun tearDown() = server.close()

    private fun release(tag: String) = MockResponse(
        body = """{"tag_name":"$tag","body":"Notes","assets":[{"name":"a.apk","size":1,
            "browser_download_url":"https://github.com/ToftMalone/AllSync/releases/download/$tag/a.apk"}]}""",
    )

    private fun apkResponse() = MockResponse.Builder().body(Buffer().write(apk))

    private fun info(sha256: String? = sha) = UpdateInfo("0.2", "v0.2", "", server.url("/a.apk").toString(), apk.size.toLong(), sha256)

    private fun sessions() = app.packageManager.packageInstaller.mySessions

    // ---- Vérification -----------------------------------------------------------------------------------------------

    @Test
    fun overlapping_checks_share_one_request_and_all_see_the_result() = runBlocking {
        server.enqueue(MockResponse.Builder().headersDelay(300, TimeUnit.MILLISECONDS).body(release("v0.2").body!!).build())
        val background = async(Dispatchers.Default) { updater.refresh() }
        delay(100)
        updater.check() // la vérification du démarrage attend le même résultat, au lieu de repartir bredouille
        assertTrue(updater.state.value is UpdateState.Available)
        assertEquals("v0.2", background.await().getOrThrow()!!.tag)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun a_failed_background_check_keeps_the_known_update_and_shows_nothing() = runBlocking {
        server.enqueue(release("v0.2"))
        updater.check()
        server.enqueue(MockResponse(code = 500))
        assertTrue(updater.refresh().isFailure)
        assertTrue(updater.state.value is UpdateState.Available)
        // Demandée par l'utilisateur : l'échec se voit, puis la version connue revient.
        server.enqueue(MockResponse(code = 500))
        updater.check()
        assertTrue(updater.state.value is UpdateState.Failed)
        updater.dismiss()
        assertEquals("v0.2", (updater.state.value as UpdateState.Available).info.tag)
    }

    @Test
    fun a_check_never_replaces_a_waiting_install() = runBlocking {
        shadowOf(app.packageManager).setCanRequestPackageInstalls(false)
        server.enqueue(apkResponse().build())
        updater.download(info())
        assertTrue(updater.state.value is UpdateState.NeedsPermission)
        server.enqueue(release("v0.3"))
        updater.refresh()
        updater.check()
        assertTrue(updater.state.value is UpdateState.NeedsPermission)
    }

    // ---- Téléchargement --------------------------------------------------------------------------------------------

    @Test
    fun a_wrong_checksum_is_refused_and_nothing_is_installed() = runBlocking {
        server.enqueue(apkResponse().build())
        updater.download(info(sha256 = "00"))
        assertNotNull((updater.state.value as UpdateState.Failed).info)
        assertTrue(sessions().isEmpty())
    }

    @Test
    fun a_cancelled_download_offers_the_update_again() = runBlocking {
        server.enqueue(apkResponse().throttleBody(10_000, 100, TimeUnit.MILLISECONDS).build())
        val job = launch(Dispatchers.Default) { updater.download(info()) }
        withTimeout(5_000) { while (updater.state.value !is UpdateState.Downloading) delay(5) }
        delay(150)
        job.cancelAndJoin()
        assertEquals(UpdateState.Available(info()), updater.state.value)
    }

    // ---- Installation ----------------------------------------------------------------------------------------------

    private suspend fun downloadAndInstall(): Int {
        server.enqueue(apkResponse().build())
        updater.download(info())
        assertTrue(updater.state.value.toString(), updater.state.value is UpdateState.Installing)
        return sessions().single().sessionId
    }

    private val confirm = Intent("confirm")
    private fun opened(): String? = shadowOf(app).nextStartedActivity?.action

    @Test
    fun a_confirmation_that_arrives_in_the_background_opens_on_return() = runBlocking {
        val id = downloadAndInstall()
        activity.pause()
        updater.onConfirmationNeeded(id, confirm)
        assertNull(opened())
        activity.resume()
        assertEquals("confirm", opened())
    }

    @Test
    fun a_confirmation_left_without_an_answer_can_be_reopened() = runBlocking {
        val id = downloadAndInstall()
        updater.onConfirmationNeeded(id, confirm)
        assertEquals("confirm", opened())
        activity.pause()
        activity.resume()
        assertTrue(updater.state.value is UpdateState.Installing)
        ShadowLooper.idleMainLooper(3, TimeUnit.SECONDS)
        assertTrue(updater.state.value is UpdateState.Available)
        assertNull(opened()) // jamais rouverte d'office
        // « Installer » : la même confirmation, sans nouveau téléchargement ni nouvelle session.
        updater.download(info())
        assertEquals("confirm", opened())
        assertEquals(1, server.requestCount)
        assertEquals(id, sessions().single().sessionId)
    }

    @Test
    fun each_install_status_leaves_a_way_out() = runBlocking {
        for (status in listOf(
            PackageInstaller.STATUS_FAILURE, PackageInstaller.STATUS_FAILURE_ABORTED, PackageInstaller.STATUS_FAILURE_BLOCKED,
            PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE,
            PackageInstaller.STATUS_FAILURE_INVALID, PackageInstaller.STATUS_FAILURE_STORAGE,
        )) {
            // Refusée par l'utilisateur, l'APK est gardé ; sinon il est retéléchargé.
            server.enqueue(apkResponse().build())
            updater.download(info())
            val id = sessions().maxOf { it.sessionId }
            updater.onInstallStatus(id - 1, status, null) // session d'avant : ignorée
            assertTrue(updater.state.value is UpdateState.Installing)
            updater.onInstallStatus(id, status, null)
            assertEquals("statut $status", info(), (updater.state.value as UpdateState.Failed).info)
        }
    }
}
