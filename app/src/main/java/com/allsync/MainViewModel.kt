package com.allsync

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.allsync.data.AllSyncRepository
import com.allsync.data.AppSettings
import com.allsync.data.SettingsRepository
import com.allsync.data.model.Job
import com.allsync.data.model.JobDraft
import com.allsync.nav.NavState
import com.allsync.nav.Navigator
import com.allsync.nav.Screen
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** État de l'app partagé par tous les écrans : réglages, données, navigation et brouillon du job en préparation. */
class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val g = app as AllSyncApplication

    /** Null tant que DataStore n'a pas répondu (rien n'est dessiné avant, pour ne pas flasher l'accueil). */
    val settings: StateFlow<AppSettings?> = g.settings.settings.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Stockages, jobs, historique, synchros (StateFlow). */
    val repository: AllSyncRepository = g.repository

    val nav = Navigator()

    private val _draft = MutableStateFlow(JobDraft())

    /** Le job que préparent les écrans Nouveau job 1 à 3 et Dossier. */
    val draft: StateFlow<JobDraft> = _draft.asStateFlow()

    /**
     * Le brouillon tel qu'il était à l'ouverture de l'assistant (nouveau job ou modification), pour savoir si
     * l'utilisateur a changé quelque chose avant de le fermer (« Abandonner ce job ? »).
     */
    var draftBaseline: JobDraft = JobDraft()
        private set

    init {
        // Une synchro finie remplace son écran « Synchro en cours » par « Synchro terminée ».
        viewModelScope.launch {
            repository.finishedRuns.collect { nav.onSyncFinished(it.jobId, it.runId) }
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

    // ---- Brouillon de job ----------------------------------------------------------------------------------------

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
        _draft.value = JobDraft.from(job)
        draftBaseline = _draft.value
        nav.open(
            when (step) {
                1 -> Screen.Nouveau1(editJobId = jobId)
                2 -> Screen.Nouveau2(editJobId = jobId)
                else -> Screen.Nouveau3(editJobId = jobId)
            },
        )
    }

    fun updateDraft(transform: (JobDraft) -> JobDraft) = _draft.update(transform)

    /**
     * Enregistre le brouillon : crée le job (« Créer le job », l'assistant laisse place au Détail du job) ou applique la
     * modification (« Enregistrer », retour au Détail). Sans effet si le brouillon est incomplet. L'écriture se fait
     * hors du fil principal ; la navigation suit une fois le job enregistré.
     */
    fun saveDraft() {
        val d = _draft.value
        if (!d.isComplete) return
        val source = d.source ?: return
        val destination = d.destination ?: return
        val existing = d.editJobId?.let(repository::job)
        val job = (existing ?: Job(id = 0, name = d.name, source = source, destination = destination, mode = d.mode)).copy(
            name = d.name.trim(), source = source, destination = destination, mode = d.mode,
            triggers = d.triggers, filters = d.filters, options = d.options,
        )
        viewModelScope.launch {
            val id = repository.saveJob(job)
            if (existing == null) nav.finishWizard(id) else nav.back()
        }
    }
}
