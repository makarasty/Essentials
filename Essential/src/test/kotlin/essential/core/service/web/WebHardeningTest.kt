package essential.core.service.web

import arc.util.Log
import com.sun.net.httpserver.HttpServer
import essential.common.database.data.PlayerData
import essential.common.database.data.updateAccountCredentials
import essential.common.rootPath
import essential.core.isGlobalMute
import essential.core.service.chat.ChatService
import essential.core.service.web.auth.LoginRequest
import essential.core.service.web.auth.LoginThrottle
import essential.core.service.web.auth.SessionRevocations
import essential.core.service.web.auth.UserSession
import essential.core.service.web.auth.account
import essential.core.service.web.auth.isCurrent
import essential.core.service.web.maps.MapController
import essential.core.service.web.maps.MapUploader
import essential.core.service.web.maps.inflatesPast
import essential.core.service.web.maps.mapSize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import mindustry.Vars
import mindustry.io.SaveIO
import org.mindrot.jbcrypt.BCrypt
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.DeflaterOutputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The web surface authenticates real accounts, so each of these describes a way in that used to be open:
 * an unauthenticated caller reading account state out of the login responses, a session that outlived
 * both its configured lifetime and its owner's logout, and a message reaching game chat without any of
 * the filters an in-game message goes through.
 */
class WebHardeningTest {
    private lateinit var server: WebServer

    @BeforeTest
    fun setup() {
        PluginTest.loadGame(true)
        server = WebServer()
        server.start()
    }

    @AfterTest
    fun cleanup() {
        server.stop()
    }

    private class Response(val status: Int, val body: String, val setCookie: String?, val headers: Map<String?, List<String>>)

    private fun request(
        method: String,
        path: String,
        body: String? = null,
        cookie: String? = null,
        contentType: String = "application/json",
        chunked: Boolean = false,
        bytes: ByteArray? = body?.toByteArray(Charsets.UTF_8)
    ): Response {
        val connection =
            URI("http://127.0.0.1:${server.boundPort}$path").toURL().openConnection() as HttpURLConnection
        connection.requestMethod = method
        // Nothing here should take seconds. A handler that reaches onGameThread would otherwise wait
        // forever, because the test harness only drains Core.app when pumpApp is called.
        connection.connectTimeout = 10_000
        connection.readTimeout = 10_000
        cookie?.let { connection.setRequestProperty("Cookie", it) }
        if (bytes != null) {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", contentType)
            if (chunked) connection.setChunkedStreamingMode(16)
            connection.outputStream.use { it.write(bytes) }
        }
        try {
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.use { it.readBytes().decodeToString() } ?: ""
            return Response(status, text, connection.getHeaderField("Set-Cookie"), connection.headerFields)
        } finally {
            connection.disconnect()
        }
    }

    /**
     * A message that gets past the guards is broadcast through onGameThread, and Core.app's queue is only
     * drained when a test pumps it. Every expectation of a 200 from the chat endpoint runs inside this, so
     * that a 403 elsewhere in these tests is known to come from the guard rather than from the endpoint
     * being closed to everyone.
     */
    private fun <T> pumping(block: () -> T): T {
        val stop = AtomicBoolean(false)
        val pump = Thread {
            while (!stop.get()) {
                PluginTest.pumpApp()
                Thread.sleep(16)
            }
        }
        pump.isDaemon = true
        pump.start()
        try {
            return block()
        } finally {
            stop.set(true)
            pump.join(2000)
        }
    }

    private fun loginBody(username: String, password: String) =
        Json.encodeToString(LoginRequest.serializer(), LoginRequest(username, password))

    /** A player whose account is set up far enough that a correct password logs in. */
    private fun registeredPlayer(password: String): PlayerData {
        val data = PluginTest.newPlayer().second
        data.accountID = "account-${System.nanoTime()}"
        data.accountPW = BCrypt.hashpw(password, BCrypt.gensalt())
        data.discordID = "discord-${System.nanoTime()}"
        // update() no longer writes accountID/accountPW (a4cb2f83); credentials have their own writer
        runBlocking {
            data.update()
            updateAccountCredentials(data.id, data.accountID, data.accountPW!!)
        }
        return data
    }

    private fun sessionCookieFor(data: PlayerData, password: String): String {
        val accountID = data.accountID ?: fail("account ID was not stored")
        val login = request("POST", "/api/auth/login", loginBody(accountID, password))
        assertEquals(200, login.status, "a correct password no longer logs in: ${login.body}")
        return login.setCookie?.substringBefore(';') ?: fail("login returned no session cookie")
    }

    @Test
    fun every_failed_login_answers_the_same_thing() {
        val existing = PluginTest.newPlayer().second
        // A row that exists but never registered: an account ID with no password hash behind it.
        existing.accountID = "existing-${System.nanoTime()}"
        runBlocking { existing.update() }

        val unknown = request(
            "POST",
            "/api/auth/login",
            loginBody("no-such-account-${System.nanoTime()}", "wrong")
        )
        val notSetUp = request("POST", "/api/auth/login", loginBody(existing.accountID!!, "wrong"))

        assertEquals(401, unknown.status)
        assertEquals(401, notSetUp.status, "an existing account is answered differently from an unknown one")
        assertEquals(
            unknown.body,
            notSetUp.body,
            "the login response tells an unauthenticated caller whether the account id exists"
        )
    }

    @Test
    fun the_stored_account_id_is_not_an_oracle() {
        val data = registeredPlayer("correct horse battery staple")
        val accountID = data.accountID ?: fail("account ID was not stored")

        val guess = request("POST", "/api/auth/login", loginBody(accountID, accountID))
        val otherGuess = request("POST", "/api/auth/login", loginBody(accountID, "some other guess"))

        assertEquals(401, guess.status, "the stored account ID submitted as a password is answered as its own case")
        assertEquals(guess.body, otherGuess.body, "a guess equal to the account ID is distinguishable from any other")
    }

    @Test
    fun a_muted_player_cannot_talk_through_the_web_panel() {
        val password = "web-panel-password"
        val data = registeredPlayer(password)
        val cookie = sessionCookieFor(data, password)

        val allowed = pumping { request("POST", "/api/server/chat", "hello everyone", cookie, "text/plain") }
        assertEquals(200, allowed.status, "an ordinary web message was refused: ${allowed.body}")

        data.chatMuted = true
        runBlocking { data.update() }

        val posted = request("POST", "/api/server/chat", "hello everyone", cookie, "text/plain")
        assertEquals(403, posted.status, "a muted player's message was broadcast from the web panel")
    }

    @Test
    fun a_blacklisted_message_is_refused_from_the_web_panel() {
        val password = "web-panel-password"
        val data = registeredPlayer(password)
        val cookie = sessionCookieFor(data, password)

        val blacklist = rootPath.child("chat_blacklist.txt")
        val savedList = if (blacklist.exists()) blacklist.readString("UTF-8") else null
        val savedEnabled = ChatService.conf.blacklist.enabled
        try {
            blacklist.writeString("forbiddenword")
            ChatService.conf.blacklist.enabled = true

            val clean = pumping { request("POST", "/api/server/chat", "a clean message", cookie, "text/plain") }
            assertEquals(200, clean.status, "an unlisted message was refused: ${clean.body}")

            val posted = request("POST", "/api/server/chat", "a forbiddenword here", cookie, "text/plain")
            assertEquals(403, posted.status, "the web chat endpoint broadcast a blacklisted message")
        } finally {
            ChatService.conf.blacklist.enabled = savedEnabled
            savedList?.let { blacklist.writeString(it) }
        }
    }

    @Test
    fun a_session_expires_and_a_logout_revokes_the_copies_of_it() {
        val saved = WebService.conf
        try {
            WebService.conf = saved.copy(sessionDuration = 60)
            val now = System.currentTimeMillis()

            assertTrue(UserSession("1", "web-session-user", "web-session-user", now).isCurrent())
            assertFalse(
                UserSession("1", "web-session-user", "web-session-user", now - 61_000).isCurrent(),
                "a session older than sessionDuration still authenticated"
            )
            assertFalse(
                UserSession("1", "web-session-user", "web-session-user").isCurrent(),
                "a cookie carrying no issue time still authenticated"
            )

            val copied = UserSession("1", "web-session-user", "web-session-user", System.currentTimeMillis())
            assertTrue(copied.isCurrent())
            SessionRevocations.revoke(copied)
            assertFalse(copied.isCurrent(), "a copied cookie survived the logout of its owner")

            // Revocation is per account row, not per name: another row must be untouched by it.
            assertTrue(UserSession("2", "web-session-user", "web-session-user", System.currentTimeMillis()).isCurrent())
        } finally {
            WebService.conf = saved
        }
    }

    @Test
    fun a_web_message_cannot_paint_itself_in_mindustry_markup() {
        val password = "web-panel-password"
        val data = registeredPlayer(password)
        val cookie = sessionCookieFor(data, password)

        val marker = "marker${System.nanoTime()}"
        val posted = pumping { request("POST", "/api/server/chat", "[coral]$marker", cookie, "text/plain") }
        assertEquals(200, posted.status, "an ordinary web message was refused: ${posted.body}")

        val history = request("GET", "/api/server/chat", cookie = cookie).body
        assertTrue(
            history.contains("[[coral]$marker"),
            "a colour tag reached game chat unescaped, so a web message can forge a server line: $history"
        )
    }

    @Test
    fun logout_stops_every_copy_of_the_cookie_not_just_the_caller_s() {
        val password = "web-panel-password"
        val data = registeredPlayer(password)
        val cookie = sessionCookieFor(data, password)

        assertEquals(200, request("GET", "/api/auth/status", cookie = cookie).status)
        assertEquals(200, request("GET", "/api/auth/logout", cookie = cookie).status)

        val replayed = request("GET", "/api/auth/status", cookie = cookie)
        assertEquals(401, replayed.status, "a copy of the cookie still authenticated after its owner logged out")
    }

    @Test
    fun a_body_is_refused_before_it_is_received_unless_its_size_is_announced_and_small() {
        val huge = loginBody("someone", "x".repeat(5000))
        assertEquals(413, request("POST", "/api/auth/login", huge).status)
        assertEquals(411, request("POST", "/api/auth/login", loginBody("someone", "x"), chunked = true).status)

        val data = registeredPlayer("web-panel-password")
        val cookie = sessionCookieFor(data, "web-panel-password")
        assertEquals(413, request("POST", "/api/server/chat", "x".repeat(401), cookie, "text/plain").status)
        assertEquals(411, request("POST", "/api/server/chat", "hi", cookie, "text/plain", chunked = true).status)
    }

    @Test
    fun a_map_that_unpacks_without_bound_is_recognised() {
        fun zipped(mebibytes: Int): ByteArray {
            val out = ByteArrayOutputStream()
            DeflaterOutputStream(out).use { zip ->
                val block = ByteArray(1024 * 1024)
                repeat(mebibytes) { zip.write(block) }
            }
            return out.toByteArray()
        }

        val bomb = zipped(65)
        assertTrue(bomb.size < 200_000, "the bomb is meant to be small on the wire: ${bomb.size}")
        assertTrue(inflatesPast(bomb))
        assertFalse(inflatesPast(zipped(1)))
    }

    /** A renderer that answers nothing until [release] is counted down, so that requests pile up behind it. */
    private fun withHeldRenderer(block: (MapController, CoroutineScope, CountDownLatch) -> Unit) {
        val release = CountDownLatch(1)
        val renderer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        renderer.createContext("/") { exchange ->
            exchange.requestBody.transferTo(OutputStream.nullOutputStream())
            release.await()
            // no jobId in the answer: the controller takes this for a direct renderer and posts again
            val image = "image".toByteArray()
            exchange.sendResponseHeaders(200, image.size.toLong())
            exchange.responseBody.use { it.write(image) }
        }
        // in parallel: one at a time, each answer waits on Windows' delayed ACK and the backlog takes tens of seconds
        val handlers = Executors.newCachedThreadPool()
        renderer.executor = handlers
        renderer.start()
        val saved = WebService.conf
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            WebService.conf = saved.copy(mapRenderServer = "http://127.0.0.1:${renderer.address.port}")
            val controller = MapController()
            controller.init(scope)
            block(controller, scope, release)
        } finally {
            release.countDown()
            scope.cancel()
            renderer.stop(0)
            handlers.shutdown()
            WebService.conf = saved
        }
    }

    private fun CoroutineScope.renderRequests(controller: MapController, count: Int): List<Deferred<ByteArray?>> {
        val run = System.nanoTime()
        return (0 until count).map { async { controller.queueFetchMapImage("$run-$it", ByteArray(1), "a.msav", "a") } }
    }

    @Test
    fun renders_waiting_on_a_slow_renderer_are_bounded() = withHeldRenderer { controller, _, release ->
        runBlocking {
            val requests = renderRequests(controller, 100)
            yield()
            release.countDown()
            val rendered = withTimeout(30_000) { requests.awaitAll() }.count { it != null }
            val queued = MapRenderTuning.MAX_QUEUED_FETCHES
            // the queue, plus the renders under way and the one task waiting for a free slot
            assertTrue(rendered in queued..queued + MapRenderTuning.CONCURRENT_FETCHES + 1, "$rendered of 100 were accepted")
        }
    }

    @Test
    fun a_shutdown_leaves_no_render_request_waiting() = withHeldRenderer { controller, scope, release ->
        runBlocking {
            val requests = renderRequests(controller, 20)
            yield()
            scope.cancel()
            release.countDown()
            withTimeout(30_000) { requests.awaitAll() }
        }
    }

    /** The start of a save file, which is all the upload check parses: up to the size in the map region. */
    private fun mapOfSize(width: Int, height: Int, realWidth: Int = width, version: Int = SaveIO.getSaveWriter().version): ByteArray {
        val meta = ByteArrayOutputStream()
        DataOutputStream(meta).run {
            writeShort(2)
            listOf("width", "$width", "height", "$height").forEach { writeUTF(it) }
        }
        val out = ByteArrayOutputStream()
        DataOutputStream(DeflaterOutputStream(out)).use {
            it.write(SaveIO.header)
            it.writeInt(version)
            it.writeInt(meta.size())
            it.write(meta.toByteArray())
            repeat(if (version >= 11) 2 else 1) { _ ->
                it.writeInt(3)
                it.write(ByteArray(3))
            }
            it.writeInt(4)
            it.writeShort(realWidth)
            it.writeShort(height)
        }
        return out.toByteArray()
    }

    private fun upload(cookie: String, file: ByteArray): Response {
        val head = "--b\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.msav\"\r\n\r\n"
        val body = head.toByteArray() + file + "\r\n--b--\r\n".toByteArray()
        return request("POST", "/api/maps/upload", cookie = cookie, contentType = "multipart/form-data; boundary=b", bytes = body)
    }

    @Test
    fun a_map_wider_than_the_editor_makes_is_refused() {
        val data = registeredPlayer("web-panel-password")
        val cookie = sessionCookieFor(data, "web-panel-password")
        val logger = Log.logger
        try {
            // the handler logs every refused map as an error
            Log.logger = Log.LogHandler { _, _ -> }
            // the second one lies in its tags about the size the game will allocate
            for (file in listOf(mapOfSize(WebServerTuning.MAX_MAP_SIDE + 1, 100), mapOfSize(100, 100, realWidth = 60_000))) {
                val refused = pumping { upload(cookie, file) }
                assertEquals(400, refused.status, refused.body)
                assertTrue(refused.body.contains("Invalid map dimensions"), refused.body)
            }
        } finally {
            Log.logger = logger
        }
    }

    @Test
    fun the_real_map_size_is_read_from_every_save_layout() {
        for (version in listOf(7, 10, 11, 13)) {
            assertEquals(321 to 100, mapSize(mapOfSize(5, 100, realWidth = 321, version = version)), "version $version")
        }
        val shipped = Vars.maps.all().first()
        assertEquals(shipped.width to shipped.height, mapSize(shipped.file.readBytes()), shipped.name())
    }

    @Test
    fun an_upload_larger_than_the_file_limit_is_refused_as_a_whole() {
        val data = registeredPlayer("web-panel-password")
        val cookie = sessionCookieFor(data, "web-panel-password")
        val saved = WebService.conf
        try {
            WebService.conf = saved.copy(maxFileSize = 10)
            val tooLarge = ByteArray(WebServerTuning.UPLOAD_FRAMING_LIMIT.toInt())
            assertEquals(413, pumping { upload(cookie, tooLarge) }.status)
        } finally {
            WebService.conf = saved
        }
    }

    @Test
    fun the_session_cookie_and_every_answer_carry_the_browser_protections() {
        val data = registeredPlayer("web-panel-password")
        val login = request("POST", "/api/auth/login", loginBody(data.accountID!!, "web-panel-password"))
        assertTrue(login.setCookie!!.contains("SameSite=lax", ignoreCase = true), login.setCookie)

        for (response in listOf(login, request("GET", "/index.html"), request("GET", "/api/auth/status"))) {
            fun header(name: String) = response.headers.entries.firstOrNull { it.key.equals(name, true) }?.value?.single()
            assertEquals("DENY", header("X-Frame-Options"))
            assertEquals("nosniff", header("X-Content-Type-Options"))
            assertEquals("same-origin", header("Referrer-Policy"))
        }
    }

    @Test
    fun a_banned_player_can_no_longer_reach_others_through_the_panel() {
        val data = registeredPlayer("web-panel-password")
        val cookie = sessionCookieFor(data, "web-panel-password")
        val upload = "--b\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.msav\"\r\n\r\nx\r\n--b--\r\n"
        Vars.netServer.admins.banPlayerID(data.uuid)
        try {
            pumping {
                assertEquals(403, request("POST", "/api/server/chat", "hello", cookie, "text/plain").status)
                assertEquals(403, request("DELETE", "/api/maps/no-such-map", cookie = cookie).status)
                assertEquals(403, request("POST", "/api/maps/upload", upload, cookie, "multipart/form-data; boundary=b").status)
            }
        } finally {
            Vars.netServer.admins.unbanPlayerID(data.uuid)
        }
        assertEquals(404, pumping { request("DELETE", "/api/maps/no-such-map", cookie = cookie) }.status)
    }

    @Test
    fun password_guessing_is_slowed_for_that_account_only() {
        val password = "web-panel-password"
        val data = registeredPlayer(password)
        val accountID = data.accountID ?: fail("account ID was not stored")
        fun attempt(name: String, guess: String = "wrong") = request("POST", "/api/auth/login", loginBody(name, guess)).status
        val limit = WebServerTuning.LOGIN_FAILURE_LIMIT

        repeat(limit - 1) { assertEquals(401, attempt(accountID)) }
        // a success forgets the failures before it
        sessionCookieFor(data, password)
        repeat(limit) { assertEquals(401, attempt(accountID)) }
        assertEquals(429, attempt(accountID, password))
        assertEquals(429, attempt(" ${accountID.uppercase()} "))

        // an unknown name from the same address has its own count, and is answered the same way
        val unknown = "no-such-account-${System.nanoTime()}"
        repeat(limit) { assertEquals(401, attempt(unknown)) }
        assertEquals(429, attempt(unknown))
    }

    @Test
    fun failed_logins_are_forgotten_after_the_window_and_the_count_of_callers_is_bounded() {
        val throttle = LoginThrottle()
        val window = WebServerTuning.LOGIN_FAILURE_WINDOW_MS
        repeat(WebServerTuning.LOGIN_FAILURE_LIMIT) { assertTrue(throttle.tryAcquire("a", 0)) }
        assertFalse(throttle.tryAcquire("a", window - 1))
        assertTrue(throttle.tryAcquire("a", window))

        repeat(WebServerTuning.LOGIN_FAILURE_LIMIT - 1) { assertTrue(throttle.tryAcquire("a", window)) }
        assertFalse(throttle.tryAcquire("a", window))
        repeat(WebServerTuning.LOGIN_TRACKED_LIMIT) { throttle.tryAcquire("other-$it", window) }
        assertTrue(throttle.tryAcquire("a", window), "the oldest entry was kept past the bound")
    }

    @Test
    fun a_password_change_ends_the_sessions_opened_with_the_old_one() {
        val data = registeredPlayer("web-panel-password")
        val cookie = sessionCookieFor(data, "web-panel-password")
        assertEquals(200, request("GET", "/api/auth/status", cookie = cookie).status)

        runBlocking {
            updateAccountCredentials(data.id, data.accountID, BCrypt.hashpw("another password", BCrypt.gensalt()))
        }

        assertEquals(401, request("GET", "/api/auth/status", cookie = cookie).status)
        assertEquals(401, request("GET", "/api/server/chat", cookie = cookie).status)
        // what a cookie from before the stamp decodes to
        val unstamped = UserSession(data.id.toString(), data.accountID!!, data.name, System.currentTimeMillis())
        assertNull(runBlocking { unstamped.account() })
    }

    @Test
    fun the_web_history_holds_only_what_game_chat_let_through() {
        val (player, data) = PluginTest.newPlayer()
        val controller = server.statisticsController
        val blacklist = rootPath.child("chat_blacklist.txt")
        val savedList = if (blacklist.exists()) blacklist.readString("UTF-8") else null
        val savedEnabled = ChatService.conf.blacklist.enabled
        val savedMute = isGlobalMute
        try {
            blacklist.writeString("forbiddenword")
            ChatService.conf.blacklist.enabled = true
            isGlobalMute = false

            controller.recordGameChat(player, "shown")
            controller.recordGameChat(player, "/a secret command")
            controller.recordGameChat(player, "a forbiddenword")
            isGlobalMute = true
            controller.recordGameChat(player, "during global mute")
            isGlobalMute = false
            data.chatMuted = true
            controller.recordGameChat(player, "while muted")

            assertEquals(listOf("shown"), controller.chatHistory.toList().map { it.message })
        } finally {
            isGlobalMute = savedMute
            data.chatMuted = false
            ChatService.conf.blacklist.enabled = savedEnabled
            savedList?.let { blacklist.writeString(it) }
        }
    }

    @Test
    fun a_web_message_keeps_its_characters_and_stays_one_line() {
        val data = registeredPlayer("web-panel-password")
        val cookie = sessionCookieFor(data, "web-panel-password")

        val posted = pumping { request("POST", "/api/server/chat", "it's a <b>/\r\n& more", cookie, "text/plain") }
        assertEquals(200, posted.status, posted.body)

        val history = request("GET", "/api/server/chat", cookie = cookie).body
        assertTrue(history.contains("it's a <b>/ & more"), history)
    }

    @Test
    fun re_uploading_a_map_name_you_do_not_own_is_refused() {
        val controller = MapController()
        // Both accounts play as "Foo": only the account ID may decide.
        val alices = MapUploader("alice-account", "Foo")

        assertTrue(controller.mayReplaceExisting("alice-account", fileExists = false, fileOwner = null, nameTaken = false, nameOwner = null))
        assertTrue(controller.mayReplaceExisting("alice-account", fileExists = true, fileOwner = alices, nameTaken = true, nameOwner = alices))
        assertFalse(
            controller.mayReplaceExisting("bob-account", fileExists = true, fileOwner = alices, nameTaken = true, nameOwner = alices),
            "another account could overwrite a map file it does not own"
        )
        assertFalse(
            controller.mayReplaceExisting("bob-account", fileExists = false, fileOwner = null, nameTaken = true, nameOwner = alices),
            "another account could take over the uploader record, and with it the delete guard"
        )
        assertFalse(
            controller.mayReplaceExisting("bob-account", fileExists = true, fileOwner = null, nameTaken = false, nameOwner = null),
            "a map with no uploader record could be claimed by re-uploading over it"
        )
        val legacy = MapUploader(null, "Foo")
        assertFalse(
            controller.mayReplaceExisting("alice-account", fileExists = false, fileOwner = null, nameTaken = true, nameOwner = legacy),
            "a record from before account IDs were kept stopped reserving its map name"
        )
        // A map shipped with the server or put on disk by an operator is loaded under its name with no record.
        // Delete looks maps up by name, so a second file under that name would let its uploader delete the first.
        assertFalse(
            controller.mayReplaceExisting("bob-account", fileExists = false, fileOwner = null, nameTaken = true, nameOwner = null),
            "a different file could take the name of a loaded map with no uploader record"
        )
        assertTrue(
            controller.mayReplaceExisting("bob-account", fileExists = false, fileOwner = null, nameTaken = false, nameOwner = alices),
            "a record whose map is no longer loaded kept reserving its name"
        )
    }
}
