package cz.slush.adbanywhere

import cz.slush.adbanywhere.firewall.AdbCall
import cz.slush.adbanywhere.firewall.AdbFrameCodec
import cz.slush.adbanywhere.firewall.AuditLog
import cz.slush.adbanywhere.firewall.CallDecision
import cz.slush.adbanywhere.firewall.CallRule
import cz.slush.adbanywhere.firewall.CallVerdict
import cz.slush.adbanywhere.firewall.FirewallConfig
import cz.slush.adbanywhere.firewall.FirewallProxy
import cz.slush.adbanywhere.firewall.FirewallState
import cz.slush.adbanywhere.firewall.IpNetwork
import cz.slush.adbanywhere.firewall.PromptResponse
import cz.slush.adbanywhere.firewall.RelayPolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

class FirewallProxyTest {
    private class FakePolicy : RelayPolicy {
        override fun evaluate(call: AdbCall) = CallVerdict(CallDecision.ALLOW)
        override suspend fun prompt(
            call: AdbCall,
            peer: String,
            fingerprint: String,
            timeoutMs: Long,
        ): PromptResponse? = null
        override fun onRule(rule: CallRule) = Unit
        override fun promptPending() = false
    }

    @Test
    fun acceptsAndRelaysAnAllowedConnection() = runBlocking {
        val upstream = ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val accepted = CompletableDeferred<Socket>()
        val upstreamJob = CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            accepted.complete(upstream.accept())
        }
        val proxyPort = freePort()
        val audit = AuditLog(null) { false }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val states = CopyOnWriteArrayList<FirewallState>()
        val proxy = FirewallProxy(
            scope = scope,
            config = { FirewallConfig() },
            monitor = null,
            policy = FakePolicy(),
            audit = audit,
            onState = { states.add(it) },
        )
        proxy.start("127.0.0.1", proxyPort, upstream.localPort)
        assertEquals(0, states.last().activeSessions)
        try {
            Socket("127.0.0.1", proxyPort).use { client ->
                // The client speaks first: its A_CNXN opens the daemon side, and
                // the daemon sees the developer's own banner.
                val hello = ByteArrayOutputStream()
                AdbFrameCodec.write(hello, AdbFrameCodec.A_CNXN, 0x01000001, 4096, "host::".toByteArray())
                client.getOutputStream().write(hello.toByteArray())
                client.getOutputStream().flush()
                val server = withTimeout(3_000) { accepted.await() }
                val forwarded = AdbFrameCodec.read(server.getInputStream())
                assertEquals(AdbFrameCodec.A_CNXN, forwarded!!.command)
                // The server sends A_CNXN only after the ADB handshake; the relay
                // then accepts the client's A_OPEN.
                val cnxn = ByteArrayOutputStream()
                AdbFrameCodec.write(cnxn, AdbFrameCodec.A_CNXN, 0, 0, ByteArray(0))
                server.getOutputStream().write(cnxn.toByteArray())
                server.getOutputStream().flush()
                assertNotNull(withTimeout(3_000) { AdbFrameCodec.read(client.getInputStream()) })

                val output = ByteArrayOutputStream()
                AdbFrameCodec.write(output, AdbFrameCodec.A_OPEN, 7, 0, "shell:ls".toByteArray())
                client.getOutputStream().write(output.toByteArray())
                client.getOutputStream().flush()

                val open = withTimeout(3_000) { AdbFrameCodec.read(server.getInputStream()) }
                assertNotNull(open)
                assertEquals("shell:ls", AdbFrameCodec.service(open!!))

                val okay = ByteArrayOutputStream()
                AdbFrameCodec.write(okay, AdbFrameCodec.A_OKAY, 9, 7, ByteArray(0))
                server.getOutputStream().write(okay.toByteArray())
                server.getOutputStream().flush()

                val reply = withTimeout(3_000) {
                    AdbFrameCodec.read(client.getInputStream())
                }
                assertNotNull(reply)
                assertEquals(AdbFrameCodec.A_OKAY, reply!!.command)
                awaitSessions(states, 1)
            }
            awaitSessions(states, 0)
            assertTrue(audit.entries.value.any { it.event == "connection_open" })
            assertTrue(audit.entries.value.any { it.event == "call_allowed" })
        } finally {
            proxy.stop()
            upstreamJob.cancel()
            scope.cancel()
            upstream.close()
        }
    }

    @Test
    fun deniesAPeerOutsideTheIpAllowlist() = runBlocking {
        val upstream = ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val proxyPort = freePort()
        val audit = AuditLog(null) { false }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val config = FirewallConfig(
            ipAllowlistEnabled = true,
            ipAllowlist = listOf(IpNetwork.parse("10.0.0.0/8")!!),
        )
        val proxy = FirewallProxy(
            scope = scope,
            config = { config },
            monitor = null,
            policy = FakePolicy(),
            audit = audit,
            onState = {},
        )
        proxy.start("127.0.0.1", proxyPort, upstream.localPort)
        try {
            Socket("127.0.0.1", proxyPort).use { client ->
                client.soTimeout = 2_000
                assertEquals(-1, client.getInputStream().read())
            }
            assertTrue(audit.entries.value.any { it.event == "ip_denied" })
        } finally {
            proxy.stop()
            scope.cancel()
            upstream.close()
        }
    }

    @Test
    fun deniesWhenTheAppAllowlistHasNoForegroundApp() = runBlocking {
        val upstream = ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val proxyPort = freePort()
        val audit = AuditLog(null) { false }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val config = FirewallConfig(
            appAllowlistEnabled = true,
            appAllowlist = setOf("com.example.app"),
        )
        val proxy = FirewallProxy(
            scope = scope,
            config = { config },
            monitor = null,
            policy = FakePolicy(),
            audit = audit,
            onState = {},
        )
        proxy.start("127.0.0.1", proxyPort, upstream.localPort)
        try {
            Socket("127.0.0.1", proxyPort).use { client ->
                client.soTimeout = 2_000
                assertEquals(-1, client.getInputStream().read())
            }
            assertTrue(audit.entries.value.any { it.event == "app_denied" })
        } finally {
            proxy.stop()
            scope.cancel()
            upstream.close()
        }
    }

    @Test
    fun reportsOnlyTheAddressItBinds() = runBlocking {
        val upstream = ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val proxyPort = freePort()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val proxy = FirewallProxy(
            scope = scope,
            config = { FirewallConfig() },
            monitor = null,
            policy = FakePolicy(),
            audit = AuditLog(null) { false },
            onState = {},
        )
        assertFalse(proxy.isListeningOn("127.0.0.1", proxyPort, upstream.localPort))
        proxy.start("127.0.0.1", proxyPort, upstream.localPort)
        try {
            // The watchdog reuses a relay that already listens on exactly this
            // address; any other tuple must start a new one.
            assertTrue(proxy.isListeningOn("127.0.0.1", proxyPort, upstream.localPort))
            assertFalse(proxy.isListeningOn("127.0.0.1", proxyPort + 1, upstream.localPort))
            assertFalse(proxy.isListeningOn("127.0.0.1", proxyPort, upstream.localPort + 1))
        } finally {
            proxy.stop()
            scope.cancel()
            upstream.close()
        }
        assertFalse(proxy.isListeningOn("127.0.0.1", proxyPort, upstream.localPort))
    }

    @Test
    fun aPeerTricklingItsFirstFrameIsClosedAtTheDeadline() = runBlocking {
        val proxyPort = freePort()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val states = CopyOnWriteArrayList<FirewallState>()
        val proxy = FirewallProxy(
            scope = scope,
            config = { FirewallConfig() },
            monitor = null,
            policy = FakePolicy(),
            audit = AuditLog(null) { false },
            preAuthTimeoutMs = 800,
            onState = { states.add(it) },
        )
        proxy.start("127.0.0.1", proxyPort, freePort())
        try {
            Socket("127.0.0.1", proxyPort).use { client ->
                awaitSessions(states, 1)
                // One byte every 300 ms never lets a single read time out.
                val started = System.currentTimeMillis()
                var closed = false
                while (!closed && System.currentTimeMillis() - started < 5_000) {
                    closed = runCatching {
                        client.getOutputStream().write(0)
                        client.getOutputStream().flush()
                    }.isFailure || states.last().activeSessions == 0
                    delay(300)
                }
                assertTrue("the slot was released", closed)
                assertTrue(System.currentTimeMillis() - started < 3_000)
            }
        } finally {
            proxy.stop()
            scope.cancel()
        }
    }

    /**
     * D24: the idle timer is authenticated adb traffic. The bind starts it, a
     * pre-auth peer cannot hold the relay open, and every frame after auth restarts
     * it. The app's own loopback channel never reaches this relay.
     */
    @Test
    fun activityStartsAtBindAndCountsOnlyAuthenticatedFrames() = runBlocking {
        val upstream = ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val accepted = CompletableDeferred<Socket>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val upstreamJob = scope.launch { accepted.complete(upstream.accept()) }
        val proxyPort = freePort()
        val proxy = FirewallProxy(
            scope = scope,
            config = { FirewallConfig() },
            monitor = null,
            policy = FakePolicy(),
            audit = AuditLog(null) { false },
            onState = {},
        )
        proxy.start("127.0.0.1", proxyPort, upstream.localPort)
        val bound = proxy.activity.value
        assertEquals(1L, bound)
        // The UI badge reads frames, not the bind: an idle listener has nothing to show.
        assertEquals(0L, proxy.frames.value)
        try {
            Socket("127.0.0.1", proxyPort).use { client ->
                val hello = ByteArrayOutputStream()
                AdbFrameCodec.write(hello, AdbFrameCodec.A_CNXN, 0x01000001, 4096, "host::".toByteArray())
                client.getOutputStream().write(hello.toByteArray())
                client.getOutputStream().flush()
                val server = withTimeout(3_000) { accepted.await() }

                // Before the device's A_CNXN the peer is unauthenticated: its frame
                // is refused and must not restart the idle timer.
                val open = ByteArrayOutputStream()
                AdbFrameCodec.write(open, AdbFrameCodec.A_OPEN, 7, 0, "shell:ls".toByteArray())
                client.getOutputStream().write(open.toByteArray())
                client.getOutputStream().flush()
                assertEquals(
                    AdbFrameCodec.A_CLSE,
                    withTimeout(3_000) { AdbFrameCodec.read(client.getInputStream()) }!!.command,
                )
                assertEquals("pre-auth frames are not activity", bound, proxy.activity.value)
                assertEquals("pre-auth frames are not traffic", 0L, proxy.frames.value)

                // The device's A_CNXN authenticates the transport and starts the clock.
                val cnxn = ByteArrayOutputStream()
                AdbFrameCodec.write(cnxn, AdbFrameCodec.A_CNXN, 0, 0, ByteArray(0))
                server.getOutputStream().write(cnxn.toByteArray())
                server.getOutputStream().flush()
                assertNotNull(withTimeout(3_000) { AdbFrameCodec.read(client.getInputStream()) })
                val authenticated = proxy.activity.value
                assertTrue("authentication is activity", authenticated > bound)

                val afterAuth = ByteArrayOutputStream()
                AdbFrameCodec.write(afterAuth, AdbFrameCodec.A_OPEN, 8, 0, "shell:ls".toByteArray())
                client.getOutputStream().write(afterAuth.toByteArray())
                client.getOutputStream().flush()
                // The upstream socket still carries the host's A_CNXN from the
                // handshake, so the first frame read here is not necessarily the
                // A_OPEN. Only the A_OPEN proves the relay ticked the counters:
                // it reads and counts a frame before it forwards it.
                val relayed = withTimeout(3_000) {
                    var frame = AdbFrameCodec.read(server.getInputStream())
                    while (frame != null && frame.command != AdbFrameCodec.A_OPEN) {
                        frame = AdbFrameCodec.read(server.getInputStream())
                    }
                    frame
                }
                assertNotNull("the command reaches the daemon", relayed)
                assertTrue("a relayed command is activity", proxy.activity.value > authenticated)
                assertEquals("a relayed command is the traffic badge", 1L, proxy.frames.value)
            }
        } finally {
            proxy.stop()
            upstreamJob.cancel()
            scope.cancel()
            upstream.close()
        }
    }

    @Test
    fun replacesAnIdleSessionAtThePerPeerCap() = runBlocking {
        val upstream = ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val accepted = Channel<Socket>(Channel.UNLIMITED)
        val upstreamScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val acceptJob = upstreamScope.launch {
            while (isActive) accepted.send(upstream.accept())
        }
        val proxyPort = freePort()
        val audit = AuditLog(null) { false }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val states = CopyOnWriteArrayList<FirewallState>()
        val proxy = FirewallProxy(
            scope = scope,
            config = { FirewallConfig() },
            monitor = null,
            policy = FakePolicy(),
            audit = audit,
            maxConnections = 4,
            maxPerPeer = 2,
            idleEvictionMs = 0,
            onState = { states.add(it) },
        )
        proxy.start("127.0.0.1", proxyPort, upstream.localPort)
        val opened = mutableListOf<Pair<Socket, Socket>>()
        try {
            repeat(2) { opened += connectAndAuthenticate(proxyPort, accepted) }
            awaitSessions(states, 2)
            val (firstClient, _) = opened[0]
            val third = connectAndAuthenticate(proxyPort, accepted)

            assertEquals(-1, firstClient.getInputStream().read())
            assertEquals(2, states.last().activeSessions)
            assertTrue(audit.entries.value.any { it.event == "session_evicted" })
            third.first.close()
        } finally {
            opened.forEach { (client, server) ->
                runCatching { client.close() }
                runCatching { server.close() }
            }
            proxy.stop()
            acceptJob.cancel()
            upstreamScope.cancel()
            scope.cancel()
            upstream.close()
        }
    }

    @Test
    fun doesNotEvictASessionWithAnOpenStream() = runBlocking {
        val upstream = ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val accepted = Channel<Socket>(Channel.UNLIMITED)
        val upstreamScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val acceptJob = upstreamScope.launch {
            while (isActive) accepted.send(upstream.accept())
        }
        val proxyPort = freePort()
        val audit = AuditLog(null) { false }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val states = CopyOnWriteArrayList<FirewallState>()
        val proxy = FirewallProxy(
            scope = scope,
            config = { FirewallConfig() },
            monitor = null,
            policy = FakePolicy(),
            audit = audit,
            maxConnections = 4,
            maxPerPeer = 2,
            idleEvictionMs = 0,
            onState = { states.add(it) },
        )
        proxy.start("127.0.0.1", proxyPort, upstream.localPort)
        val opened = mutableListOf<Pair<Socket, Socket>>()
        try {
            repeat(2) { opened += connectAndAuthenticate(proxyPort, accepted) }
            opened.forEachIndexed { index, (client, server) ->
                val open = ByteArrayOutputStream()
                AdbFrameCodec.write(open, AdbFrameCodec.A_OPEN, 7 + index, 0, "shell:sh".toByteArray())
                client.getOutputStream().apply {
                    write(open.toByteArray())
                    flush()
                }
                assertNotNull(withTimeout(3_000) { AdbFrameCodec.read(server.getInputStream()) })
            }

            val third = Socket("127.0.0.1", proxyPort).apply { soTimeout = 3_000 }
            val hello = ByteArrayOutputStream()
            AdbFrameCodec.write(hello, AdbFrameCodec.A_CNXN, 0x01000001, 4096, "host::".toByteArray())
            third.getOutputStream().apply {
                write(hello.toByteArray())
                flush()
            }
            assertEquals(-1, third.getInputStream().read())
            assertEquals(2, states.last().activeSessions)
            assertTrue(
                audit.entries.value.any {
                    it.event == "proxy_error" && it.detail == "connection limit reached"
                },
            )
            third.close()
        } finally {
            opened.forEach { (client, server) ->
                runCatching { client.close() }
                runCatching { server.close() }
            }
            proxy.stop()
            acceptJob.cancel()
            upstreamScope.cancel()
            scope.cancel()
            upstream.close()
        }
    }

    private suspend fun connectAndAuthenticate(
        proxyPort: Int,
        accepted: Channel<Socket>,
    ): Pair<Socket, Socket> {
        val client = Socket("127.0.0.1", proxyPort).apply { soTimeout = 3_000 }
        val hello = ByteArrayOutputStream()
        AdbFrameCodec.write(hello, AdbFrameCodec.A_CNXN, 0x01000001, 4096, "host::".toByteArray())
        client.getOutputStream().apply {
            write(hello.toByteArray())
            flush()
        }
        val server = withTimeout(3_000) { accepted.receive() }
        // plainUpstream already wrote the client's A_CNXN; the daemon answers
        // with its own, which marks the relay transport authenticated.
        assertNotNull(withTimeout(3_000) { AdbFrameCodec.read(server.getInputStream()) })
        val ack = ByteArrayOutputStream()
        AdbFrameCodec.write(ack, AdbFrameCodec.A_CNXN, 0, 0, ByteArray(0))
        server.getOutputStream().apply {
            write(ack.toByteArray())
            flush()
        }
        assertNotNull(withTimeout(3_000) { AdbFrameCodec.read(client.getInputStream()) })
        return client to server
    }

    /**
     * The pre-auth deadline is an absolute one, not a read timeout: a transport that
     * authenticated and then went quiet must stay open. A read timeout armed before
     * authentication keeps running on the read that is already blocked when the
     * device's A_CNXN arrives, so clearing it afterwards does not cover that read and
     * the transport was closed right after connecting.
     */
    @Test
    fun anAuthenticatedTransportSurvivesAQuietPeriod() = runBlocking {
        val upstream = ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val accepted = Channel<Socket>(Channel.UNLIMITED)
        val upstreamScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val acceptJob = upstreamScope.launch {
            while (isActive) accepted.send(upstream.accept())
        }
        val proxyPort = freePort()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val proxy = FirewallProxy(
            scope = scope,
            config = { FirewallConfig() },
            monitor = null,
            policy = FakePolicy(),
            audit = AuditLog(null) { false },
            preAuthTimeoutMs = 400,
            onState = {},
        )
        proxy.start("127.0.0.1", proxyPort, upstream.localPort)
        try {
            val (client, server) = connectAndAuthenticate(proxyPort, accepted)
            client.use {
                // Three times the pre-auth deadline, with nothing on the wire.
                delay(1_200)
                assertEquals("the quiet transport is still up", 1, proxy.activeSessions)

                val open = ByteArrayOutputStream()
                AdbFrameCodec.write(open, AdbFrameCodec.A_OPEN, 7, 0, "shell:ls".toByteArray())
                client.getOutputStream().apply {
                    write(open.toByteArray())
                    flush()
                }
                // The upstream carries the host's A_CNXN from the handshake first.
                val relayed = withTimeout(3_000) {
                    var frame = AdbFrameCodec.read(server.getInputStream())
                    while (frame != null && frame.command != AdbFrameCodec.A_OPEN) {
                        frame = AdbFrameCodec.read(server.getInputStream())
                    }
                    frame
                }
                assertNotNull("a command after the quiet period still reaches adbd", relayed)
            }
        } finally {
            proxy.stop()
            acceptJob.cancel()
            upstreamScope.cancel()
            scope.cancel()
            upstream.close()
        }
    }

    /**
     * A rebind closes the old socket and binds a new one. The old accept loop wakes
     * on the close, and its wakeup must not report the listener that replaced it as
     * down: that is a green-to-red flip on a relay that is accepting, and the next
     * tick would then close a working listener to "repair" it.
     */
    @Test
    fun aRebindLeavesOneLiveListener() = runBlocking {
        val upstream = ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val accepted = Channel<Socket>(Channel.UNLIMITED)
        val upstreamScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val acceptJob = upstreamScope.launch {
            while (isActive) accepted.send(upstream.accept())
        }
        val proxyPort = freePort()
        val states = CopyOnWriteArrayList<FirewallState>()
        val audit = AuditLog(null) { false }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val proxy = FirewallProxy(
            scope = scope,
            config = { FirewallConfig() },
            monitor = null,
            policy = FakePolicy(),
            audit = audit,
            onState = { states.add(it) },
        )
        try {
            proxy.start("127.0.0.1", proxyPort, upstream.localPort)
            proxy.start("127.0.0.1", proxyPort, upstream.localPort)
            assertTrue(
                "the replacement listener is the one the service sees",
                proxy.isListeningOn("127.0.0.1", proxyPort, upstream.localPort),
            )
            val (client, _) = connectAndAuthenticate(proxyPort, accepted)
            client.close()
            awaitSessions(states, 0)
            assertEquals("a rebind does not leave a stale error behind", "", states.last().lastError)
            assertTrue("the replacement listener is the one published", states.last().listening)
            assertTrue(
                "the superseded socket's wakeup is not a reported failure",
                audit.entries.value.none { it.event == "proxy_error" },
            )
        } finally {
            proxy.stop()
            acceptJob.cancel()
            upstreamScope.cancel()
            scope.cancel()
            upstream.close()
        }
    }

    /**
     * The predicate the service reconciles a tick with: a stopped relay matches no
     * address, so the tick rebinds instead of trusting the last published endpoint.
     */
    @Test
    fun aStoppedProxyMatchesNoAddress() = runBlocking {
        val upstream = ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val proxyPort = freePort()
        val audit = AuditLog(null) { false }
        val states = CopyOnWriteArrayList<FirewallState>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val proxy = FirewallProxy(
            scope = scope,
            config = { FirewallConfig() },
            monitor = null,
            policy = FakePolicy(),
            audit = audit,
            onState = { states.add(it) },
        )
        proxy.start("127.0.0.1", proxyPort, upstream.localPort)
        assertTrue(proxy.isListeningOn("127.0.0.1", proxyPort, upstream.localPort))
        proxy.stop()
        assertFalse(proxy.isListening)
        assertFalse(proxy.isListeningOn("127.0.0.1", proxyPort, upstream.localPort))
        // A deliberate stop is not a listener failure: the audit must not blame the
        // socket for a close the user asked for, and the next publish must not carry
        // it as the relay's error.
        assertTrue(audit.entries.value.none { it.event == "proxy_error" })
        assertEquals("", states.last().lastError)
        scope.cancel()
        upstream.close()
    }

    private suspend fun awaitSessions(states: List<FirewallState>, expected: Int) {
        withTimeout(3_000) {
            while (states.lastOrNull()?.activeSessions != expected) delay(10)
        }
    }
    private fun freePort(): Int =
        ServerSocket(0).use { it.localPort }
}
