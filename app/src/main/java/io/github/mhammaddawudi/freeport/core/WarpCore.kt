package io.github.mhammaddawudi.freeport.core

import io.github.mhammaddawudi.freeport.data.WarpSettings

/**
 * The seam between the app and Warp's Rust core.
 *
 * The core exposes a C ABI (`warp/src/ffi.rs`) where every call returns a
 * JSON string and long-running work is a *job*: the start call returns a job
 * id immediately, and the caller polls [pollJob] until it reports `done`.
 * This interface is that shape, minus the polling — the implementations turn
 * jobs into suspending calls so the UI layer never sees a poll loop.
 *
 * Two implementations exist:
 *
 *  - [MockWarpCore] — plausible timings and endpoints, no native library.
 *    This is what the app runs on until the Rust side is cross-compiled.
 *  - [NativeWarpCore] — the real thing, over JNI.
 *
 * Swapping one for the other is a single line in [CoreProvider].
 */
interface WarpCore {

    /**
     * Pushes the `WARP_*` switches into the process the core reads them
     * from. Some options — HTTP/2 for MASQUE, ClientHello fragmenting — have
     * no field in the job payloads and are only read from the environment.
     */
    suspend fun applyEnvironment(settings: WarpSettings)

    /**
     * A switch that stays the same for the whole process, such as where the
     * identity lives or where the bundled Psiphon client is.
     */
    fun setFixed(name: String, value: String) = Unit

    /** The core's own version string, or null when the library is missing. */
    suspend fun version(): String?

    /**
     * Loads the device identity from [path], provisioning a new one if the
     * file is not there yet. Corresponds to `warp_identity_open`.
     */
    suspend fun openIdentity(path: String, transport: String): CoreResult<Identity>

    /**
     * Looks for a reachable edge. Corresponds to `warp_scan_start`.
     *
     * [onProgress] is driven by the implementation, not the core: the C API
     * has no progress channel, so the native implementation reports the
     * elapsed phases it can infer and the mock reports simulated ones.
     * [excluded] lists `ip:port` edges the scan must not return — ones that
     * answered but turned out too slow to keep, or ones already in the pool.
     */
    suspend fun scan(
        identity: Identity,
        settings: WarpSettings,
        excluded: Set<String> = emptySet(),
        /** The other edges that answered, best first; the winner is the result. */
        onRunnersUp: (List<Endpoint>) -> Unit = {},
        onProgress: (ScanProgress) -> Unit,
    ): CoreResult<Endpoint>

    /**
     * Opens the tunnel and runs it until [stopTunnel] is called or it fails.
     * Corresponds to `warp_tunnel_start`; the returned job id stays valid
     * for the life of the tunnel.
     */
    suspend fun startTunnel(
        identity: Identity,
        endpoint: Endpoint,
        settings: WarpSettings,
    ): CoreResult<JobHandle>

    /**
     * Gives a WireGuard tunnel started in packet mode the device's tun
     * descriptor, so packets go straight into WireGuard without tun2socks.
     * The core takes ownership of [fd] only when this returns true.
     * Corresponds to `warp_tunnel_attach_tun`.
     */
    fun attachTun(job: JobHandle, fd: Int): Boolean

    /**
     * Hands the whole connection to the core — identity, scan and tunnel —
     * the way the CLI runs it. Corresponds to `warp_core_start`.
     *
     * The step API above has no way to express gool: `Transport` in `api.rs`
     * knows only masque and wireguard, and the nested session is assembled
     * inside `run_with`. So gool always takes this path.
     */
    suspend fun startManaged(settings: WarpSettings, configDir: String): CoreResult<JobHandle>

    /**
     * Waits until a session is carrying traffic: its local SOCKS5 proxy
     * grants a CONNECT through the tunnel. The core holds the listener from
     * the start, so accepting alone does not count. Returns null once ready,
     * or the reason it never got there.
     *
     * Every path needs this, not just the managed one: starting tun2socks
     * against a proxy that is not listening yet produces a tunnel that says
     * it is up and carries nothing.
     */
    suspend fun awaitProxyReady(job: JobHandle, settings: WarpSettings, timeoutMs: Long): String?

    /**
     * Waits until nothing is listening on the local proxy port.
     *
     * A session that has not finished letting go of its listener makes the
     * next one look instantly ready, so the app reports a connection that is
     * really the previous one. Returns false if the port never freed up.
     */
    suspend fun awaitProxyClosed(settings: WarpSettings, timeoutMs: Long): Boolean

    /**
     * Whether the SOCKS5 proxy on [port] can open a connection right now —
     * the tunnel's own, or Psiphon's behind it. A running process proves
     * nothing: either can stay alive while carrying nothing.
     */
    suspend fun carries(port: Int): Boolean

    /** Cancels a running job. Corresponds to `warp_job_cancel`. */
    suspend fun stopTunnel(job: JobHandle)

    /** True once the tunnel job has finished, either cleanly or with an error. */
    suspend fun pollJob(job: JobHandle): JobState

    /** Frees the identity slot the core holds. Corresponds to `warp_identity_free`. */
    suspend fun closeIdentity(identity: Identity)
}

/** The core's identity slot plus the summary it reported when it opened. */
data class Identity(
    val handle: Long,
    val deviceId: String,
    val ipv4: String,
    val ipv6: String,
    val organization: String,
    val assignedEndpoint: String,
)

/** One reachable edge, as `api::Endpoint` reports it. */
data class Endpoint(
    val ip: String,
    val port: Int,
    val rttMs: Long,
    /** The server name a MASQUE edge answered to, sent again next time; empty when not known. */
    val name: String = "",
) {
    val socket: String get() = if (ip.contains(':')) "[$ip]:$port" else "$ip:$port"
}

/** An opaque core job id. */
@JvmInline
value class JobHandle(val id: Long)

sealed interface JobState {
    data object Running : JobState
    data class Done(val ok: Boolean, val detail: String) : JobState
}

/** What the scan is doing, so the connect button can say something true. */
data class ScanProgress(
    val phase: Phase,
    val probed: Int = 0,
    val total: Int = 0,
    val bestRttMs: Long? = null,
) {
    enum class Phase { Provisioning, Probing, Verifying, Settled }
}

/** Every core call either worked or came back with the core's own message. */
sealed interface CoreResult<out T> {
    data class Ok<T>(val value: T) : CoreResult<T>
    data class Err(val message: String) : CoreResult<Nothing>

    fun valueOrNull(): T? = when (this) {
        is Ok -> value
        is Err -> null
    }

    fun errorOrNull(): String? = when (this) {
        is Ok -> null
        is Err -> message
    }
}

inline fun <T, R> CoreResult<T>.map(transform: (T) -> R): CoreResult<R> = when (this) {
    is CoreResult.Ok -> CoreResult.Ok(transform(value))
    is CoreResult.Err -> this
}
