package essential.core.service.bridge

import arc.Core
import arc.util.Log
import arc.util.serialization.Json
import essential.common.rootPath
import essential.core.service.bridge.BridgeService.Companion.bundle
import essential.core.service.bridge.BridgeService.Companion.conf
import mindustry.Vars
import mindustry.gen.Call
import mindustry.net.Administration
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.time.LocalDateTime
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

class Server(
    private var server: ServerSocket? = null,
    private val handshakeTimeoutMs: Long = BridgeTuning.HANDSHAKE_TIMEOUT_MS
) : Runnable {
    companion object {
        fun bind(port: Int): Server? = try {
            Server(ServerSocket(port))
        } catch (_: IOException) {
            null
        }
    }

    var lastSentMessage: String = ""
    val clients = CopyOnWriteArrayList<Socket>()
    // A connection holds its thread for as long as it lives, so nothing may queue: one thread each.
    private val executor = ThreadPoolExecutor(
        0,
        BridgeTuning.MAX_CLIENTS,
        BridgeTuning.SERVER_THREAD_KEEP_ALIVE_SECONDS,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        ThreadPoolExecutor.AbortPolicy()
    )

    // A single thread for outgoing lines: sendAll is called from the game thread, and order has to hold.
    private val sender = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(BridgeTuning.SERVER_SEND_QUEUE_CAPACITY),
        { Thread(it, "bridge-server-sender").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy()
    )

    override fun run() {
        try {
            val activeServer = server ?: ServerSocket(conf.port).also { server = it }
            while (!Thread.currentThread().isInterrupted) {
                val socket = activeServer.accept()
                if (clients.size >= BridgeTuning.MAX_CLIENTS) {
                    socket.close()
                    continue
                }
                try {
                    executor.execute { start(socket) }
                } catch (_: RejectedExecutionException) {
                    socket.close()
                }
            }
        } catch (_: SocketException) {
        } catch (e: Exception) {
            Log.err(e)
        }
    }

    fun shutdown() {
        executor.shutdownNow()
        sender.shutdownNow()
        try {
            server?.close()
        } catch (e: IOException) {
            Log.err(e)
        }
    }

    fun sendAll(type: String, msg: String) {
        val encodedMessage = encodeBridgePayload(msg)
        try {
            sender.execute { writeToClients(type, encodedMessage) }
        } catch (_: RejectedExecutionException) {
            Log.warn("Bridge message queue is full")
        }
    }

    private fun writeToClients(type: String, encodedMessage: String) {
        for (socket in clients) {
            // A peer that stops reading blocks the write with no timeout; closing the socket frees it.
            val stall = closeAfter(socket, BridgeTuning.SEND_TIMEOUT_MS)
            try {
                val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream()))
                writer.write(type)
                writer.newLine()
                writer.write(encodedMessage)
                writer.newLine()
                writer.flush()
            } catch (_: IOException) {
                clients.remove(socket)
                try {
                    socket.close()
                } catch (_: IOException) {
                }
            } finally {
                stall.cancel(false)
            }
        }
    }

    /** Closes [socket] unless the returned future is cancelled within [millis]. */
    private fun closeAfter(socket: Socket, millis: Long): CompletableFuture<Void> = CompletableFuture.runAsync(
        { val _ = runCatching { socket.close() } },
        CompletableFuture.delayedExecutor(millis, TimeUnit.MILLISECONDS)
    )

    private fun authenticate(reader: BufferedReader, writer: BufferedWriter): Boolean {
        val challenge = createBridgeChallenge()
        writer.write("auth-challenge")
        writer.newLine()
        writer.write(challenge)
        writer.newLine()
        writer.flush()

        val command = readBridgeLine(reader, BridgeTuning.MAX_AUTH_LINE_LENGTH)
        val response = readBridgeLine(reader, BridgeTuning.MAX_AUTH_LINE_LENGTH)
        return command == "auth-response" && response != null &&
            isValidBridgeAuthentication(conf.sharedSecret, challenge, response)
    }

    fun start(socket: Socket) {
        try {
            socket.use {
                val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream()))
                // Absolute, not soTimeout: that restarts on every byte, so a slow drip would keep the slot.
                val deadline = closeAfter(socket, handshakeTimeoutMs)
                val authenticated = try {
                    authenticate(reader, writer)
                } catch (e: IOException) {
                    Log.warn("Bridge handshake from @ failed: @", socket.inetAddress.hostAddress, e.message)
                    return
                } finally {
                    deadline.cancel(false)
                }
                if (!authenticated) {
                    Log.warn("Rejected unauthenticated bridge connection from @", socket.inetAddress.hostAddress)
                    return
                }

                clients.add(socket)
                Log.debug(bundle["network.server.connected", socket.inetAddress.hostAddress])
                while (!Thread.currentThread().isInterrupted) {
                    when (val command = readBridgeLine(reader) ?: break) {
                        // task-105: nothing in this repository ever sends "isBanned" - Client has no
                        // caller for it, and the ban list this would propagate is what the shared-
                        // database ban design (BridgeConfig.sharing.ban, unread anywhere) was meant to
                        // replace. Read as the dead ancestor of that design rather than a sender to
                        // build here; left in place, unreached, rather than deleted, since removing a
                        // handler is a bigger claim than not adding the sender it never had.
                        "isBanned" -> handleBanCheck(readBridgeLine(reader))
                        "exit" -> break
                        "message" -> readBridgeLine(reader)?.let(::decodeBridgePayload)?.let {
                            // The relay only ever wrote to sockets, so a broadcast from a client server
                            // never showed on the bridge host itself - Commands.kt's own server branch
                            // does both a sendAll and a local Call.sendMessage, and this path only did
                            // the first. Posted (and before the socket write) because this handler runs
                            // on the server's connection pool, genuinely off the game thread.
                            Core.app.post {
                                try {
                                    Call.sendMessage(it)
                                } catch (e: Exception) {
                                    Log.err("Failed to display a bridged broadcast on the host", e)
                                }
                            }
                            sendAll("message", it)
                        }
                        // task-105: Client.send("crash", ...) exists but nothing in the codebase calls
                        // it - there is no crash/uncaught-exception hook anywhere in essential/core to
                        // call it from. Building one is a new feature, not a narrow fix, so left unsent.
                        "crash" -> readBridgeLine(reader)?.let(::decodeBridgePayload)?.let(::writeCrashReport)
                        else -> {
                            Log.warn("Rejected unknown bridge command from @: @", socket.inetAddress.hostAddress, command)
                            break
                        }
                    }
                }
            }
        } catch (_: SocketException) {
        } catch (e: Exception) {
            Log.err(e)
        } finally {
            clients.remove(socket)
            Log.info(bundle["network.server.disconnected", socket.inetAddress.hostAddress])
        }
    }

    private fun handleBanCheck(encodedInfo: String?) {
        val info = encodedInfo?.let(::decodeBridgePayload)?.let {
            runCatching { Json().fromJson(Administration.PlayerInfo::class.java, it) }.getOrNull()
        } ?: return
        var banned = Vars.netServer.admins.isIDBanned(info.id)
        for (ip in info.ips) {
            if (Vars.netServer.admins.isIPBanned(ip)) {
                banned = true
                break
            }
        }
        if (banned) {
            info.banned = true
            sendAll("banned", Json().toJson(info, Administration.PlayerInfo::class.java))
        }
    }

    private fun writeCrashReport(stacktrace: String) {
        if (stacktrace.toByteArray().size > BridgeTuning.MAX_CRASH_REPORT_LENGTH) return
        // No ':' in the name: Windows cannot create such a file.
        val time = LocalDateTime.now().withNano(0).toString().replace(':', '-')
        rootPath.child("report/$time.txt").writeString(stacktrace)
    }
}
