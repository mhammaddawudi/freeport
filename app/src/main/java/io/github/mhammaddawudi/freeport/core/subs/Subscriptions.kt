package io.github.mhammaddawudi.freeport.core.subs

import android.content.Context
import io.github.mhammaddawudi.freeport.core.CoreLog
import io.github.mhammaddawudi.freeport.core.CrashGuard
import io.github.mhammaddawudi.freeport.core.configs.ConfigTester
import io.github.mhammaddawudi.freeport.core.configs.ShareLink
import io.github.mhammaddawudi.freeport.core.configs.Xray
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * The user's own V2Ray configs: subscriptions they added, links they pasted
 * or typed, the last test of each, and which one they chose. Kept in one
 * JSON file; every change goes through [state] so the Configs tab and the
 * tunnel see the same thing.
 */
class Subscriptions(
    private val context: Context,
    /** The running session's SOCKS port, for fetching when the bare line is filtered. */
    private val sessionPort: () -> Int?,
    private val log: CoreLog = CoreLog,
) {
    sealed interface Added {
        data class Subscription(val name: String, val count: Int) : Added
        data class Configs(val count: Int) : Added
        data object Nothing : Added
        data class Failed(val reason: String) : Added
    }

    private val folder = File(context.filesDir, "mine")
    private val file = File(folder, "subscriptions.json")
    private val saveLock = Any()
    private val testLock = Mutex()

    val xray = Xray(File(context.applicationInfo.nativeLibraryDir, "libxray.so"), folder)
    val tester = ConfigTester(xray, log, lowEnd = CrashGuard.isLowEnd(context))

    private val _state = MutableStateFlow(load())
    val state: StateFlow<SubsState> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CrashGuard.handler("subscriptions"))

    /** Keeps auto-updating subscriptions fresh while the app runs. */
    fun startAutoUpdate() {
        scope.launch {
            delay(FIRST_CHECK_MS)
            while (isActive) {
                updateAll(onlyDue = true)
                delay(CHECK_EVERY_MS)
            }
        }
    }

    /**
     * Adds whatever [text] holds: a subscription address, or one or many
     * share links (plain lines or a base64 block).
     */
    suspend fun add(text: String): Added {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return Added.Nothing
        if (SubFetcher.isSubscriptionUrl(trimmed) && !trimmed.contains('\n')) return addSubscription(trimmed)
        val links = ShareLink.parseAll(trimmed)
        if (links.isEmpty()) return Added.Nothing
        val fresh = links.map { UserConfig.of(it, UserConfig.MANUAL) }
        val before = _state.value.configs.size
        change { it.copy(configs = merge(it.configs, fresh)) }
        return Added.Configs(_state.value.configs.size - before)
    }

    private suspend fun addSubscription(url: String): Added {
        _state.value.subscriptions.firstOrNull { it.url == url }?.let { existing ->
            update(existing.id)
            return Added.Subscription(existing.name, _state.value.configs.count { it.source == existing.id })
        }
        val id = UUID.randomUUID().toString().take(8)
        val placeholder = Subscription(id = id, name = hostOf(url), url = url)
        change { it.copy(subscriptions = it.subscriptions + placeholder) }
        val error = update(id)
        val added = _state.value.subscriptions.firstOrNull { it.id == id } ?: return Added.Failed(error ?: "")
        return if (error != null && _state.value.configs.none { it.source == id }) {
            Added.Failed(error)
        } else {
            Added.Subscription(added.name, _state.value.configs.count { it.source == id })
        }
    }

    /** Fetches one subscription again; null when it worked, else why not. */
    suspend fun update(id: String): String? {
        val sub = _state.value.subscriptions.firstOrNull { it.id == id } ?: return "gone"
        _state.update { it.copy(updating = it.updating + id) }
        val result = SubFetcher.fetch(sub.url, sessionPort())
        _state.update { it.copy(updating = it.updating - id) }
        return result.fold(
            onSuccess = { fetched ->
                log.good("[+] subscription ${sub.name}: ${fetched.links.size} configs")
                val fresh = fetched.links.map { UserConfig.of(it, id) }
                change { state ->
                    val others = state.configs.filter { it.source != id }
                    val kept = state.configs.filter { it.source == id }.associateBy { it.key }
                    val updated = fresh.distinctBy { it.key }.map { config ->
                        kept[config.key]?.let { old -> config.copy(delayMs = old.delayMs, kbps = old.kbps, testedAt = old.testedAt) } ?: config
                    }
                    state.copy(
                        configs = others + updated.filter { config -> others.none { it.key == config.key } },
                        subscriptions = state.subscriptions.map {
                            if (it.id != id) it else it.copy(
                                name = fetched.title ?: it.name,
                                updatedAt = System.currentTimeMillis(),
                                usage = fetched.usage ?: it.usage,
                                intervalHours = fetched.intervalHours ?: it.intervalHours,
                                error = null,
                            )
                        },
                    )
                }
                null
            },
            onFailure = { error ->
                val reason = error.message?.take(120) ?: error::class.java.simpleName
                log.warn("[-] subscription ${sub.name} did not update: $reason")
                change { state ->
                    state.copy(subscriptions = state.subscriptions.map { if (it.id == id) it.copy(error = reason) else it })
                }
                reason
            },
        )
    }

    /** Updates every subscription, or only those whose time has come. */
    suspend fun updateAll(onlyDue: Boolean = false) {
        val now = System.currentTimeMillis()
        _state.value.subscriptions
            .filter { !onlyDue || it.isDue(now) }
            .forEach { update(it.id) }
    }

    fun removeSubscription(id: String) = change { state ->
        val remaining = state.configs.filter { it.source != id }
        state.copy(
            subscriptions = state.subscriptions.filter { it.id != id },
            configs = remaining,
            selected = state.selected?.takeIf { key -> remaining.any { it.key == key } },
        )
    }

    fun setAutoUpdate(id: String, enabled: Boolean) = change { state ->
        state.copy(subscriptions = state.subscriptions.map { if (it.id == id) it.copy(autoUpdate = enabled) else it })
    }

    fun removeConfig(key: String) = change { state ->
        state.copy(
            configs = state.configs.filter { it.key != key },
            selected = state.selected?.takeIf { it != key },
        )
    }

    /** Removes every config that failed its last test. */
    fun removeFailed() = change { state ->
        val remaining = state.configs.filter { !it.failed }
        state.copy(configs = remaining, selected = state.selected?.takeIf { key -> remaining.any { it.key == key } })
    }

    /** Chooses the config that carries the session; null for the fastest. */
    fun select(key: String?) = change { it.copy(selected = key) }

    /**
     * Pings [keys] (every config when null): a real request through each,
     * many under one Xray. With [speed], the quickest that answered also get
     * a short download, which is what the list is then sorted by.
     */
    suspend fun test(keys: Collection<String>? = null, speed: Boolean = false) = withContext(Dispatchers.IO) {
        if (!xray.isAvailable) return@withContext
        testLock.withLock {
            val chosen = _state.value.configs.filter { keys == null || it.key in keys }
            val links = chosen.mapNotNull { config -> config.link?.let { config.key to it } }
            if (links.isEmpty()) return@withLock
            _state.update { it.copy(testing = it.testing + links.map { pair -> pair.first }) }
            try {
                val byLink = links.associate { (key, link) -> link to key }
                links.map { it.second }.chunked(tester.batchSize).forEach { batch ->
                    val healthy = tester.probe(batch).associateBy { it.link }
                    val now = System.currentTimeMillis()
                    record(batch.associate { link -> byLink.getValue(link) to (healthy[link]?.delayMs ?: UserConfig.FAILED) }, now)
                    _state.update { it.copy(testing = it.testing - batch.map { link -> byLink.getValue(link) }.toSet()) }
                }
                if (speed) {
                    val fastest = _state.value.configs
                        .filter { it.key in byLink.values && it.works }
                        .sortedBy { it.delayMs }
                        .take(SPEED_TESTED)
                    val measured = tester.measure(
                        fastest.mapNotNull { config -> config.link?.let { ConfigTester.Healthy(it, config.delayMs ?: 0) } },
                        SPEED_WINDOW_MS,
                    )
                    val speeds = measured.associate { byLink.getValue(it.link) to it.kbps }
                    change { state ->
                        state.copy(configs = state.configs.map { config -> speeds[config.key]?.let { config.copy(kbps = it) } ?: config })
                    }
                }
            } finally {
                _state.update { state -> state.copy(testing = state.testing - links.map { it.first }.toSet()) }
            }
        }
    }

    /** Notes test results by key: a delay, or [UserConfig.FAILED]. */
    fun record(delays: Map<String, Long>, at: Long = System.currentTimeMillis(), kbps: Map<String, Long> = emptyMap()) = change { state ->
        state.copy(
            configs = state.configs.map { config ->
                val delay = delays[config.key] ?: return@map config
                config.copy(delayMs = delay, testedAt = at, kbps = kbps[config.key] ?: if (delay < 0) null else config.kbps)
            },
        )
    }

    /**
     * The order to try configs in for a session: the chosen one first, then
     * those that answered, quickest first, then untested, failed last.
     */
    fun candidates(): List<UserConfig> {
        val state = _state.value
        val ranked = state.configs.sortedWith(
            compareBy<UserConfig> {
                when {
                    it.works -> 0
                    it.delayMs == null -> 1
                    else -> 2
                }
            }.thenBy { it.delayMs ?: Long.MAX_VALUE },
        )
        val chosen = state.selected?.let { key -> ranked.firstOrNull { it.key == key } }
        return listOfNotNull(chosen) + ranked.filter { it.key != chosen?.key }
    }

    private fun change(transform: (SubsState) -> SubsState) {
        _state.update(transform)
        save(_state.value)
    }

    private fun load(): SubsState = runCatching {
        if (file.isFile) SubsState.fromJson(JSONObject(file.readText())) else SubsState()
    }.getOrElse {
        log.warn("[-] subscriptions file unreadable, starting empty: ${it.message}")
        SubsState()
    }

    private fun save(state: SubsState) = synchronized(saveLock) {
        runCatching {
            folder.mkdirs()
            val temp = File(folder, "${file.name}.tmp")
            temp.writeText(state.toJson().toString())
            if (!temp.renameTo(file)) {
                file.writeText(temp.readText())
                temp.delete()
            }
        }.onFailure { log.warn("[-] subscriptions not saved: ${it.message}") }
    }

    private companion object {
        const val FIRST_CHECK_MS = 30_000L
        const val CHECK_EVERY_MS = 30 * 60_000L
        const val SPEED_TESTED = 10
        const val SPEED_WINDOW_MS = 2_500L

        fun merge(existing: List<UserConfig>, fresh: List<UserConfig>): List<UserConfig> {
            val keys = existing.map { it.key }.toHashSet()
            return existing + fresh.filter { keys.add(it.key) }
        }

        fun hostOf(url: String): String = runCatching { java.net.URL(url).host }.getOrDefault(url).take(40)
    }
}
