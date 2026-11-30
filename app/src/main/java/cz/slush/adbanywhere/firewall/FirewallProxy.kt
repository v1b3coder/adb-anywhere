/*
 * FirewallProxy - accepts the developer machine on the VPN address and relays
 * each connection to adbd on loopback. It owns the IP allowlist, the app allowlist
 * and the live session grace timer; the relay owns the call policy.
 */
package cz.slush.adbanywhere.firewall

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

class FirewallProxy(
    private val scope: CoroutineScope,
    private val config: () -> FirewallConfig,
    private val monitor: ForegroundAppMonitor?,
    private val policy: RelayPolicy,
    private val audit: AuditLog,
    private val onIpUsed: (String) -> Unit = {},
    private val onAppUsed: (String) -> Unit = {},
    /**
     * Opens the daemon side for one session from the client's first A_CNXN. The
     * service passes the pinned TLS tunnel; tests pass a plain socket.
     */
    private val upstream: (loopbackPort: Int, clientCnxn: ByteArray) -> Socket = ::plainUpstream,
    /** The paired keys, so the relay can attribute a verified signature. */
    private val knownKeys: () -> List<KnownKey> = { emptyList() },
    /**
     * False for a peer the VPN does not route: binding the VPN address does not
     * stop a LAN host from sending to it, so the source must be a VPN source.
     */
    private val peerRouted: (InetAddress) -> Boolean = { true },
    /** How long a connection may stay unauthenticated, counted from accept(). */
    private val preAuthTimeoutMs: Int = PRE_AUTH_TIMEOUT_MS,
    private val maxConnections: Int = MAX_CONNECTIONS,
    private val maxPerPeer: Int = MAX_PER_PEER,
    /** How long an authenticated transport with no open stream must be quiet before a new connection may replace it. */
    private val idleEvictionMs: Long = IDLE_EVICTION_MS,
    private val onState: (FirewallState) -> Unit,
) {
    private val lock = Any()
    private val connections = mutableSetOf<Connection>()
    private val perPeer = mutableMapOf<String, Int>()
    // Read by the accept loop of a socket that a rebind replaced: only the loop
    // that owns the current socket may report the listener down.
    @Volatile
    private var server: ServerSocket? = null
    private var acceptJob: Job? = null
    private var monitorJob: Job? = null
    private var graceJob: Job? = null
    private var vpnIp: String? = null
    private var port = 0
    private var loopbackPort = 0

    // Written by start()/stop() and by the accept loop when it fails, read by the
    // service and the watchdog on other threads. The service uses it to decide whether
    // the relay must be started or reused, so the read must see the last write.
    @Volatile
    private var listening = false
    // A stopped proxy must not publish a snapshot over the state of the relay that
    // replaced it. The flag is checked under `lock` in publish().
    @Volatile
    private var stopped = true
    private var localListener = false
    private var lastError = ""

    // D24: every authenticated relayed frame bumps this. The service collects it and
    // restarts its idle timer on each emission, so the clock is adb traffic, not the
    // app's loopback channel or the watchdog. A bind and an authentication tick it too,
    // so the timer arms before any command.
    private val activityTicks = MutableStateFlow(0L)
    val activity: StateFlow<Long> = activityTicks.asStateFlow()

    // The frames themselves, for the Home badge. Separate from [activity] because it
    // must not fire on a bind: a relay that has forwarded nothing has no traffic to
    // show, and a pulse over an idle listener would be a false signal.
    private val frameTicks = MutableStateFlow(0L)
    val frames: StateFlow<Long> = frameTicks.asStateFlow()

    val activeSessions: Int get() = synchronized(lock) { connections.size }
    val isListening: Boolean get() = listening

    /** The bind this instance owns, for the service's reconciliation log. */
    val bindDescription: String
        get() = if (listening) "listening on ${vpnIp ?: ""}:$port" else "not listening"

    /** True when this instance is already the relay the caller wants. */
    fun isListeningOn(vpnIp: String, port: Int, loopbackPort: Int): Boolean =
        listening && this.vpnIp == vpnIp && this.port == port && this.loopbackPort == loopbackPort

    fun start(vpnIp: String, port: Int, loopbackPort: Int) {
        stop()
        this.vpnIp = vpnIp
        this.port = port
        this.loopbackPort = loopbackPort
        this.localListener = runCatching {
            InetAddress.getByName(vpnIp).isLoopbackAddress
        }.getOrDefault(false)
        val socket = ServerSocket()
        // The relay is restarted on every firewall toggle and settings apply.
        // The previous server socket can be in TIME_WAIT; reuseAddress lets the
        // new bind take the port instead of failing for up to a minute.
        socket.reuseAddress = true
        try {
            socket.bind(InetSocketAddress(vpnIp, port), maxConnections)
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
        server = socket
        listening = true
        stopped = false
        lastError = ""
        markActivity()
        acceptJob = scope.launch(Dispatchers.IO) { acceptLoop(socket) }
        monitorJob = scope.launch {
            monitor?.state?.collect { onForegroundChanged(it) }
        }
        publish()
    }

    fun stop() {
        acceptJob?.cancel()
        monitorJob?.cancel()
        graceJob?.cancel()
        acceptJob = null
        monitorJob = null
        graceJob = null
        stopped = true
        // Ownership is dropped before the close: the accept loop's wakeup then finds
        // that it no longer owns a socket and reports nothing, instead of recording a
        // "socket closed" failure for a relay that is stopping on purpose.
        val old = server
        server = null
        runCatching { old?.close() }
        listening = false
        closeAll()
        publish(force = true)
    }

    fun rebind(vpnIp: String?) {
        if (vpnIp.isNullOrBlank()) {
            stop()
            return
        }
        if (vpnIp == this.vpnIp && listening) return
        start(vpnIp, port, loopbackPort)
    }

    fun onPromptFinished() {
        monitor?.state?.value?.let { onForegroundChanged(it) }
    }

    /** Re-publish the live state after a setup that reused this listener. */
    fun publishState() = publish()

    /**
     * Reports a dead listener, and only for the socket this proxy still owns: a
     * rebind closes the old socket, and the old accept loop's wakeup must not write
     * an error over the listener that replaced it. The ownership check and the two
     * writes are one critical section, because the wakeup can run between the bind
     * of the replacement and its first publish.
     */
    private fun acceptFailed(socket: ServerSocket, message: String) {
        synchronized(lock) {
            if (server !== socket) return
            listening = false
            lastError = message
        }
        audit.record(AuditEvent(event = "proxy_error", detail = message))
        publish()
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (true) {
            val client = try {
                socket.accept()
            } catch (e: Exception) {
                // A rebind closes this socket and binds another one; the wakeup of
                // the loop that owned the old socket must not clear the state of the
                // listener that replaced it (`server` points at the new one by then).
                acceptFailed(socket, e.message ?: "accept failed")
                break
            }
            runCatching { client.tcpNoDelay = true }
            val peer = client.inetAddress
            val own = ownVpn()
            if ((!localListener && (peer.isLoopbackAddress || peer.isLinkLocalAddress)) ||
                (!localListener && own != null && peer.address.contentEquals(own.address))
            ) {
                preAuth(
                    AuditEvent(
                        event = "ip_denied",
                        peer = peer.hostAddress ?: "",
                        detail = "local address",
                    ),
                )
                runCatching { client.close() }
                continue
            }
            if (!localListener && !peerRouted(peer)) {
                preAuth(
                    AuditEvent(
                        event = "ip_denied",
                        peer = peer.hostAddress ?: "",
                        detail = "not routed through the VPN",
                    ),
                )
                runCatching { client.close() }
                continue
            }
            val config = config()
            if (config.ipAllowlistEnabled) {
                val allowlist = IpAllowlist(config.ipAllowlist)
                if (!allowlist.allows(peer, own)) {
                    preAuth(
                        AuditEvent(
                            event = "ip_denied",
                            peer = peer.hostAddress ?: "",
                            detail = "not in the IP allowlist",
                        ),
                    )
                    runCatching { client.close() }
                    continue
                }
                allowlist.matching(peer).forEach { onIpUsed(it.format()) }
            }
            if (config.appAllowlistEnabled) {
                val state = monitor?.state?.value
                val foreground = state?.foreground
                if (foreground == null || foreground !in config.appAllowlist) {
                    preAuth(
                        AuditEvent(
                            event = "app_denied",
                            peer = peer.hostAddress ?: "",
                            detail = appDeniedReason(state, foreground),
                        ),
                    )
                    runCatching { client.close() }
                    continue
                }
                onAppUsed(foreground)
            }
            val peerKey = peer.hostAddress ?: ""
            if (atLimit(peerKey)) {
                // A host's adb server can leave an authenticated transport with no
                // streams behind after a reconnect. Replace that idle transport
                // instead of refusing every new connection until the app restarts.
                val now = System.currentTimeMillis()
                val victim = synchronized(lock) {
                    connections
                        .filter { it.peerKey == peerKey && it.evictable(now, idleEvictionMs) }
                        .minByOrNull { it.lastActivityMs }
                }
                if (victim != null) {
                    preAuth(
                        AuditEvent(
                            event = "session_evicted",
                            peer = peerKey,
                            detail = "idle session replaced by a new connection",
                        ),
                    )
                    victim.close()
                }
            }
            if (atLimit(peerKey)) {
                preAuth(
                    AuditEvent(
                        event = "proxy_error",
                        peer = peerKey,
                        detail = "connection limit reached",
                    ),
                )
                runCatching { client.close() }
                continue
            }
            // An unauthenticated peer must not hold a slot forever: the absolute
            // deadline below (and the relay's own auth deadline) closes the
            // transport that has not authenticated in time. There is deliberately
            // no per-read timeout: a socket timeout armed before authentication
            // keeps running on the read that is already blocked when A_CNXN
            // arrives, so clearing it after auth does not cover that read and an
            // authenticated but idle transport died 10 s after connect.
            val connection = Connection(client, peer)
            synchronized(lock) {
                connections.add(connection)
                perPeer[peerKey] = (perPeer[peerKey] ?: 0) + 1
            }
            connection.start()
            publish()
        }
    }

    /** An event a peer caused before ADB key auth; rate limited by the audit log. */
    private fun preAuth(event: AuditEvent) = audit.record(event, unauthenticated = true)

    private fun atLimit(peerKey: String): Boolean = synchronized(lock) {
        connections.size >= maxConnections || (perPeer[peerKey] ?: 0) >= maxPerPeer
    }

    /** Why the app allowlist refused a peer, in the audit log's words. */
    private fun appDeniedReason(state: ForegroundState?, foreground: String?): String = when {
        foreground != null -> "foreground=$foreground"
        state == null -> "no foreground app"
        !state.usageAvailable -> "usage access missing"
        !state.interactive -> "screen off"
        state.locked -> "phone locked"
        else -> "no foreground app"
    }

    private fun markActivity() = activityTicks.update { it + 1 }

    private fun onForegroundChanged(state: ForegroundState) {
        if (!config().appAllowlistEnabled) {
            graceJob?.cancel()
            graceJob = null
            return
        }
        if (appAllowed()) {
            graceJob?.cancel()
            graceJob = null
            return
        }
        if (config().appGraceMs <= 0) {
            closeIdle()
            return
        }
        if (graceJob?.isActive == true) return
        graceJob = scope.launch {
            delay(config().appGraceMs)
            if (config().appAllowlistEnabled && !appAllowed()) closeIdle()
        }
    }

    private fun appAllowed(): Boolean {
        val state = monitor?.state?.value ?: return false
        // A revoked UsageStats appop must fail closed: without a foreground
        // signal the last known app is not evidence that an allowed app is open.
        if (!state.usageAvailable) return false
        val foreground = state.foreground ?: return false
        return foreground in config().appAllowlist
    }

    private fun ownVpn(): InetAddress? =
        vpnIp?.let { runCatching { InetAddress.getByName(it) }.getOrNull() }

    /**
     * The grace close. A connection with a visible prompt stays until the prompt
     * is answered, otherwise answering it would close the call; its own
     * prompt's end re-runs this check. Other connections close now, so another
     * peer's prompt cannot keep them alive.
     */
    private fun closeIdle() {
        val snapshot = synchronized(lock) { connections.toList() }
        snapshot.filter { it.pendingPrompts == 0 }.forEach { it.close() }
        publish()
    }

    private fun closeAll() {
        val snapshot = synchronized(lock) { connections.toList() }
        snapshot.forEach { it.close() }
        synchronized(lock) {
            connections.clear()
            perPeer.clear()
        }
        publish()
    }

    private fun publish(force: Boolean = false) {
        // The snapshot and the write are one critical section: two connections
        // closing at once must not publish their counts out of order, and a stopped
        // proxy must not overwrite the state of the relay that replaced it.
        synchronized(lock) {
            if (stopped && !force) return
            onState(
                FirewallState(
                    listening = listening,
                    listenAddress = if (listening) "${vpnIp ?: ""}:$port" else "",
                    activeSessions = connections.size,
                    lastError = lastError,
                ),
            )
        }
    }

    private inner class Connection(
        private val client: Socket,
        private val peer: InetAddress,
    ) {
        val peerKey: String = peer.hostAddress ?: ""
        private val closed = AtomicBoolean(false)
        private val started = System.currentTimeMillis()
        @Volatile
        private var activityMs = started
        val lastActivityMs: Long get() = activityMs
        @Volatile
        private var upstreamSocket: Socket? = null
        @Volatile
        private var relay: AdbRelay? = null

        val pendingPrompts: Int get() = relay?.pendingPrompts ?: 0

        @Volatile
        private var authenticated = false

        /** A bare authenticated transport may be replaced; a stream or prompt never is. */
        fun evictable(now: Long, idleMs: Long): Boolean =
            authenticated && pendingPrompts == 0 && (relay?.openStreams ?: 0) == 0 &&
                now - activityMs >= idleMs

        fun start() {
            preAuth(AuditEvent(event = "connection_open", peer = peerKey))
            // The deadline runs from accept(), not from the first frame: the
            // per-read timeout alone lets a peer trickle one byte at a time
            // through the first A_CNXN and hold a slot indefinitely.
            scope.launch {
                delay(preAuthTimeoutMs.toLong())
                if (!authenticated && !closed.get()) {
                    preAuth(
                        AuditEvent(event = "proxy_error", peer = peer.hostAddress ?: "", detail = "authentication timed out"),
                    )
                    close()
                }
            }
            scope.launch(kotlinx.coroutines.Dispatchers.IO) { open() }
        }

        /**
         * The client speaks first. Its A_CNXN opens the daemon side, so the
         * daemon sees the developer's own banner and the TLS upgrade happens on
         * the relay's hop only.
         */
        private fun open() {
            try {
                val first = AdbFrameCodec.read(client.getInputStream(), AdbFrameCodec.PRE_AUTH_MAX_PAYLOAD)
                if (first == null || first.command != AdbFrameCodec.A_CNXN) {
                    preAuth(
                        AuditEvent(event = "proxy_error", peer = peer.hostAddress ?: "", detail = "the client did not start with A_CNXN"),
                    )
                    close()
                    return
                }
                val server = upstream(loopbackPort, first.raw)
                upstreamSocket = server
                if (closed.get()) {
                    runCatching { server.close() }
                    return
                }
                val remaining = (preAuthTimeoutMs - (System.currentTimeMillis() - started)).coerceAtLeast(1)
                val relay = AdbRelay(
                    client.getInputStream(),
                    client.getOutputStream(),
                    server.getInputStream(),
                    server.getOutputStream(),
                    policy,
                    audit,
                    peer.hostAddress ?: "",
                    connectionAllowed = { !config().appAllowlistEnabled || appAllowed() },
                    onAuthenticated = {
                        authenticated = true
                        activityMs = System.currentTimeMillis()
                        markActivity()
                    },
                    knownKeys = knownKeys,
                    authTimeoutMs = remaining,
                    onPromptFinished = { onPromptFinished() },
                    onActivity = {
                        activityMs = System.currentTimeMillis()
                        markActivity()
                        frameTicks.update { it + 1 }
                    },
                    onClose = { close() },
                )
                this.relay = relay
                relay.start()
            } catch (e: Exception) {
                preAuth(
                    AuditEvent(event = "proxy_error", peer = peer.hostAddress ?: "", detail = e.message ?: "upstream failed"),
                )
                close()
            }
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            relay?.close()
            runCatching { client.close() }
            runCatching { upstreamSocket?.close() }
            synchronized(lock) {
                connections.remove(this)
                val count = (perPeer[peerKey] ?: 1) - 1
                if (count <= 0) {
                    perPeer.remove(peerKey)
                } else {
                    perPeer[peerKey] = count
                }
            }
            publish()
        }
    }

    companion object {
        /** Total relay sockets; bounds file descriptors and worst-case held buffers. */
        const val MAX_CONNECTIONS = 16
        /** One machine normally needs one ADB transport; 8 leaves room for stale and parallel tools. */
        const val MAX_PER_PEER = 8
        private const val PRE_AUTH_TIMEOUT_MS = 10_000
        /** An authenticated transport with no stream is stale after this long. */
        const val IDLE_EVICTION_MS = 5 * 60 * 1000L

        /** A plain upstream for tests: connect and forward the client's A_CNXN. */
        fun plainUpstream(loopbackPort: Int, clientCnxn: ByteArray): Socket {
            val socket = Socket()
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress("127.0.0.1", loopbackPort), 3000)
            socket.getOutputStream().apply {
                write(clientCnxn)
                flush()
            }
            return socket
        }
    }
}
