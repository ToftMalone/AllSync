package com.allsync.ui.screens.sync

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import com.allsync.data.AllSyncRepository
import com.allsync.data.fake.FakeIds
import com.allsync.data.fake.FakeRepository
import com.allsync.data.model.Analysis
import com.allsync.data.model.Conflict
import com.allsync.data.model.ConflictReason
import com.allsync.data.model.DeletedFile
import com.allsync.data.model.IgnoredFile
import com.allsync.data.model.RenamedFile
import com.allsync.data.model.SyncEffects
import com.allsync.data.model.SyncMethod
import com.allsync.data.model.TransferFile
import com.allsync.data.model.TransferKind
import com.allsync.data.model.SyncRun
import com.allsync.nav.Screen
import com.allsync.ui.MainShell
import com.allsync.ui.ScreenTest
import com.allsync.ui.components.LocalToaster
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.util.AppClock
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration

class AnalyseScreenTest : ScreenTest() {
    private val analyses = MutableStateFlow<Map<Long, Analysis>>(emptyMap())

    private var runs: MutableStateFlow<Map<Long, SyncRun>>? = null
    private val analyzed = mutableListOf<Long>()

    override fun repository(fake: FakeRepository): AllSyncRepository = object : AllSyncRepository by fake {
        override val analyses = this@AnalyseScreenTest.analyses
        override val runs get() = this@AnalyseScreenTest.runs ?: fake.runs
        override fun analyze(jobId: Long) {
            analyzed += jobId
        }
    }

    private fun conflicts(n: Int) = Analysis(
        jobId = FakeIds.JOB_PHOTOS, method = SyncMethod.TwoWay, comparedFiles = n, duration = Duration.ofSeconds(1),
        conflicts = (1..n).map {
            Conflict(it.toLong(), "IMG_%04d.jpg".format(it), ConflictReason.ModifiedBothSides, local = null, remote = null, choice = null)
        },
        identical = 0, createdAt = AppClock.now(),
    )

    /** Des milliers de conflits (première synchro à double sens) : seules les cartes à l'écran sont composées. */
    @Test
    fun only_visible_conflicts_are_composed() {
        analyses.value = mapOf(FakeIds.JOB_PHOTOS to conflicts(300))
        vm.nav.open(Screen.Analyse(FakeIds.JOB_PHOTOS))
        showShell()
        assertTrue(rule.onAllNodesWithText("IMG_", substring = true).fetchSemanticsNodes().size in 1..20)

        // Au-dessus des conflits : en-tête, tuiles, lignes.
        val list = rule.onNode(hasScrollToIndexAction())
        list.performScrollToIndex(3 + 299)
        pass()
        rule.onNodeWithText("IMG_0300.jpg").assertIsDisplayed()
        // La première, dépliée à l'ouverture, l'est encore au retour.
        list.performScrollToIndex(0)
        pass()
        rule.onNodeWithText("Les deux").assertExists()
        rule.onNodeWithText("IMG_0001.jpg").performSemanticsAction(SemanticsActions.OnClick)
        pass(1_000)
        rule.onNodeWithText("Les deux").assertDoesNotExist()
    }

    private fun mirror(n: Int) = conflicts(0).copy(
        planned = SyncEffects(deletedOnRemote = List(n) { DeletedFile("Album/IMG_%04d.jpg".format(it + 1), 2_000_000) }), plannedFiles = n,
    )

    /** Des milliers de suppressions : la tuile ouvre leur liste, dont seules les lignes à l'écran sont composées. */
    @Test
    fun deletions_open_their_list() {
        analyses.value = mapOf(FakeIds.JOB_PHOTOS to mirror(5_000))
        vm.nav.open(Screen.Analyse(FakeIds.JOB_PHOTOS))
        val restoration = StateRestorationTester(rule)
        restoration.setContent {
            AllSyncTheme(settings) { CompositionLocalProvider(LocalToaster provides toaster) { MainShell(vm) } }
        }
        pass(1_000)
        val row = rule.onNodeWithContentDescription("à supprimer du NAS", substring = true)
        assertEquals("Voir la liste", row.fetchSemanticsNode().config[SemanticsActions.OnClick].label)
        row.performSemanticsAction(SemanticsActions.OnClick)
        pass(1_000)
        fun shown() = rule.onAllNodesWithText("IMG_", substring = true).fetchSemanticsNodes().size
        assertTrue("${shown()} lignes", shown() in 1..40)
        val list = rule.onNode(hasScrollToIndexAction() and hasAnyDescendant(hasText("IMG_0001.jpg")))
        list.performScrollToIndex(4_999)
        pass()
        rule.onNodeWithText("IMG_5000.jpg").assertIsDisplayed()
        rule.onAllNodesWithText("2\u00A0Mo · Album").fetchSemanticsNodes().let { assertTrue(it.isNotEmpty()) }

        restoration.emulateSavedInstanceStateRestore()
        pass(1_000)
        assertTrue("la rotation garde la liste", shown() > 0)

        // Refaite : la liste montrait l'ancienne.
        analyses.value = mapOf(FakeIds.JOB_PHOTOS to mirror(3).copy(createdAt = AppClock.now().plusMinutes(1)))
        pass(1_000)
        assertEquals(0, shown())
        rule.onNodeWithContentDescription("3 à supprimer du NAS").assertExists()
    }

    /** Rien que des renommages : dits avec leur côté, et la synchro peut partir. */
    @Test
    fun renames_alone_can_be_started() {
        analyses.value = mapOf(FakeIds.JOB_PHOTOS to conflicts(0).copy(
            renamedOnRemote = List(3) { RenamedFile("Album/a$it.jpg", "Album/b$it.jpg") }, renamedOnLocal = listOf(RenamedFile("x.jpg", "Trié/x.jpg")),
        ))
        vm.nav.open(Screen.Analyse(FakeIds.JOB_PHOTOS))
        showShell()
        rule.onNodeWithText("3 fichiers à renommer").assertExists()
        rule.onNodeWithText("Sur le NAS").assertExists()
        rule.onNodeWithText("1 fichier à renommer").assertExists()
        rule.onNodeWithText("Sur le téléphone").assertExists()
        rule.onNodeWithText("Synchroniser 4 fichiers").assertIsEnabled()

        rule.onNodeWithText("3 fichiers à renommer").performSemanticsAction(SemanticsActions.OnClick)
        pass(1_000)
        rule.onNodeWithText("b0.jpg").assertExists()
        rule.onNodeWithText("Avant\u202F: a0.jpg · Album").assertExists()
    }

    /** Les quatre actions sont toujours dites, même à 0 ; une tuile à 0 n'ouvre rien, les autres ouvrent leur liste. */
    @Test
    fun each_action_has_its_tile_and_its_list() {
        analyses.value = mapOf(
            FakeIds.JOB_PHOTOS to conflicts(0).copy(
                planned = SyncEffects(
                    sends = listOf(TransferFile("Album/neuf.jpg", 3_000_000), TransferFile("Album/vieux.jpg", 1_000_000, TransferKind.Replaces)),
                    receives = listOf(TransferFile("notes.txt", 12_000)),
                ),
                plannedFiles = 3,
                ignored = listOf(IgnoredFile("cache", isDirectory = true, sizeBytes = null), IgnoredFile("Privé", true, null, unreadable = true)),
            ),
        )
        vm.nav.open(Screen.Analyse(FakeIds.JOB_PHOTOS))
        showShell()
        rule.onNodeWithContentDescription("1 à recevoir sur le téléphone, 12\u00A0Ko").assertExists()
        for (none in listOf("0 à supprimer du NAS", "0 à supprimer du téléphone")) {
            rule.onNodeWithContentDescription(none).assertExists().assertHasNoClickAction()
        }
        rule.onNodeWithText("Aucun conflit").assertExists()

        rule.onNodeWithContentDescription("2 à envoyer vers le NAS, 4\u00A0Mo").performSemanticsAction(SemanticsActions.OnClick)
        pass(1_000)
        rule.onNodeWithText("Vers le NAS · 4\u00A0Mo").assertExists()
        rule.onNodeWithText("Remplace la version du NAS · 1").assertExists()
        rule.onNodeWithText("Nouveau · 1").assertExists()
        rule.onNodeWithText("neuf.jpg").assertExists()
    }

    /** Ignorés : les dossiers entiers et ce qui n'a pas pu être lu sont dits comme tels. */
    @Test
    fun ignored_items_open_their_list() {
        analyses.value = mapOf(
            FakeIds.JOB_PHOTOS to conflicts(0).copy(
                ignored = listOf(IgnoredFile("cache", isDirectory = true, sizeBytes = null), IgnoredFile("lien.txt", false, null, unreadable = true)),
            ),
        )
        vm.nav.open(Screen.Analyse(FakeIds.JOB_PHOTOS))
        showShell()
        rule.onNodeWithText("2 éléments ignorés").performSemanticsAction(SemanticsActions.OnClick)
        pass(1_000)
        rule.onNodeWithText("Exclu par les filtres · 1").assertExists()
        rule.onNodeWithText("Dossier entier · /").assertExists()
        rule.onNodeWithText("Illisible ou non suivi, laissé tel quel · 1").assertExists()
    }

    /** Une synchro du job tourne et aucune analyse n'est prête : la page ne prétend pas comparer, elle mène à la synchro. */
    @Test
    fun a_running_job_is_said_instead_of_a_comparison() {
        vm.nav.open(Screen.Analyse(FakeIds.JOB_DOCUMENTS))
        showShell()
        rule.onNodeWithText("Comparaison en cours…").assertDoesNotExist()
        rule.onNodeWithText("Voir la synchro").performSemanticsAction(SemanticsActions.OnClick)
        pass()
        assertEquals(Screen.EnCours(FakeIds.JOB_DOCUMENTS), vm.nav.current)
    }

    /** En pause mais arrêtée par Android, rien ne tourne : comparer reste possible (et « Synchroniser » lève la pause). */
    @Test
    fun a_pause_at_rest_does_not_prevent_the_comparison() {
        val job = FakeIds.JOB_DOCUMENTS
        val run = repo.runs.value.getValue(job).copy(paused = true, atRest = true)
        runs = MutableStateFlow(mapOf(job to run))
        vm.nav.open(Screen.Analyse(job))
        showShell()
        rule.onNodeWithText("Comparaison en cours…").assertIsDisplayed()
        assertTrue(job in analyzed)
    }
}
