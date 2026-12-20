package com.allsync.data.config

import androidx.room3.withWriteTransaction
import com.allsync.data.AppSettings
import com.allsync.data.MobileDataUse
import com.allsync.data.SettingsRepository
import com.allsync.data.ThemeMode
import com.allsync.data.db.AllSyncDatabase
import com.allsync.data.db.JobEntity
import com.allsync.data.db.StorageEntity
import com.allsync.data.model.ConflictPolicy
import com.allsync.data.model.NotifyWhen
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageType
import com.allsync.data.model.SyncInterval
import com.allsync.data.model.SyncMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * Export / import JSON (lot E, format docs/spec/etape2.md §10.2). Signature du constructeur figée (AppContainer).
 *
 * L'export ne contient jamais de mot de passe, de clé, d'empreinte épinglée, d'historique ni d'état de synchro.
 * L'import ajoute (rien n'est remplacé ni supprimé) : un nom déjà pris reçoit « (2) », « (3) »…, la référence
 * `phone` désigne le Téléphone de cet appareil, et les stockages qui demandent un mot de passe ou une clé sont listés
 * dans [ImportResult.storagesNeedingSecret]. Les réglages du fichier remplacent ceux de l'app.
 */
class JsonConfigTransfer(
    private val db: AllSyncDatabase,
    private val settings: SettingsRepository,
    private val now: () -> Instant = Instant::now,
) : ConfigTransfer {

    override suspend fun export(): String = withContext(Dispatchers.IO) {
        val s = settings.settings.first()
        val storages = db.storages().all().sortedBy { it.position }
        val refs = storages.associate { it.id to if (it.type == StorageType.PHONE.name) PHONE_REF else "s${it.id}" }
        val jobs = db.jobs().all().sortedBy { it.position }
        JSONObject()
            .put("format", FORMAT)
            .put("version", VERSION)
            .put("exportedAt", now().truncatedTo(ChronoUnit.SECONDS).toString())
            .put("settings", settingsJson(s))
            .put("storages", JSONArray(storages.filter { it.type != StorageType.PHONE.name }.map { storageJson(it, refs.getValue(it.id)) }))
            .put("jobs", JSONArray(jobs.mapNotNull { j -> jobJson(j, refs) }))
            .toString(2)
    }

    override suspend fun import(json: String): ImportResult = withContext(Dispatchers.IO) {
        // Tout est lu et vérifié avant la première écriture : un fichier invalide ne laisse rien à moitié importé.
        val plan = parse(json)
        // Stockages et jobs ensemble ou pas du tout ; les réglages, déjà vérifiés, ensuite.
        val (jobs, needingSecret) = db.withWriteTransaction {
            val storageDao = db.storages()
            val jobDao = db.jobs()
            val existingStorages = storageDao.all()
            val phoneId = existingStorages.firstOrNull { it.type == StorageType.PHONE.name }?.id
            val takenStorageNames = existingStorages.map { it.name }.toMutableList()
            val takenJobNames = jobDao.all().map { it.name }.toMutableList()
            val nowMs = now().toEpochMilli()

            val ids = mutableMapOf<String, Long>()
            phoneId?.let { ids[PHONE_REF] = it }
            val needingSecret = mutableListOf<Long>()
            var position = storageDao.nextPosition()
            for ((ref, entity) in plan.storages) {
                val name = uniqueName(entity.name, takenStorageNames).also(takenStorageNames::add)
                val id = storageDao.insert(entity.copy(id = 0, name = name, position = position++, createdAt = nowMs))
                ids[ref] = id
                if (entity.auth != StorageAuth.None.name) needingSecret += id
            }

            var jobs = 0
            var jobPosition = jobDao.nextPosition()
            for (j in plan.jobs) {
                val source = ids[j.sourceRef] ?: continue
                val destination = ids[j.destinationRef] ?: continue
                val name = uniqueName(j.entity.name, takenJobNames).also(takenJobNames::add)
                jobDao.insert(
                    j.entity.copy(
                        id = 0, name = name, sourceStorageId = source, destinationStorageId = destination,
                        position = jobPosition++, createdAt = nowMs,
                    ),
                )
                jobs++
            }
            jobs to needingSecret
        }
        plan.settings?.let { applySettings(it) }
        ImportResult(storages = plan.storages.size, jobs = jobs, storagesNeedingSecret = needingSecret)
    }

    // ---- Export -----------------------------------------------------------------------------------------------------

    private fun settingsJson(s: AppSettings) = JSONObject()
        .put("theme", s.theme.name)
        .put("dynamicColor", s.dynamicColor)
        .put("backgroundSync", s.backgroundSync)
        .put("mobileData", s.mobileData.name)
        .put("notifyIssues", s.notifyIssues)

    private fun storageJson(e: StorageEntity, ref: String) = JSONObject()
        .put("ref", ref)
        .put("type", e.type)
        .put("name", e.name)
        .put("host", e.host ?: JSONObject.NULL)
        .put("port", e.port ?: JSONObject.NULL)
        .put("username", e.username ?: JSONObject.NULL)
        .put("share", e.share ?: JSONObject.NULL)
        .put("domain", e.domain ?: JSONObject.NULL)
        .put("secure", e.secure)
        .put("implicitTls", e.implicitTls)
        .put("passiveMode", e.passiveMode)
        .put("auth", e.auth)

    private fun jobJson(j: JobEntity, refs: Map<Long, String>): JSONObject? {
        val source = refs[j.sourceStorageId] ?: return null
        val destination = refs[j.destinationStorageId] ?: return null
        return JSONObject()
            .put("name", j.name)
            .put("source", JSONObject().put("storage", source).put("path", j.sourcePath))
            .put("destination", JSONObject().put("storage", destination).put("path", j.destinationPath))
            .put("mode", j.mode)
            .put("enabled", j.enabled)
            .put(
                "triggers",
                JSONObject()
                    .put("scheduled", j.scheduled)
                    .put("intervalMinutes", j.intervalMinutes)
                    .put("wifiOnly", j.wifiOnly)
                    .put("chargingOnly", j.chargingOnly)
                    .put("onNewFile", j.onNewFile),
            )
            .put(
                "filters",
                JSONObject()
                    .put("include", JSONArray(lines(j.includeGlobs)))
                    .put("exclude", JSONArray(lines(j.excludeGlobs))),
            )
            .put(
                "options",
                JSONObject()
                    .put("conflictPolicy", j.conflictPolicy)
                    .put("keepVersions", j.keepVersions)
                    .put("compareByHash", j.compareByHash)
                    .put("notify", j.notifyWhen),
            )
    }

    // ---- Import -----------------------------------------------------------------------------------------------------

    private class PlannedJob(val entity: JobEntity, val sourceRef: String, val destinationRef: String)

    /** Réglages lus et vérifiés dans [parse] ; null = absent du fichier, laissé tel quel. */
    private class ImportedSettings(
        val theme: ThemeMode?,
        val dynamicColor: Boolean?,
        val backgroundSync: Boolean?,
        val mobileData: MobileDataUse?,
        val notifyIssues: Boolean?,
    )

    private class Plan(
        val settings: ImportedSettings?,
        val storages: List<Pair<String, StorageEntity>>,
        val jobs: List<PlannedJob>,
    )

    private fun parse(json: String): Plan = try {
        val root = JSONObject(json.trimStart('\uFEFF'))
        if (root.optString("format") != FORMAT) throw ConfigFormatException("Ce fichier n'est pas un export AllSync")
        val version = root.optInt("version", -1)
        if (version < 1) throw ConfigFormatException("Version manquante")
        if (version > VERSION) throw ConfigFormatException("Export d'une version plus récente d'AllSync ($version)")

        val storages = mutableListOf<Pair<String, StorageEntity>>()
        val refs = mutableSetOf(PHONE_REF)
        root.optJSONArray("storages")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val ref = o.getString("ref")
                if (!refs.add(ref)) throw ConfigFormatException("Référence de stockage en double : $ref")
                storages += ref to storageEntity(o)
            }
        }
        val jobs = mutableListOf<PlannedJob>()
        root.optJSONArray("jobs")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val src = o.getJSONObject("source")
                val dst = o.getJSONObject("destination")
                val srcRef = src.getString("storage")
                val dstRef = dst.getString("storage")
                if (srcRef !in refs || dstRef !in refs) throw ConfigFormatException("Job « ${o.optString("name")} » : stockage inconnu")
                jobs += PlannedJob(jobEntity(o, path(src), path(dst)), srcRef, dstRef)
            }
        }
        Plan(root.optJSONObject("settings")?.let(::importedSettings), storages, jobs)
    } catch (e: JSONException) {
        throw ConfigFormatException("JSON invalide", e)
    } catch (e: IllegalArgumentException) {
        throw ConfigFormatException(e.message ?: "Valeur invalide", e)
    }

    private fun storageEntity(o: JSONObject): StorageEntity {
        val type = enumValue<StorageType>(o.getString("type"))
        require(type != StorageType.PHONE) { "Le téléphone ne s'importe pas" }
        val auth = o.optStringOrNull("auth")?.let { enumValue<StorageAuth>(it) }
            ?: if (o.optStringOrNull("username") != null) StorageAuth.Password else StorageAuth.None
        val port = if (o.isNull("port")) type.defaultPort else o.getInt("port")
        require(port == null || port in 1..65535) { "Port invalide : $port" }
        return StorageEntity(
            type = type.name,
            name = name(o),
            host = o.optStringOrNull("host"),
            port = port,
            username = o.optStringOrNull("username"),
            share = o.optStringOrNull("share"),
            domain = o.optStringOrNull("domain"),
            secure = o.optBoolean("secure", false),
            implicitTls = o.optBoolean("implicitTls", false),
            passiveMode = o.optBoolean("passiveMode", true),
            auth = auth.name,
        )
    }

    private fun jobEntity(o: JSONObject, source: String, destination: String): JobEntity {
        val t = o.optJSONObject("triggers") ?: JSONObject()
        val f = o.optJSONObject("filters") ?: JSONObject()
        val opt = o.optJSONObject("options") ?: JSONObject()
        val interval = t.optLong("intervalMinutes", SyncInterval.Hourly.minutes)
        require(SyncInterval.entries.any { it.minutes == interval }) { "Intervalle inconnu : $interval" }
        return JobEntity(
            name = name(o),
            sourceStorageId = 0,
            sourcePath = source,
            destinationStorageId = 0,
            destinationPath = destination,
            mode = enumValue<SyncMode>(o.getString("mode")).name,
            enabled = o.optBoolean("enabled", true),
            scheduled = t.optBoolean("scheduled", true),
            intervalMinutes = interval,
            wifiOnly = t.optBoolean("wifiOnly", true),
            chargingOnly = t.optBoolean("chargingOnly", false),
            onNewFile = t.optBoolean("onNewFile", false),
            includeGlobs = strings(f.optJSONArray("include")).joinToString("\n"),
            excludeGlobs = strings(f.optJSONArray("exclude")).joinToString("\n"),
            conflictPolicy = enumValue<ConflictPolicy>(opt.optString("conflictPolicy", ConflictPolicy.Ask.name)).name,
            keepVersions = opt.optInt("keepVersions", 5).coerceIn(0, 10),
            compareByHash = opt.optBoolean("compareByHash", false),
            notifyWhen = enumValue<NotifyWhen>(opt.optString("notify", NotifyWhen.OnError.name)).name,
        )
    }

    private fun importedSettings(o: JSONObject): ImportedSettings {
        fun bool(key: String): Boolean? = if (!o.has(key) || o.isNull(key)) null else o.getBoolean(key)
        return ImportedSettings(
            theme = o.optStringOrNull("theme")?.let { v -> ThemeMode.entries.firstOrNull { it.name == v } },
            dynamicColor = bool("dynamicColor"),
            backgroundSync = bool("backgroundSync"),
            mobileData = o.optStringOrNull("mobileData")?.let { v -> MobileDataUse.entries.firstOrNull { it.name == v } },
            notifyIssues = bool("notifyIssues"),
        )
    }

    private suspend fun applySettings(o: ImportedSettings) {
        o.theme?.let { settings.setTheme(it) }
        o.dynamicColor?.let { settings.setDynamicColor(it) }
        o.backgroundSync?.let { settings.setBackgroundSync(it) }
        o.mobileData?.let { settings.setMobileData(it) }
        o.notifyIssues?.let { settings.setNotifyIssues(it) }
    }

    private fun name(o: JSONObject): String =
        o.getString("name").trim().also { require(it.isNotEmpty()) { "Nom vide" } }

    private fun path(o: JSONObject): String {
        val p = o.getString("path").trim()
        require(p.startsWith("/") && "\u0000" !in p) { "Chemin invalide : $p" }
        return p
    }

    private fun strings(arr: JSONArray?): List<String> =
        if (arr == null) emptyList() else (0 until arr.length()).map { arr.getString(it).trim() }.filter { it.isNotEmpty() }

    private fun lines(text: String): List<String> = text.lines().map { it.trim() }.filter { it.isNotEmpty() }

    private inline fun <reified E : Enum<E>> enumValue(name: String): E =
        enumValues<E>().firstOrNull { it.name == name } ?: throw IllegalArgumentException("Valeur inconnue : $name")

    private fun JSONObject.optStringOrNull(key: String): String? =
        if (!has(key) || isNull(key)) null else getString(key).trim().ifEmpty { null }

    companion object {
        const val FORMAT = "allsync-config"
        const val VERSION = 1
        const val PHONE_REF = "phone"

        /** « NAS », puis « NAS (2) », « NAS (3) »… si le nom est déjà pris (sans tenir compte de la casse). */
        internal fun uniqueName(name: String, taken: Collection<String>): String {
            fun free(n: String) = taken.none { it.equals(n, ignoreCase = true) }
            if (free(name)) return name
            var i = 2
            while (!free("$name ($i)")) i++
            return "$name ($i)"
        }
    }
}
