package io.github.mhammaddawudi.freeport.core.dns

import android.content.Context
import io.github.mhammaddawudi.freeport.core.CoreLog
import io.github.mhammaddawudi.freeport.core.DirectTunnel
import io.github.mhammaddawudi.freeport.core.NetworkKey
import io.github.mhammaddawudi.freeport.core.PsiphonRelay
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * Connections carried inside DNS questions, for when the internet is cut and
 * resolvers inside the country still pass questions on.
 *
 * The client is Freeport's own (`dns/`), over Lantern's Soar: it looks for
 * resolvers that carry it, races the servers and serves SOCKS5. It runs as a
 * child process, `libfreeportdns.so`, and ends when its input closes.
 */
class DnsTunnel(
    private val context: Context,
    private val servers: DnsServers,
    private val log: CoreLog = CoreLog,
) : DirectTunnel {

    private val program = File(context.applicationInfo.nativeLibraryDir, "libfreeportdns.so")
    private val dataDir = File(context.filesDir, "dns")

    @Volatile private var process: Process? = null
    @Volatile private var ready = false

    override val name = "DNS"
    override val isAvailable: Boolean get() = program.isFile

    override val health: PsiphonRelay.Health
        get() = when {
            process?.isAlive != true -> PsiphonRelay.Health.Stopped
            ready -> PsiphonRelay.Health.Up
            else -> PsiphonRelay.Health.Searching
        }

    override suspend fun open(socksPort: Int, timeoutMs: Long): String? = withContext(Dispatchers.IO) {
        close()
        if (!isAvailable) return@withContext "it is not in this build"
        val toTry = servers.state.value.toTry()
        if (toTry.isEmpty()) return@withContext "there is no server to use"
        dataDir.mkdirs()

        val outcome = CompletableDeferred<String>()
        val started = runCatching {
            ProcessBuilder(program.absolutePath).directory(dataDir).redirectErrorStream(true).start()
        }.getOrElse { return@withContext "it did not start: ${it.message}" }
        process = started
        ready = false
        val told = runCatching {
            started.outputStream.write((settings(socksPort, toTry) + "\n").toByteArray())
            started.outputStream.flush()
        }
        if (told.isFailure) {
            close()
            return@withContext "it ended at once"
        }
        log.info("[*] dns: looking for a way through ${toTry.size} servers")
        Thread({ follow(started, outcome) }, "dns-log").apply { isDaemon = true }.start()

        val failure = withTimeoutOrNull(timeoutMs) { outcome.await() } ?: "nothing answered within ${timeoutMs / 1000}s"
        if (failure.isNotEmpty()) close()
        failure.takeIf { it.isNotEmpty() }
    }

    override fun close() {
        val running = process ?: return
        process = null
        ready = false
        runCatching { running.outputStream.close() }
        if (!runCatching { running.waitFor(1, TimeUnit.SECONDS) }.getOrDefault(false)) running.destroyForcibly()
    }

    override suspend fun warm(socksPort: Int) = withContext(Dispatchers.IO) { servers.refresh(socksPort) }

    /**
     * Goes through every resolver the app knows and keeps those that carry the
     * tunnel on this network; the next connection starts with them. Answers
     * how many there are, or null when it could not run.
     */
    suspend fun scan(onProgress: (DnsScan) -> Unit): Int? = withContext(Dispatchers.IO) {
        val all = servers.state.value.let { (it.own + it.public).distinctBy { one -> one.id } }
        if (!isAvailable || all.isEmpty()) return@withContext null
        dataDir.mkdirs()
        val running = runCatching {
            ProcessBuilder(program.absolutePath).directory(dataDir).redirectErrorStream(true).start()
        }.getOrNull() ?: return@withContext null
        // A blocked read does not notice a cancelled coroutine; ending the program ends it.
        val stop = coroutineContext.job.invokeOnCompletion { running.destroyForcibly() }
        try {
            running.outputStream.write((settings(0, all, scan = true) + "\n").toByteArray())
            running.outputStream.flush()
            var found: Int? = null
            running.inputStream.bufferedReader().forEachLine { line ->
                coroutineContext.ensureActive()
                DnsScan.parse(line)?.let(onProgress)
                if (line.startsWith(SCANNED)) found = line.removePrefix(SCANNED).trim().toIntOrNull()
            }
            log.info("[*] dns: ${found ?: 0} resolvers carry the tunnel on this network")
            found
        } catch (e: java.io.IOException) {
            log.warn("[-] dns: the scan stopped: ${e.message}")
            null
        } finally {
            stop.dispose()
            running.destroyForcibly()
        }
    }

    private fun settings(socksPort: Int, toTry: List<DnsServer>, scan: Boolean = false): String = JSONObject()
        .put("scan", scan)
        .put("listen", "127.0.0.1:$socksPort")
        .put("links", JSONArray(toTry.map { it.line }))
        .put("resolvers", JSONArray(NetworkKey.resolvers(context)))
        .put("country", NetworkKey.country(context) ?: DEFAULT_COUNTRY)
        .put("cache_dir", dataDir.absolutePath)
        .toString()

    private fun follow(running: Process, outcome: CompletableDeferred<String>) {
        var last = ""
        runCatching {
            running.inputStream.bufferedReader().forEachLine { line ->
                when {
                    line.startsWith(READY) -> {
                        if (process === running) ready = true
                        log.good("[+] dns: connected through ${line.removePrefix(READY)}")
                        outcome.complete("")
                    }
                    line.startsWith("[-]") -> {
                        last = line.substringAfter("dns: ").take(160)
                        log.warn(line.take(200))
                    }
                    line.isNotBlank() -> log.info(if (line.startsWith("[")) line.take(200) else "[*] dns: ${line.take(180)}")
                }
            }
        }
        outcome.complete(last.ifEmpty { "it ended" })
    }

    private companion object {
        const val READY = "ready "
        const val SCANNED = "scanned "
        /** Most people who need this are in Iran; the lists for other countries are only used when the phone says so. */
        const val DEFAULT_COUNTRY = "ir"
    }
}
