package essential.core.service.chat

import PluginTest.Companion.leavePlayer
import PluginTest.Companion.loadGame
import PluginTest.Companion.newPlayer
import PluginTest.Companion.pumpApp
import com.sun.net.httpserver.HttpServer
import essential.common.database.data.PlayerData
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonArray
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import mindustry.Vars.netServer
import mindustry.game.EventType
import mindustry.gen.Player
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Who gets which line, and what leaves the server for it: players of several languages on a loaded server,
 * with both keyless services played by a local one that records every request.
 */
class ChatTranslatorReadersTest {
    private class Sent(val service: String, val language: String, val texts: List<String>)

    private val sent = ConcurrentLinkedQueue<Sent>()
    private val dead = mutableSetOf<String>()
    private var slowMs = 0L
    /** Answers by language: how long Google asks to be left alone, or -1 for a plain failure. */
    private val refused = mutableMapOf<String, Int>()
    private lateinit var fake: HttpServer
    private val joined = mutableListOf<Player>()
    private val conf get() = ChatService.conf.translate

    @BeforeTest
    fun setup() {
        loadGame(true)
        fake = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        fake.createContext("/") { ex ->
            val service = if (ex.requestURI.path == "/translate_a/t") "google" else "microsoft"
            val query = ex.requestURI.query.split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
            val to = query["tl"] ?: query.getValue("to")
            val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            val texts = if (service == "google") body.split('&').map { URLDecoder.decode(it.removePrefix("q="), Charsets.UTF_8) }
            else Json.parseToJsonElement(body).jsonArray.map { it.jsonPrimitive.content }
            sent += Sent(service, to, texts)
            Thread.sleep(slowMs)
            val answer = buildJsonArray {
                for (text in texts) {
                    val source = if (text.any { it in 'а'..'я' }) "uk" else if (text.any { it in '一'..'鿿' }) "zh-CN" else "en"
                    if (service == "google") addJsonArray { add("<$to> $text"); add(source) }
                    else addJsonObject {
                        putJsonObject("detectedLanguage") { put("language", source) }
                        putJsonArray("translations") { addJsonObject { put("text", "<$to> $text") } }
                    }
                }
            }.toString().toByteArray()
            val wait = refused[to].takeIf { service == "google" }
            if (wait != null && wait > 0) ex.responseHeaders.add("Retry-After", "$wait")
            if (wait == -1) ex.sendResponseHeaders(500, -1)
            else if (wait != null || service in dead) ex.sendResponseHeaders(429, -1)
            else {
                ex.sendResponseHeaders(200, answer.size.toLong())
                ex.responseBody.write(answer)
            }
            ex.close()
        }
        fake.executor = java.util.concurrent.Executors.newCachedThreadPool()
        fake.start()
        ChatTranslator.googleBase = "http://127.0.0.1:${fake.address.port}"
        ChatTranslator.microsoftBase = ChatTranslator.googleBase
        ChatTranslator.coolUntil.clear()
        ChatService.conf = ChatService.conf.copy(
            translate = TranslateConfig(enabled = true, google = true, microsoft = true, batchMillis = 50, format = "{player}> {text}"),
        )
    }

    @AfterTest
    fun cleanup() {
        ChatService.conf = ChatService.conf.copy(translate = TranslateConfig())
        ChatTranslator.googleBase = "https://clients5.google.com"
        ChatTranslator.microsoftBase = "https://edge.microsoft.com"
        ChatTranslator.coolUntil.clear()
        publicSender = null
        joined.forEach(::leavePlayer)
        fake.stop(0)
        (fake.executor as java.util.concurrent.ExecutorService).shutdownNow()
    }

    private fun join(locale: String): Pair<Player, PlayerData> = newPlayer().also { (player, data) ->
        joined += player
        player.locale = locale
        data.lastReceivedMessage = ""
    }

    /** The engine's order for a chat line: the event with the raw text, then, unless it is a command, the formatter. */
    private fun say(player: Player, text: String) {
        arc.Events.fire(EventType.PlayerChatEvent(player, text))
        if (!text.startsWith("/")) netServer.chatFormatter.format(player, text)
    }

    /** Runs the game loop until [done], or long enough for anything still on its way to arrive. */
    private fun settle(done: () -> Boolean = { false }) {
        val end = System.currentTimeMillis() + 1_500
        while (!done() && System.currentTimeMillis() < end) {
            pumpApp()
            Thread.sleep(10)
        }
    }

    @Test
    fun everyReaderGetsTheirLanguageForOneRequestEach() {
        val (sender, own) = join("en")
        val ukrainians = List(3) { join("uk_UA").second }
        val german = join("de").second
        val chinese = join("zh_CN").second
        val english = join("en_US").second
        val off = join("uk_UA").second.also { it.status[ChatTranslator.OFF_KEY] = "1" }

        say(sender, "[red]where[] is the \uF8D0 core, @Nazar123?")
        settle { chinese.lastReceivedMessage.isNotEmpty() && german.lastReceivedMessage.isNotEmpty() && ukrainians.all { it.lastReceivedMessage.isNotEmpty() } }
        settle()

        val name = sender.plainName()
        ukrainians.forEach { assertEquals("$name> <uk> where is the core, @Nazar123?", it.lastReceivedMessage) }
        assertEquals("$name> <de> where is the core, @Nazar123?", german.lastReceivedMessage)
        assertEquals("$name> <zh-CN> where is the core, @Nazar123?", chinese.lastReceivedMessage)
        listOf(own, english, off).forEach { assertEquals("", it.lastReceivedMessage, "already reads English, or turned it off") }
        assertEquals(listOf("de", "uk", "zh-CN"), sent.map { it.language }.sorted(), "one request per language, however many read it")
        assertFalse(sent.any { s -> s.texts.any { name in it } }, "the sender's name stays on the server")

        say(sender, "where is the core, @Nazar123?")
        settle()
        assertEquals(3, sent.size, "the same phrase again is remembered")
    }

    @Test
    fun aSlowServiceIsWaitedForOnceNotPerLanguage() {
        val (sender, _) = join("en")
        val readers = listOf("uk_UA", "de", "zh_CN", "es", "tr").map { join(it).second }
        ChatService.conf.translate.maxLanguages = 5
        slowMs = 400
        val started = System.currentTimeMillis()
        say(sender, "the service is slow today")
        while (readers.any { it.lastReceivedMessage.isEmpty() } && System.currentTimeMillis() - started < 5_000) settle { readers.all { it.lastReceivedMessage.isNotEmpty() } }
        val took = System.currentTimeMillis() - started
        assertTrue(took < 1_600, "five languages took $took ms: two rounds of 400 ms, not five")
        assertEquals(5, sent.size)
    }

    @Test
    fun aDeadServiceHandsOverAndIsLeftAlone() {
        val (sender, _) = join("en")
        val reader = join("uk_UA").second
        dead += "google"
        say(sender, "first line with google down")
        settle { reader.lastReceivedMessage.isNotEmpty() }
        assertEquals("${sender.plainName()}> <uk> first line with google down", reader.lastReceivedMessage)
        say(sender, "second line with google down")
        settle { "second" in reader.lastReceivedMessage }
        assertEquals(listOf("google", "microsoft", "microsoft"), sent.map { it.service }, "google is not asked again while it cools down")

        dead += "microsoft"
        reader.lastReceivedMessage = ""
        say(sender, "third line with everything down")
        settle()
        say(sender, "fourth line with everything down")
        settle()
        assertEquals("", reader.lastReceivedMessage)
        assertEquals(4, sent.size, "one failed try, then nothing until the cooldown ends")
    }

    @Test
    fun aLanguageTheServiceDoesNotKnowCostsTheOthersNothing() {
        val (sender, _) = join("en")
        repeat(2) { join("eo") }
        val reader = join("uk_UA").second
        ChatService.conf.translate.google = false // Microsoft alone, and it has no Esperanto
        say(sender, "most readers here read Esperanto")
        settle { reader.lastReceivedMessage.isNotEmpty() }
        assertTrue("<uk> most readers" in reader.lastReceivedMessage)
        assertEquals(listOf("uk"), sent.map { it.language })
    }

    @Test
    fun theLongestWaitAServiceAsksForIsKept() {
        val (sender, _) = join("en")
        repeat(2) { join("uk_UA") }
        join("de")
        join("zh_CN")
        refused += mapOf("de" to -1, "zh-CN" to 3600)
        say(sender, "one language fails, another is told to wait")
        settle { ChatTranslator.coolUntil.containsKey("google") }
        val left = ChatTranslator.coolUntil.getValue("google") - System.currentTimeMillis()
        assertTrue(left > 3_500_000, "google said an hour, left alone for ${left / 1000} s")
    }

    @Test
    fun commandsAndTeamChatNeverLeaveTheServer() {
        val (sender, _) = join("en")
        join("uk_UA")
        say(sender, "/t attack from the left")
        netServer.chatFormatter.format(sender, "attack from the left") // what /t calls for each teammate
        say(sender, "/a someone is griefing")
        netServer.chatFormatter.format(sender, "someone is griefing")
        say(sender, "/login name password")
        settle()
        assertTrue(sent.isEmpty(), "sent: ${sent.map { it.texts }}")
    }

    @Test
    fun aFloodCostsNoMoreThanItsSendersShare() {
        val (sender, _) = join("en")
        join("uk_UA")
        repeat(60) { say(sender, "flood line number $it") }
        settle()
        assertTrue(sent.sumOf { it.texts.size } in 1..ChatTuning.TRANSLATE_SENDER_BURST + 1, "sent ${sent.sumOf { it.texts.size }}")
    }

    @Test
    fun whatAPlayerWritesDecidesOnlyWhenItIsTheirOwnScript() {
        val (guest, _) = join("en")
        val (abroad, abroadData) = join("en")
        val (local, localData) = join("uk_UA")

        say(abroad, "всім привіт")
        say(local, "hello friends")
        settle()
        abroadData.lastReceivedMessage = ""
        localData.lastReceivedMessage = ""

        say(local, "хто зламав реактор")
        settle()
        assertEquals("", abroadData.lastReceivedMessage, "a Ukrainian with an English client reads Ukrainian as it is")

        say(guest, "please build more turrets")
        settle { localData.lastReceivedMessage.isNotEmpty() }
        assertTrue("<uk> please build more turrets" in localData.lastReceivedMessage, "one hello is no sign of knowing English")
    }
}
