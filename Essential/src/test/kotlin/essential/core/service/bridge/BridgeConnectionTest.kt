package essential.core.service.bridge

import PluginTest.Companion.loadGame
import arc.util.Log
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Who gets a server thread, how long an unauthenticated peer may hold it, and the client's retries. */
class BridgeConnectionTest {
    private lateinit var originalConf: BridgeConfig

    @BeforeTest
    fun setup() {
        loadGame(true)
        originalConf = BridgeService.conf
    }

    @AfterTest
    fun tearDown() {
        BridgeService.conf = originalConf
    }

    private fun withServer(handshakeTimeoutMs: Long, block: (port: Int) -> Unit) {
        val listener = ServerSocket(0)
        BridgeService.conf = BridgeConfig(address = "127.0.0.1", port = listener.localPort, sharedSecret = "c".repeat(32))
        val server = Server(listener, handshakeTimeoutMs)
        Thread(server, "bridge-connection-test-server").apply { isDaemon = true; start() }
        try {
            block(listener.localPort)
        } finally {
            server.shutdown()
        }
    }

    private fun connect(port: Int) = Socket("127.0.0.1", port).apply { soTimeout = 3000 }

    private fun readChallenge(socket: Socket) {
        val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
        assertEquals("auth-challenge", readBridgeLine(reader))
        readBridgeLine(reader)
    }

    /** Whether the server has closed the connection; waits at most the socket's read timeout. */
    private fun isDropped(socket: Socket): Boolean = try {
        socket.getInputStream().read() == -1
    } catch (_: SocketTimeoutException) {
        false
    } catch (_: SocketException) {
        true
    }

    @Test
    fun fourSimultaneousClientsAllReceiveAChallenge() = withServer(BridgeTuning.HANDSHAKE_TIMEOUT_MS) { port ->
        val sockets = List(4) { connect(port) }
        try {
            sockets.forEach(::readChallenge)
        } finally {
            sockets.forEach(Socket::close)
        }
    }

    @Test
    fun aSlowDripPeerIsDroppedByTheHandshakeDeadline() = withServer(500L) { port ->
        connect(port).use { socket ->
            readChallenge(socket)
            socket.soTimeout = 100
            val giveUp = System.currentTimeMillis() + 2500
            var dropped = false
            while (!dropped && System.currentTimeMillis() < giveUp) {
                dropped = try {
                    socket.getOutputStream().write('a'.code)
                    isDropped(socket)
                } catch (_: SocketException) {
                    true
                }
            }
            assertTrue(dropped, "a byte every 100 ms must not keep an unauthenticated connection open")
        }
    }

    @Test
    fun anOverlongLineBeforeAuthenticationIsDropped() = withServer(BridgeTuning.HANDSHAKE_TIMEOUT_MS) { port ->
        connect(port).use { socket ->
            readChallenge(socket)
            socket.getOutputStream().write("a".repeat(BridgeTuning.MAX_AUTH_LINE_LENGTH + 1).toByteArray())
            assertTrue(isDropped(socket), "the pre-authentication line cap was not applied")
        }
    }

    @Test
    fun theClientKeepsRetryingAndReportsOneErrorPerOutage() {
        val peer = ServerSocket(0)
        BridgeService.conf = BridgeConfig(address = "127.0.0.1", port = peer.localPort, sharedSecret = "r".repeat(32))
        val errors = CopyOnWriteArrayList<String>()
        val previousLogger = Log.logger
        Log.logger = Log.LogHandler { level, text -> if (level == Log.LogLevel.err) errors.add(text) }
        val client = Client(10L)
        val lastHandshake = CountDownLatch(1)
        val drops = BridgeTuning.RECONNECT_ERROR_AFTER_ATTEMPTS + 1
        fun handshake(socket: Socket): BufferedReader {
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream()))
            writer.write("auth-challenge\n${createBridgeChallenge()}\n")
            writer.flush()
            readBridgeLine(reader)
            readBridgeLine(reader)
            return reader
        }
        Thread {
            try {
                // Every second one is closed only after the handshake, as a host with another secret does.
                repeat(drops) { attempt -> peer.accept().use { if (attempt % 2 == 1) handshake(it) } }
                peer.accept().use { socket ->
                    val reader = handshake(socket)
                    lastHandshake.countDown()
                    while (readBridgeLine(reader) != null) { /* drain until the client hangs up */ }
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        try {
            client.run()
            val field = Client::class.java.getDeclaredField("isConnected").apply { isAccessible = true }
            val connected = field.get(client) as AtomicBoolean
            assertTrue(lastHandshake.await(5, TimeUnit.SECONDS), "the client gave up before the bridge host came back")
            val giveUp = System.currentTimeMillis() + 2000
            while (!connected.get() && System.currentTimeMillis() < giveUp) Thread.sleep(16)
            assertTrue(connected.get(), "the client never reported the connection")
            assertEquals(1, errors.size, "one error per outage, got: $errors")
        } finally {
            client.cancel()
            peer.close()
            Log.logger = previousLogger
        }
    }
}
