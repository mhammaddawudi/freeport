package io.github.mhammaddawudi.freeport.core.subs

import io.github.mhammaddawudi.freeport.core.CoreLog
import io.github.mhammaddawudi.freeport.core.DirectTunnel
import io.github.mhammaddawudi.freeport.core.PsiphonRelay
import io.github.mhammaddawudi.freeport.core.configs.Xray
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The user's own configs as a protocol: the chosen one carries the session
 * through Xray, and when it does not answer the next quickest takes over,
 * so a dead server in a subscription never leaves the phone offline.
 */
class MyConfigsTunnel(
    private val subs: Subscriptions,
    private val log: CoreLog = CoreLog,
) : DirectTunnel {

    @Volatile private var running: Xray.Running? = null

    override val name = "My configs"
    override val isAvailable: Boolean get() = subs.xray.isAvailable

    override val health: PsiphonRelay.Health
        get() = if (running?.isAlive == true) PsiphonRelay.Health.Up else PsiphonRelay.Health.Stopped

    override suspend fun open(socksPort: Int, timeoutMs: Long): String? = withContext(Dispatchers.IO) {
        close()
        val candidates = subs.candidates()
        if (candidates.isEmpty()) return@withContext "no configs yet: add a subscription or a config on the Configs tab"
        val started = System.currentTimeMillis()
        val chosen = subs.state.value.selected
        for (config in candidates.take(MAX_TRIES)) {
            if (System.currentTimeMillis() - started > timeoutMs) break
            val link = config.link ?: continue
            val started = subs.xray.start(listOf(Xray.Route(link, socksPort)), "session", udp = true)
            val xray = started.getOrNull()
            if (xray == null) {
                log.warn("[-] my configs: xray refused ${config.name}: ${started.exceptionOrNull()?.message?.take(120)}")
                continue
            }
            val delay = subs.tester.answers(socksPort)
            if (delay == null) {
                log.warn("[-] my configs: ${config.name} did not answer")
                xray.close()
                subs.record(mapOf(config.key to UserConfig.FAILED))
                continue
            }
            running = xray
            ActiveConfig.set(config.name)
            subs.record(mapOf(config.key to delay))
            if (chosen != null && config.key != chosen) log.info("[*] my configs: the chosen config did not answer, using ${config.name}")
            log.good("[+] my configs: ${config.name} answers in ${delay}ms")
            return@withContext null
        }
        "none of your configs answered on this network"
    }

    override fun close() {
        ActiveConfig.set(null)
        running?.close()
        running = null
    }

    override fun lastRttMs(): Long? = subs.candidates().firstOrNull()?.delayMs?.takeIf { it >= 0 }

    private companion object {
        const val MAX_TRIES = 8
    }
}
