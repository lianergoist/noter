package dk.rpix.noter.sync

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dk.rpix.noter.BuildConfig
import dk.rpix.noter.NoterApp
import dk.rpix.noter.R
import dk.rpix.noter.core.AuthError
import dk.rpix.noter.core.CertificateError
import dk.rpix.noter.core.CollectionSwitch
import dk.rpix.noter.core.DavClient
import dk.rpix.noter.core.DavError
import dk.rpix.noter.core.LocalNetwork
import dk.rpix.noter.core.NetworkError
import dk.rpix.noter.core.NotCalDavError
import dk.rpix.noter.core.SyncStats
import dk.rpix.noter.core.Syncer
import dk.rpix.noter.data.Account
import dk.rpix.noter.data.RoomNoteStore
import dk.rpix.noter.data.Settings
import dk.rpix.noter.data.SyncError
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface SyncOutcome {
    data class Ok(val stats: SyncStats) : SyncOutcome
    data class Failed(val error: SyncError) : SyncOutcome
}

/** Resultatet af et skift af samling fra listen. */
sealed interface SwitchOutcome {
    /** Skiftet til samlingen [name]; [created] = den er lige oprettet. */
    data class Ok(val name: String, val created: Boolean) : SwitchOutcome
    /** Der findes allerede en samling med det navn; intet er oprettet eller skiftet. */
    data class NameTaken(val name: String) : SwitchOutcome
    /** En note blev gemt, mens den nuværende samling blev synkroniseret; intet er skiftet. */
    data object Unsent : SwitchOutcome
    /** Den nuværende samling kunne ikke synkroniseres (eller samlingen ikke oprettes); intet er skiftet. */
    data class Failed(val error: SyncError) : SwitchOutcome
}

/** Debug-bygget må bruge http til en lokal testserver (se network_security_config). */
fun allowInsecure(url: String): Boolean {
    if (!BuildConfig.DEBUG) return false
    val host = runCatching { Uri.parse(url.trim()).host }.getOrNull()
    return host in setOf("10.0.2.2", "localhost", "127.0.0.1")
}

const val LOCAL_NETWORK_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"

/**
 * Sand, hvis [url] er på lokalnetværket, og Android 17+ vil blokere forbindelsen, fordi appen ikke har
 * ACCESS_LOCAL_NETWORK. Forbindelsen ville ellers bare ende i en timeout (issue #3). Kan slå op i DNS:
 * kald den ikke på hovedtråden.
 */
fun localNetworkBlocked(context: Context, url: String): Boolean =
    Build.VERSION.SDK_INT >= 37 &&
        ContextCompat.checkSelfPermission(context, LOCAL_NETWORK_PERMISSION) != PackageManager.PERMISSION_GRANTED &&
        LocalNetwork.isLocal(url)

fun davClient(account: Account) =
    DavClient(account.url, account.user, account.password, allowInsecure = allowInsecure(account.url))

/** Kører [Syncer] med højst én sync ad gangen og husker resultatet i [Settings]. */
class SyncManager(
    private val context: Context,
    private val store: RoomNoteStore,
    private val settings: Settings,
) {
    private val mutex = Mutex()
    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running

    /** Antal konflikter i en sync, så brugerfladen kan vise en besked. */
    private val _conflicts = MutableSharedFlow<Int>(extraBufferCapacity = 4)
    val conflicts: SharedFlow<Int> = _conflicts

    suspend fun syncNow(): SyncOutcome = mutex.withLock {
        _running.value = true
        try {
            syncLocked()
        } finally {
            _running.value = false
        }
    }

    /** Selve synkroniseringen; kaldes med [mutex] holdt. */
    private suspend fun syncLocked(): SyncOutcome {
        val outcome = withContext(Dispatchers.IO) { runSync() }
        when (outcome) {
            is SyncOutcome.Ok -> {
                settings.recordSuccess(System.currentTimeMillis())
                if (outcome.stats.conflicts > 0) _conflicts.tryEmit(outcome.stats.conflicts)
            }
            is SyncOutcome.Failed -> {
                settings.recordError(outcome.error)
                // Stop de periodiske forsøg, til loginoplysningerne er rettet
                if (outcome.error == SyncError.Auth) SyncScheduler.cancelPeriodic(context)
            }
        }
        return outcome
    }

    private suspend fun runSync(): SyncOutcome {
        val account = settings.account() ?: return SyncOutcome.Failed(SyncError.NotConfigured)
        // Uden tilladelsen ville forsøget bare vente 30 sekunder og fejle som "kan ikke nå serveren"
        if (localNetworkBlocked(context, account.url)) return SyncOutcome.Failed(SyncError.LocalNetwork)
        return try {
            SyncOutcome.Ok(Syncer(store, davClient(account), conflictLabel()).sync())
        } catch (e: Exception) {
            SyncOutcome.Failed(syncError(e) ?: throw e)
        }
    }

    private fun conflictLabel() = context.getString(R.string.conflict_label)

    /** Skift til samlingen [path] på samme konto (SPEC afsnit 5, "Skift samling"). */
    suspend fun switchTo(path: String, name: String): SwitchOutcome =
        switchCollection(name) { SwitchTarget(path, name, created = false) }

    /**
     * Opret en samling med kun VJOURNAL og [name] som visningsnavn under calendar-home-set, og skift
     * til den. Findes der allerede en samling med samme navn, sker intet. Samlingen oprettes, før
     * den nuværende forlades; mislykkes skiftet, ligger den tomme samling i vælgeren.
     */
    suspend fun createAndSwitch(name: String): SwitchOutcome {
        val clean = name.trim().take(60)
        return switchCollection(clean) { client ->
            val found = try {
                client.discover()
            } catch (_: NotCalDavError) {
                emptyList() // ingen principal: newCollectionPath bruger så adressen selv
            }
            if (found.any { it.name.equals(clean, ignoreCase = true) }) {
                null
            } else {
                val path = client.newCollectionPath(clean)
                client.mkcalendar(clean, path)
                SwitchTarget(path, clean, created = true)
            }
        }
    }

    private data class SwitchTarget(val path: String, val name: String, val created: Boolean)

    /**
     * Fælles for [switchTo] og [createAndSwitch]: find målet ([target], null = navnet [name] er taget),
     * synkronisér og tøm lageret ([CollectionSwitch.leave]), gem den nye adresse og hent den nye
     * samling. Holder låsen hele vejen, så en sync i baggrunden ikke kommer imellem.
     */
    private suspend fun switchCollection(name: String, target: (DavClient) -> SwitchTarget?): SwitchOutcome {
        return mutex.withLock {
            _running.value = true
            try {
                val outcome = withContext(Dispatchers.IO) { leaveFor(name, target) }
                when (outcome) {
                    is SwitchOutcome.Ok -> {
                        refreshCollections()
                        syncLocked() // hent den nye samling; fejl vises som ved enhver sync
                    }
                    is SwitchOutcome.Failed -> {
                        settings.recordError(outcome.error)
                        if (outcome.error == SyncError.Auth) SyncScheduler.cancelPeriodic(context)
                    }
                    is SwitchOutcome.NameTaken, SwitchOutcome.Unsent -> Unit
                }
                outcome
            } finally {
                _running.value = false
            }
        }
    }

    private suspend fun leaveFor(name: String, target: (DavClient) -> SwitchTarget?): SwitchOutcome {
        val account = settings.account() ?: return SwitchOutcome.Failed(SyncError.NotConfigured)
        if (localNetworkBlocked(context, account.url)) return SwitchOutcome.Failed(SyncError.LocalNetwork)
        return try {
            val client = davClient(account)
            val t = target(client) ?: return SwitchOutcome.NameTaken(name)
            if (t.created) refreshCollections(client)
            if (!CollectionSwitch.leave(store, client, conflictLabel())) return SwitchOutcome.Unsent
            settings.switchCollection(client.urlFor(t.path))
            SwitchOutcome.Ok(t.name, t.created)
        } catch (e: Exception) {
            SwitchOutcome.Failed(syncError(e) ?: throw e)
        }
    }

    /**
     * Hent samlingerne til vælgeren på listen og gem dem. Fejl ignoreres (offline viser vælgeren
     * de gemte). Kalder serveren: ikke fra hovedtråden.
     */
    suspend fun refreshCollections() = withContext(Dispatchers.IO) {
        val account = settings.account() ?: return@withContext
        if (localNetworkBlocked(context, account.url)) return@withContext
        refreshCollections(davClient(account))
    }

    private suspend fun refreshCollections(client: DavClient) {
        val found = runCatching { client.discover() }.getOrNull() ?: return
        settings.saveCollections(found)
    }
}

/** Fejl fra en sync som [SyncError], null = ikke en forventet fejl. */
fun syncError(e: Exception): SyncError? = when (e) {
    is AuthError -> SyncError.Auth
    is NetworkError -> SyncError.Network
    is CertificateError -> SyncError.Certificate
    is DavError -> if (e.status != 0) SyncError.Server(e.status) else SyncError.Other(e.message ?: "")
    is IllegalArgumentException -> SyncError.NotConfigured
    else -> null
}

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as NoterApp
        return when (val outcome = app.syncManager.syncNow()) {
            is SyncOutcome.Ok -> Result.success()
            is SyncOutcome.Failed -> when (outcome.error) {
                SyncError.Network -> Result.retry()
                is SyncError.Server -> if (outcome.error.status >= 500) Result.retry() else Result.failure()
                else -> Result.failure()
            }
        }
    }
}

object SyncScheduler {
    private const val PERIODIC = "periodic-sync"
    private const val AFTER_CHANGE = "sync-after-change"

    private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    /** Hver time; UPDATE, så et job fra en ældre version (hvert kvarter) får det nye interval. */
    fun schedulePeriodic(context: Context) {
        val req = PeriodicWorkRequestBuilder<SyncWorker>(1, TimeUnit.HOURS)
            .setConstraints(online)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, req)
    }

    /** Planlæg eller stop det periodiske job ud fra konto, loginfejl og indstillingen. */
    suspend fun applyPeriodic(context: Context, settings: Settings) {
        if (settings.backgroundSync.first() && settings.account() != null && !settings.authFailed.first()) {
            schedulePeriodic(context)
        } else {
            cancelPeriodic(context)
        }
    }

    fun cancelPeriodic(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(PERIODIC)
    }

    /** Engangs-sync efter en lokal ændring; venter på net og prøver igen med backoff. */
    fun requestSync(context: Context) {
        val req = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(online)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(AFTER_CHANGE, ExistingWorkPolicy.REPLACE, req)
    }
}
