import PluginTest.Companion.clientCommand
import PluginTest.Companion.createPlayer
import PluginTest.Companion.err
import PluginTest.Companion.leavePlayer
import PluginTest.Companion.loadGame
import PluginTest.Companion.observeMessages
import essential.common.bundle.Bundle
import essential.common.util.findPlayerData
import essential.core.ui.Sent
import essential.core.ui.UiHarness
import mindustry.gen.MenuBuilderCallPacket
import mindustry.gen.Player
import mindustry.gen.SendMessageCallPacket2
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A bare /hub is /lobby for everybody; with arguments it stays the admin command. */
class HubCommandTest {
    companion object {
        private var done = false
    }

    private val moved = ArrayList<Player>()

    @BeforeTest
    fun setup() {
        if (!done) {
            loadGame(true)
            done = true
        }
    }

    @AfterTest
    fun restore() {
        clientCommand.removeCommand("lobby")
        UiHarness.netServer(false)
    }

    private fun lobby() = clientCommand.register<Player>("lobby", "To the hub.") { _, player -> moved.add(player) }

    private fun with(group: String, body: (Sent) -> Unit) {
        val sent = UiHarness.joined(group)
        try {
            sent.packets.clear()
            sent.data.lastReceivedMessage = ""
            body(sent)
        } finally {
            leavePlayer(sent.player)
        }
    }

    private fun Sent.chat() = packets.filterIsInstance<SendMessageCallPacket2>().map { it.message }

    @Test
    fun aBareHubIsLobbyWithAndWithoutThePermission() {
        lobby()
        for (group in listOf("visitor", "user", "owner")) with(group) { sent ->
            moved.clear()
            clientCommand.handleMessage("/hub", sent.player)
            assertEquals(listOf(sent.player), moved.toList(), group)
            assertEquals("", sent.data.lastReceivedMessage, group)
            assertTrue(sent.chat().isEmpty(), group)
        }
    }

    @Test
    fun aBareHubIsLobbyForAPlayerWhoseDataIsNotLoaded() {
        lobby()
        val player = createPlayer()
        try {
            assertNull(findPlayerData(player.uuid()))
            clientCommand.handleMessage("/hub", player)
            assertEquals(listOf(player), moved.toList())
        } finally {
            leavePlayer(player)
        }
    }

    @Test
    fun aBareHubWithoutALobbyGetsTheUsageLine() {
        for (group in listOf("user", "owner")) with(group) { sent ->
            clientCommand.handleMessage("/hub", sent.player)
            val line = "[scarlet]Too few arguments. Usage:[lightgray] hub[gray] <parameter> [ip] [parameters...]"
            assertEquals(listOf<String?>(line), sent.chat(), group)
        }
    }

    @Test
    fun argumentsWithoutThePermissionAreRefused() {
        lobby()
        with("user") { sent ->
            for (line in listOf("/hub reset", "/hub set", "/hub zone 127.0.0.1")) {
                sent.data.lastReceivedMessage = ""
                clientCommand.handleMessage(line, sent.player)
                assertEquals(err("command.permission.false"), sent.data.lastReceivedMessage, line)
            }
            assertTrue(moved.isEmpty())
        }
    }

    @Test
    fun argumentsWithThePermissionWorkAsBefore() {
        lobby()
        with("owner") { sent ->
            val expected = Bundle()["command.hub.zone.first"]
            clientCommand.handleMessage("/hub zone 127.0.0.1", sent.player)
            assertContains(observeMessages(sent.data, 5000) { it == expected }, expected)
            assertEquals("127.0.0.1", sent.data.status["hub_ip"])
            assertTrue(moved.isEmpty())
        }
    }

    @Test
    fun helpListsHubForAPlayerOnlyWhereThereIsALobby() = with("user") { sent ->
        fun help(): String {
            clientCommand.handleMessage("/help", sent.player)
            return sent.last<MenuBuilderCallPacket>().builder.toString()
        }
        assertFalse("run:hub\"" in help())
        lobby()
        val shown = help()
        assertContains(shown, "run:hub\"")
        assertContains(shown, sent.data.bundle["command.description.hub.lobby"])
        assertFalse("[[parameter]" in shown.substringAfter("/hub[]").substringBefore("run:hub\""))
    }
}
