package com.allsync

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.allsync.data.AllSyncRepository
import com.allsync.data.AppSettings
import com.allsync.data.EncryptedFolderChangeException
import com.allsync.data.EncryptionPasswordNotSavedException
import com.allsync.data.SecretNotSavedException
import com.allsync.data.SettingsRepository
import com.allsync.data.config.ImportResult
import com.allsync.di.AppContainer
import com.allsync.data.model.Job
import com.allsync.data.model.JobDraft
import com.allsync.data.model.JobInvalidReason
import com.allsync.data.model.JobOverlap
import com.allsync.data.model.overlaps
import com.allsync.data.model.Storage
import com.allsync.storage.StorageSecret
import com.allsync.nav.NavState
import com.allsync.nav.Navigator
import com.allsync.nav.Screen
import com.allsync.nav.Tab
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import com.allsync.notify.UpdateNotifier
import com.allsync.update.AppUpdater
import com.allsync.update.UpdateInfo
import com.allsync.update.UpdateState
import com.allsync.ui.screens.config.StorageForm
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import android.net.Uri

/** Un export de configuration dépasse rarement quelques dizaines de Kio : au-delà de 4 Mio, ce n'en est pas un. */
private const val MAX_CONFIG_BYTES = 4 * 1024 * 1024

private fun java.io.InputStream.readBytes(limit: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(8192)
    while (true) {
        val n = read(buf)
        if (n < 0) break
        out.write(buf, 0, n)
        if (out.size() > limit) error("Fichier trop gros")
    }
    return out.toByteArray()
}

/** État de l'app partagé par tous les écrans : réglages, données, navigation et brouillon du job en préparation. */
class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val g = app as AllSyncApplication

    /** Null tant que DataStore n'a pas répondu (rien n'est dessiné avant, pour ne pas flasher l'accueil). */
    val settings: StateFlow<AppSettings?> = g.settings.settings.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Stockages, jobs, historique, synchros (StateFlow). */
    val repository: AllSyncRepository = g.repository

    val nav = Navigator()

    /** Les objets partagés (mises à jour, état du système, planification, import / export). */
    val container: AppContainer get() = g.container

    private var lastStorageRefresh = 0L

    /**
     * Revérifie la joignabilité des stockages réseau et l'espace libre du téléphone (Tableau de bord, Stockages).
     * Au plus une fois par minute, sauf [force] (« Réessayer »).
     */
    fun refreshStorages(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastStorageRefresh < 60_000) return
        lastStorageRefresh = now
        repository.refreshStorages()
        val phone = repository.storages.value.firstOrNull { it.isPhone } ?: return
        viewModelScope.launch { runCatching { repository.testStorage(phone) } }
    }

    /** Écrit l'export de la configuration (JSON, sans secret) dans [uri] choisi par « Enregistrer sous ». */
    fun exportConfigTo(uri: Uri, onDone: (ok: Boolean) -> Unit) {
        viewModelScope.launch {
            val ok = runCatching {
                val json = repository.exportConfig()
                withContext(Dispatchers.IO) {
                    g.contentResolver.openOutputStream(uri, "wt")?.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                        ?: error("Fichier inaccessible")
                }
            }.isSuccess
            onDone(ok)
        }
    }

    /**
     * Ajoute la configuration lue dans [uri] (Réglages, Bienvenue) puis replanifie les jobs. [onDone] reçoit le bilan,
     * ou null si le fichier n'est pas un export AllSync lisible.
     */
    fun importConfigFrom(uri: Uri, onDone: (ImportResult?) -> Unit) {
        viewModelScope.launch {
            val result = try {
                val json = withContext(Dispatchers.IO) {
                    g.contentResolver.openInputStream(uri)?.use { input ->
                        val bytes = input.readBytes(MAX_CONFIG_BYTES)
                        String(bytes, Charsets.UTF_8)
                    } ?: error("Fichier inaccessible")
                }
                repository.importConfig(json)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (result != null) runCatching { container.scheduler.rescheduleAll() }
            onDone(result)
        }
    }

    /** Synchro en arrière-plan allumée ou coupée : enregistrée, puis les planifications suivent. */
    fun setBackgroundSync(enabled: Boolean) {
        viewModelScope.launch {
            g.settings.setBackgroundSync(enabled)
            runCatching { container.scheduler.rescheduleAll() }
        }
    }

    /** De retour dans l'app : l'optimisation de batterie a pu changer, et avec elle la précision des alarmes à heure fixe. */
    fun rearmDaily() {
        viewModelScope.launch { runCatching { container.scheduler.rearmDaily() } }
    }

    private val _draft = MutableStateFlow(JobDraft())

    /** Le job que préparent les écrans Nouveau job 1 à 3 et Dossier. */
    val draft: StateFlow<JobDraft> = _draft.asStateFlow()

    /**
     * Le brouillon tel qu'il était à l'ouverture de l'assistant (nouveau job ou modification), pour savoir si
     * l'utilisateur a changé quelque chose avant de le fermer (« Abandonner ce job ? »).
     */
    var draftBaseline: JobDraft = JobDraft()
        private set

    /**
     * Les synchros que « Synchro en cours » a montrées, par id de job, tant que la page est ouverte : une rotation ou
     * une page passée par-dessus ne la font pas repartir de « Démarrage… » quand la synchro n'existe plus.
     */
    val shownRuns = mutableMapOf<Long, Long>()

    /** La page montre [runId]. Sans effet si elle est en train de se fermer : la prochaine synchro repartira de zéro. */
    fun showRun(jobId: Long, runId: Long) {
        if (Screen.EnCours(jobId) in nav.state.value.stack) shownRuns[jobId] = runId
    }

    init {
        viewModelScope.launch {
            nav.state.collect { s -> shownRuns.keys.retainAll { Screen.EnCours(it) in s.stack } }
        }
        // Une synchro finie remplace son écran « Synchro en cours » par « Synchro terminée ».
        viewModelScope.launch {
            repository.finishedRuns.collect { nav.onSyncFinished(it.jobId, it.runId) }
        }
    }

    // ---- Mise à jour au démarrage -------------------------------------------------------------------------------

    private val _updateDialog = MutableStateFlow(false)

    /** La fenêtre « Une mise à jour est disponible » est ouverte (elle suit ensuite l'état du téléchargement). */
    val updateDialog: StateFlow<Boolean> = _updateDialog.asStateFlow()

    fun hideUpdateDialog() { _updateDialog.value = false }

    /** Toucher la notification « Version X disponible » : rouvre la fenêtre si la version est toujours à proposer. */
    fun showUpdateDialog() {
        viewModelScope.launch {
            val updater = container.updater
            if (updater.state.value !is UpdateState.Available) {
                runCatching { updater.check() }
                updater.forgetFailedCheck()
            }
            if (updater.state.value is UpdateState.Available) _updateDialog.value = true
        }
    }

    /**
     * Télécharge puis installe [info] dans la portée de l'app : masquer la fenêtre, quitter Réglages ou tourner le
     * téléphone ne l'arrête pas. S'il faut ensuite l'utilisateur (autorisation d'installer, échec), la fenêtre revient.
     */
    fun downloadUpdate(info: UpdateInfo) = runUpdate { download(info) }

    /** De retour dans l'app : reprend une installation qui attendait l'autorisation d'installer des apps. */
    fun resumeUpdateInstall() {
        val waiting = container.updater.state.value as? UpdateState.NeedsPermission ?: return
        if (container.updater.canInstall()) runUpdate { install(waiting.info) }
    }

    /** « Vérifier » de Réglages. */
    fun checkUpdate() {
        g.appScope.launch(Dispatchers.Main) { container.updater.check() }
    }

    private fun runUpdate(step: suspend AppUpdater.() -> Unit) {
        val updater = container.updater
        val dialog = _updateDialog
        g.appScope.launch(Dispatchers.Main) {
            updater.step()
            val s = updater.state.value
            if (s is UpdateState.NeedsPermission || s is UpdateState.Failed) dialog.value = true
        }
    }

    init {
        // À chaque lancement : une release GitHub plus récente est proposée dans une fenêtre, avec ses nouveautés.
        // Hors ligne ou GitHub injoignable : silence, « Vérifier » des Réglages reste là.
        viewModelScope.launch {
            val updater = container.updater
            runCatching { updater.check() }
            updater.forgetFailedCheck()
            if (updater.state.value is UpdateState.Available) _updateDialog.value = true
            else if (updater.state.value is UpdateState.UpToDate) UpdateNotifier.cancel(getApplication())
        }
    }

    /** Modifie les réglages (DataStore), hors du fil principal. */
    fun updateSettings(block: suspend SettingsRepository.() -> Unit) {
        viewModelScope.launch { g.settings.block() }
    }

    /**
     * Fin du parcours d'accueil : l'app s'ouvre sur l'Accueil, ou directement sur [then] (« Créer un job vide », idée de
     * premier job).
     */
    fun finishOnboarding(then: Screen? = null) {
        nav.reset(NavState())
        if (then != null) nav.open(then)
        updateSettings { setOnboardingDone() }
    }

    // ---- Notifications ------------------------------------------------------------------------------------------

    /**
     * Notification « synchro en cours » : Détail du job, puis Synchro en cours (ou le Détail seul si elle est finie).
     * Si un job ou un stockage est en cours de saisie, la page s'ouvre par-dessus : le retour y ramène.
     */
    fun openRun(jobId: Long) = whenJobLoaded(jobId) {
        val running = repository.runs.value.containsKey(jobId)
        if (nav.state.value.hasUnsavedWork) return@whenJobLoaded nav.push(if (running) Screen.EnCours(jobId) else Screen.Job(jobId))
        nav.reset(NavState(tab = Tab.Jobs))
        nav.open(Screen.Job(jobId))
        if (running) nav.open(Screen.EnCours(jobId))
    }

    /** Notification de fin : Détail du job, puis Synchro terminée de l'exécution [runId]. */
    fun openResult(jobId: Long, runId: Long) = whenJobLoaded(jobId) {
        if (nav.state.value.hasUnsavedWork) return@whenJobLoaded nav.push(if (runId > 0) Screen.Termine(runId) else Screen.Job(jobId))
        nav.reset(NavState(tab = Tab.Jobs))
        nav.open(Screen.Job(jobId))
        if (runId > 0) nav.open(Screen.Termine(runId))
    }

    /** Appui long sur la tuile « Synchro auto » : Réglages. Par-dessus une saisie en cours, sans la jeter. */
    fun openSettings() {
        if (nav.current == Screen.Reglages) return
        if (nav.state.value.hasUnsavedWork) return nav.push(Screen.Reglages)
        nav.reset()
        nav.open(Screen.Reglages)
    }

    private companion object {
        const val JOB_LOAD_TIMEOUT_MS = 5_000L
    }

    /**
     * Après un démarrage à froid (notification touchée, processus tué), la liste des jobs n'est pas encore lue : on
     * l'attend (quelques secondes au plus) plutôt que d'ouvrir le tableau de bord. Rien si le job n'existe plus.
     */
    private fun whenJobLoaded(jobId: Long, open: () -> Unit) {
        if (repository.job(jobId) != null) return open()
        viewModelScope.launch {
            val found = withTimeoutOrNull(JOB_LOAD_TIMEOUT_MS) { repository.jobs.first { list -> list.any { it.id == jobId } } }
            if (found != null) open()
        }
    }

    // ---- Historique d'un job -----------------------------------------------------------------------------------------

    private val _historyJob = MutableStateFlow<Long?>(null)

    /** Le job que montre seul l'Historique (puce « Job : X »), null pour tous. */
    val historyJob: StateFlow<Long?> = _historyJob.asStateFlow()

    /** « Voir le journal » de Synchro terminée : l'Historique, sur les synchros de [jobId]. */
    fun openJournal(jobId: Long) {
        nav.open(Screen.Historique)
        // Une saisie recouverte ramène à elle au lieu de l'Historique : rien à filtrer alors.
        val shown = nav.state.value.let { it.tab == Tab.History && it.stack.isEmpty() }
        if (shown) {
            _historyJob.value = jobId
            _journalOpened.value = true
        }
    }

    private val _journalOpened = MutableStateFlow(false)

    /** « Voir le journal » vient d'ouvrir l'Historique : il repart de « Tous », en haut, puis [journalShown]. */
    val journalOpened: StateFlow<Boolean> = _journalOpened.asStateFlow()

    fun journalShown() { _journalOpened.value = false }

    fun clearHistoryJob() { _historyJob.value = null }

    init {
        // Ouvert depuis le dock, l'Historique montre tout : le job choisi ne vaut que tant qu'on reste sur l'onglet.
        viewModelScope.launch {
            nav.state.map { it.tab }.distinctUntilChanged().collect { if (it != Tab.History) clearHistoryJob() }
        }
    }

    // ---- Formulaire de stockage --------------------------------------------------------------------------------------

    /** Un formulaire par page ouverte : une notification touchée pendant une saisie peut mener à un deuxième. */
    private val storageForms = mutableMapOf<Screen.AjoutStockage, StorageForm>()

    /** « Ajouter un stockage » ouvert par-dessus le premier lancement (hors de la pile de pages). */
    val onboardingStorage = MutableStateFlow<Screen.AjoutStockage?>(null)

    /**
     * Le formulaire de la page [args], créé une fois par [create] puis gardé ici tant que la page est ouverte : il
     * survit à une rotation et à une page ouverte par-dessus, mot de passe et clé compris, qui ne quittent ainsi jamais
     * la mémoire (rien dans l'état sauvegardé par Android).
     */
    internal fun storageForm(args: Screen.AjoutStockage, create: () -> StorageForm): StorageForm =
        storageForms.getOrPut(args, create)

    /** Oublie [form] à la fermeture de sa page ; faux s'il était déjà fermé (rien à refermer alors). */
    internal fun releaseStorageForm(form: StorageForm): Boolean = storageForms.entries.removeAll { it.value === form }

    /** La page [args] est celle qu'on voit (en haut de la pile, ou par-dessus le premier lancement). */
    internal fun isShowing(args: Screen.AjoutStockage): Boolean = nav.current == args || onboardingStorage.value == args

    /** Teste [form] ; le test vit avec le ViewModel, une rotation ne le perd pas. */
    internal fun testStorageForm(form: StorageForm, existing: Storage?) {
        val storage = form.toStorage(existing)
        val secret = form.secret()
        form.startTest(viewModelScope) { repository.testStorage(storage, secret) }
    }

    /**
     * Enregistre [form] dans la portée de l'app : quitter la page pendant qu'une synchro s'arrête (30 s au plus) ne perd
     * plus la modification. La page se ferme elle-même en voyant [StorageForm.savedId].
     */
    internal fun saveStorageForm(form: StorageForm, existing: Storage?) {
        if (form.saving) return
        form.saving = true
        form.secretNotSaved = false
        val storage = form.toStorage(existing)
        val secret = form.secret()
        g.appScope.launch(Dispatchers.Main) {
            try {
                form.savedId = repository.saveStorage(storage, secret)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SecretNotSavedException) {
                form.keepWithoutSecret(e.storageId)
                val key = secret is StorageSecret.SshKey
                sayIfClosed(form, if (key) R.string.cfg_add_key_not_saved else R.string.cfg_add_password_not_saved)
            } catch (e: Exception) {
                form.saving = false
                form.saveFailed = true
                sayIfClosed(form, R.string.cfg_add_save_failed_text)
            }
        }
    }

    private val _messages = Channel<Int>(Channel.BUFFERED)

    /** Textes à dire en bas de l'écran, quand la page qui les dirait n'est plus là. */
    val messages: Flow<Int> = _messages.receiveAsFlow()

    /** Page quittée pendant l'enregistrement : son échec n'a plus que ce message pour être dit. */
    private fun sayIfClosed(form: StorageForm, text: Int) {
        if (storageForms.values.none { it === form }) _messages.trySend(text)
    }

    init {
        // La page du formulaire a quitté la pile (retour, dock, assistant fermé) : son mot de passe est oublié.
        viewModelScope.launch {
            combine(nav.state, onboardingStorage) { s, o -> s.stack + listOfNotNull(o) }.collect { open ->
                storageForms.keys.retainAll { it in open }
            }
        }
    }

    // ---- Brouillon de job ----------------------------------------------------------------------------------------

    /**
     * Les brouillons, avec leur état de départ, des assistants recouverts par un autre, du plus ancien au plus récent :
     * notification touchée pendant une saisie, puis « Modifier » sur le Détail du job qu'elle a ouvert.
     */
    private val coveredDrafts = ArrayDeque<Pair<JobDraft, JobDraft>>()

    init {
        // L'assistant du dessus est fermé, quelle que soit la façon : celui qu'il recouvrait retrouve son brouillon.
        viewModelScope.launch {
            nav.state.collect { s ->
                while (coveredDrafts.isNotEmpty() && coveredDrafts.size >= s.wizards) {
                    val (draft, baseline) = coveredDrafts.removeLast()
                    draftBaseline = baseline
                    _draft.value = draft
                }
            }
        }
    }

    /** Ouvre [page] sur le brouillon [draft], sans perdre celui d'un assistant déjà ouvert dessous. */
    private fun openWizard(draft: JobDraft, page: Screen) {
        val open = nav.state.value
        if (page !in open.stack) {
            if (open.wizards > 0) coveredDrafts.addLast(_draft.value to draftBaseline)
            draftBaseline = draft
            _draft.value = draft
        }
        nav.open(page)
    }

    /**
     * Le job de [saved] vient d'être enregistré : une modification du même job, recouverte par celle-ci, repart de lui et
     * n'y ajoute que ce qui y a été changé. Sinon l'enregistrer ensuite remettrait l'ancienne méthode sans rien dire.
     */
    private fun rebase(covered: Pair<JobDraft, JobDraft>, saved: JobDraft): Pair<JobDraft, JobDraft> {
        val (draft, baseline) = covered
        if (saved.editJobId == null || draft.editJobId != saved.editJobId) return covered
        fun <T> pick(field: JobDraft.() -> T): T = if (draft.field() == baseline.field()) saved.field() else draft.field()
        return draft.copy(
            name = pick { name }, remote = pick { remote }, local = pick { local }, method = pick { method },
            triggers = pick { triggers }, filters = pick { filters }, options = pick { options },
            encryptionPassword = pick { encryptionPassword },
        ) to saved
    }

    /**
     * L'assistant n° [rank] a enregistré [saved] : il se ferme où qu'il soit dans la pile, une notification touchée
     * entre-temps ayant pu poser une page, voire un autre assistant, par-dessus. [created] : le job créé, montré à sa place.
     */
    private fun closeSavedWizard(rank: Int, saved: JobDraft, created: Long?) {
        if (nav.state.value.wizards > rank) {
            coveredDrafts.removeAt(rank - 1)
            val (draft, baseline) = rebase(_draft.value to draftBaseline, saved)
            draftBaseline = baseline
            _draft.value = draft
        }
        coveredDrafts.replaceAll { rebase(it, saved) }
        nav.closeWizard(rank, created?.let { Screen.Job(it) })
    }

    /** Prépare un nouveau job à partir de [draft] (idée de premier job pré-remplie), sans ouvrir d'écran. */
    fun startDraft(draft: JobDraft = JobDraft()) {
        _draft.value = draft.copy(editJobId = null)
        draftBaseline = _draft.value
    }

    /** Nouveau job (FAB) : repart de [draft] et ouvre l'étape 1. */
    fun newJob(draft: JobDraft = JobDraft()) {
        startDraft(draft)
        nav.open(Screen.Nouveau1())
    }

    /** Modifier un job depuis son Détail : charge le job dans le brouillon et ouvre l'étape [step] (1 à 3) seule. */
    fun editJob(jobId: Long, step: Int) {
        val job = repository.job(jobId) ?: return
        openWizard(
            JobDraft.from(job),
            when (step) {
                1 -> Screen.Nouveau1(editJobId = jobId)
                2 -> Screen.Nouveau2(editJobId = jobId)
                else -> Screen.Nouveau3(editJobId = jobId)
            },
        )
    }

    /**
     * « Recréer » un job v0.1 à refaire ([Job.invalidReason] : deux dossiers du téléphone, ou deux stockages réseau) :
     * l'étape 1 s'ouvre en modification, avec le nom, la méthode et les réglages du job, et le dossier qui n'est pas du
     * bon côté retiré (le distant si les deux étaient sur le téléphone, le local s'ils étaient tous deux distants).
     * L'étape 1 mène à l'étape 2 (« Suivant ») : la méthode reprise du job et son avertissement de suppression sont
     * revus avant d'enregistrer, jamais depuis l'étape 1. Une fois enregistré avec un dossier de chaque côté, le job
     * redevient valide ; il est réactivé, sauf avec un miroir, qui reste en pause jusqu'à ce que l'utilisateur le
     * réactive ou lance une synchro lui-même (sa première synchro supprimerait du dossier choisi ce qui n'est pas en
     * face).
     */
    fun recreateJob(jobId: Long) {
        val job = repository.job(jobId) ?: return
        val draft = JobDraft.from(job).let {
            when (job.invalidReason) {
                JobInvalidReason.BothOnPhone -> it.copy(remote = null)
                JobInvalidReason.BothRemote -> it.copy(local = null)
                null -> it
            }
        }
        openWizard(draft, Screen.Nouveau1(editJobId = jobId, recreate = true))
    }

    fun updateDraft(transform: (JobDraft) -> JobDraft) = _draft.update(transform)

    private val _savingDraft = MutableStateFlow(false)

    /**
     * Le brouillon s'enregistre : un deuxième appui ne crée pas un deuxième job, et l'assistant ne se ferme pas. Un
     * dossier changé attend d'abord la fin de la synchro du job (30 s au plus).
     */
    val savingDraft: StateFlow<Boolean> = _savingDraft.asStateFlow()

    private val _draftSaveFailed = MutableStateFlow(false)

    /** Le dernier enregistrement du brouillon a échoué : l'assistant le dit. */
    val draftSaveFailed: StateFlow<Boolean> = _draftSaveFailed.asStateFlow()

    fun hideDraftSaveFailed() { _draftSaveFailed.value = false }

    private val _draftPasswordRefused = MutableStateFlow(false)

    /** Le brouillon n'a pas été enregistré : le téléphone n'a pas pu garder le mot de passe de chiffrement. */
    val draftPasswordRefused: StateFlow<Boolean> = _draftPasswordRefused.asStateFlow()

    fun hideDraftPasswordRefused() { _draftPasswordRefused.value = false }

    private val _draftNeedsFolder = MutableStateFlow<EncryptedFolderChangeException?>(null)

    /** Le brouillon n'a pas été enregistré : son chiffrement change, il lui faut un autre dossier distant. */
    val draftNeedsFolder: StateFlow<EncryptedFolderChangeException?> = _draftNeedsFolder.asStateFlow()

    fun hideDraftNeedsFolder() { _draftNeedsFolder.value = null }

    private val _draftOverlap = MutableStateFlow<Pair<JobDraft, List<JobOverlap>>?>(null)

    /**
     * Le brouillon n'a pas été enregistré : son dossier sert aussi à d'autres jobs, et l'un peut supprimer les fichiers de
     * l'autre. L'assistant demande, tant que son brouillon est celui-là : « Enregistrer quand même » ([saveDraft]) ou
     * « Modifier » ([hideDraftOverlap]).
     */
    val draftOverlap: StateFlow<Pair<JobDraft, List<JobOverlap>>?> = _draftOverlap.asStateFlow()

    fun hideDraftOverlap() { _draftOverlap.value = null }

    /**
     * Les dossiers partagés dont il faut avertir avant d'enregistrer [job] : pour un nouveau job, ou un dossier ou une
     * méthode qui changent ; sinon seulement ceux qui n'existaient pas (un filtre retiré), les autres ont été acceptés.
     */
    private fun newOverlaps(job: Job, before: Job?): List<JobOverlap> {
        val storages = repository.storages.value
        val now = job.overlaps(repository.jobs.value, storages)
        if (before == null || !before.isValid || before.method != job.method) return now
        if (before.remote != job.remote || before.local != job.local) return now
        val known = before.overlaps(repository.jobs.value, storages).map { it.other.id to it.side }
        return now.filter { (it.other.id to it.side) !in known }
    }

    /**
     * Enregistre le brouillon : crée le job (« Créer le job », l'assistant laisse place au Détail du job) ou applique la
     * modification (« Enregistrer », retour au Détail). Sans effet si le brouillon est incomplet. L'écriture se fait
     * hors du fil principal ; la navigation suit une fois le job enregistré. Un échec laisse l'assistant ouvert
     * ([draftSaveFailed]), un dossier partagé dangereusement aussi ([draftOverlap]), sauf [despiteOverlap].
     */
    fun saveDraft(despiteOverlap: Boolean = false) {
        val d = _draft.value
        if (!d.isComplete || _savingDraft.value) return
        val remote = d.remote ?: return
        val local = d.local ?: return
        val existing = d.editJobId?.let(repository::job)
        val job = (existing ?: Job(id = 0, name = d.name, remote = remote, local = local, method = d.method)).copy(
            name = d.name.trim(), remote = remote, local = local, method = d.method,
            // Le déclencheur « nouveau fichier » n'observe que le téléphone : seulement si la méthode envoie depuis lui.
            triggers = if (d.method.sendsFromPhone) d.triggers else d.triggers.copy(onNewFile = false),
            filters = d.filters, options = d.options,
        )
        val overlaps = if (despiteOverlap) emptyList() else newOverlaps(job, existing)
        _draftOverlap.value = if (overlaps.isEmpty()) null else d to overlaps
        if (overlaps.isNotEmpty()) return
        _savingDraft.value = true
        val rank = nav.state.value.wizards
        viewModelScope.launch {
            try {
                val id = repository.saveJob(job, d.encryptionPassword)
                // Un job à recréer qui a maintenant un dossier de chaque côté reprend (le dépôt refuse s'il ne l'est pas),
                // sauf un miroir : sa première synchro automatique supprimerait sans confirmation dans un dossier neuf.
                if (existing?.invalidReason != null && !d.method.isMirror) repository.setJobEnabled(id, true)
                // Modification : on ferme toutes les étapes ouvertes (deux pour « Recréer »), retour au Détail.
                closeSavedWizard(rank, JobDraft.from(job).copy(encryptionPassword = d.encryptionPassword), created = id.takeIf { existing == null })
            } catch (e: CancellationException) {
                throw e
            } catch (e: EncryptionPasswordNotSavedException) {
                _draftPasswordRefused.value = true
            } catch (e: EncryptedFolderChangeException) {
                _draftNeedsFolder.value = e
            } catch (e: Exception) {
                _draftSaveFailed.value = true
            } finally {
                _savingDraft.value = false
            }
        }
    }
}
