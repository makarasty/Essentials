package essential.core.service.bridge

import arc.Core
import arc.util.Log
import essential.core.service.bridge.BridgeService.Companion.conf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import mindustry.gen.Call
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class Client(private val firstRetryDelayMs: Long = BridgeTuning.RECONNECT_DELAY_MS) : Runnable {
    private val messageQueue = ArrayBlockingQueue<String>(BridgeTuning.CLIENT_QUEUE_CAPACITY)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val isConnected = AtomicBoolean(false)
    private val isReconnecting = AtomicBoolean(false)

    @Volatile private var socket: Socket? = null
    @Volatile private var writer: BufferedWriter? = null
    var lastReceivedMessage: String? = ""

    @Volatile private var stopped = false
    @Volatile private var failures = 0
    @Volatile private var retryDelayMs = firstRetryDelayMs
    @Volatile private var connectedAt = 0L

    override fun run() {
        connect()
    }

    private fun connect() {
        scope.launch {
            val connectedSocket = Socket()
            try {
                connectedSocket.connect(InetSocketAddress(conf.address, conf.port), BridgeTuning.CONNECT_TIMEOUT_MS)
                connectedSocket.soTimeout = BridgeTuning.AUTH_READ_TIMEOUT_MS
                val connectedReader = BufferedReader(InputStreamReader(connectedSocket.getInputStream()))
                val connectedWriter = BufferedWriter(OutputStreamWriter(connectedSocket.getOutputStream()))
                if (!authenticate(connectedReader, connectedWriter)) {
                    throw SecurityException("Bridge authentication failed")
                }

                connectedSocket.soTimeout = 0
                socket = connectedSocket
                // cancel() may have run while this connect was blocked, with no socket to close yet.
                if (stopped) {
                    closeConnection()
                    return@launch
                }
                writer = connectedWriter
                isConnected.set(true)
                connectedAt = System.currentTimeMillis()
                Log.info(BridgeService.bundle["network.client.connected", conf.address])
                startReading(connectedReader)
                startWriting()
            } catch (e: Exception) {
                val _ = runCatching { connectedSocket.close() }
                handleConnectionFailure(e)
            }
        }
    }

    private fun authenticate(reader: BufferedReader, writer: BufferedWriter): Boolean {
        val command = readBridgeLine(reader)
        val challenge = readBridgeLine(reader)
        if (command != "auth-challenge" || challenge == null) return false
        writer.write("auth-response")
        writer.newLine()
        writer.write(bridgeAuthenticationResponse(conf.sharedSecret, challenge))
        writer.newLine()
        writer.flush()
        return true
    }

    private fun handleConnectionFailure(e: Exception) {
        closeConnection()
        if (stopped || !isReconnecting.compareAndSet(false, true)) return
        // The server sends no "accepted" line, so a link it closes at once (wrong secret, full) is the same outage.
        if (connectedAt != 0L && System.currentTimeMillis() - connectedAt > BridgeTuning.STABLE_CONNECTION_MS) {
            failures = 0
            retryDelayMs = firstRetryDelayMs
        }
        connectedAt = 0L
        val attempt = ++failures
        // Warnings while it may still be a blip, one error, then quiet until a connection succeeds.
        if (attempt < BridgeTuning.RECONNECT_ERROR_AFTER_ATTEMPTS) {
            Log.warn("Connection failed (attempt $attempt): ${e.message}")
        } else if (attempt == BridgeTuning.RECONNECT_ERROR_AFTER_ATTEMPTS) {
            Log.err("Failed to connect after $attempt attempts, still retrying: ${e.message}")
        }
        val delayMs = retryDelayMs
        retryDelayMs = (delayMs * 2).coerceAtMost(BridgeTuning.MAX_RECONNECT_DELAY_MS)
        scope.launch {
            delay(delayMs)
            isReconnecting.set(false)
            connect()
        }
    }

    private fun startReading(reader: BufferedReader) {
        scope.launch {
            try {
                while (isConnected.get()) {
                    when (val command = readBridgeLine(reader) ?: break) {
                        "message" -> {
                            val message = readBridgeLine(reader)?.let(::decodeBridgePayload)
                                ?: throw IOException("Invalid bridge message payload")
                            lastReceivedMessage = message
                            // task-104/task-174: this reader runs on scope's Dispatchers.IO, a real
                            // thread distinct from the main loop, unlike an arc Timer.Task - calling
                            // an engine Call straight from here races the main thread's own tick over
                            // the same connection list. Posted, with its own try/catch, because arc's
                            // TaskQueue.run() invokes a posted runnable bare.
                            Core.app.post {
                                try {
                                    Call.sendMessage(message)
                                } catch (e: Exception) {
                                    Log.err("Failed to display a bridged message", e)
                                }
                            }
                        }
                        // task-105: never sent by the server (its only sender, handleBanCheck, is
                        // itself unreached, see Server.kt), and this reads the payload without
                        // applying anything even if it arrived - the ban-sharing half of the protocol
                        // is dead end to end. See BridgeConfig.SharingConfig.ban, read by nothing.
                        "banned" -> readBridgeLine(reader) ?: throw IOException("Missing bridge ban payload")
                        "exit" -> break
                        else -> throw IOException("Unknown bridge command: $command")
                    }
                }
                handleConnectionFailure(IOException("Connection closed by server"))
            } catch (e: Exception) {
                if (isConnected.get()) handleConnectionFailure(e)
            }
        }
    }

    private fun startWriting() {
        scope.launch {
            try {
                while (isConnected.get()) {
                    val message = messageQueue.poll(BridgeTuning.WRITER_POLL_MS, TimeUnit.MILLISECONDS) ?: continue
                    val activeWriter = writer ?: throw IOException("Bridge connection has no writer")
                    synchronized(activeWriter) {
                        activeWriter.write(message)
                        activeWriter.flush()
                    }
                }
            } catch (e: Exception) {
                if (isConnected.get()) handleConnectionFailure(e)
            }
        }
    }

    fun cancel() {
        stopped = true
        closeConnection()
        scope.cancel()
    }

    private fun closeConnection() {
        isConnected.set(false)
        writer = null
        try {
            socket?.close()
        } catch (e: IOException) {
            Log.err("Error closing bridge connection", e)
        } finally {
            socket = null
        }
    }

    fun message(message: String) {
        sendPayload("message", message)
    }

    fun send(command: String, vararg parameter: String?) {
        when (command) {
            "crash" -> sendPayload("crash", parameter.firstOrNull().orEmpty())
            "exit" -> {
                // task-105: this used to map straight to closeConnection(), which never wrote the
                // word "exit" to the wire - so the peer's own "exit" handler (Server.kt) could never
                // fire from a clean client shutdown, only from the socket close that followed it.
                // Written synchronously, not queued through sendPayload/messageQueue, because
                // BridgeService.dispose() calls cancel() (which stops the writer coroutine)
                // immediately after this returns.
                // Accepted: send() runs on the caller's thread (dispose() calls it from the game
                // thread) and this write has no timeout, unlike the read side's soTimeout - a stalled
                // peer with a full TCP receive window blocks shutdown indefinitely. 5 bytes, so the
                // exposure is narrow; upgrade path if it ever bites is moving this write onto the
                // daemon executor with a bounded join, the way the rest of this class treats socket IO.
                val activeWriter = writer
                if (activeWriter != null) {
                    try {
                        synchronized(activeWriter) {
                            activeWriter.write("exit")
                            activeWriter.newLine()
                            activeWriter.flush()
                        }
                    } catch (_: IOException) {
                    }
                }
                closeConnection()
            }
            else -> Log.warn("Unknown bridge command: $command")
        }
    }

    private fun sendPayload(command: String, payload: String) {
        if (!isConnected.get()) {
            Log.warn("Cannot send bridge message: not connected")
            return
        }
        if (payload.toByteArray().size > BridgeTuning.MAX_LINE_LENGTH / 2) {
            Log.warn("Bridge message exceeds the configured size limit")
            return
        }
        if (!messageQueue.offer("$command\n${encodeBridgePayload(payload)}\n")) {
            Log.warn("Bridge message queue is full")
        }
    }
}
