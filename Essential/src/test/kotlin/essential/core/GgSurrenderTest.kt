package essential.core

import PluginTest.Companion.clientCommand
import PluginTest.Companion.err
import PluginTest.Companion.leavePlayer
import PluginTest.Companion.loadGame
import PluginTest.Companion.newPlayer
import PluginTest.Companion.setPermission
import arc.util.CommandHandler
import essential.common.database.data.PlayerData
import essential.common.isVoting
import essential.common.nextVoteAvailable
import essential.common.timeSource
import mindustry.Vars
import mindustry.game.Team
import mindustry.gen.Player
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** On PvP a bare /gg of a player without `gg` is `/vote gg`; for everybody else /gg is what it was. */
class GgSurrenderTest {
    companion object {
        private var done = false
    }

    private lateinit var vanilla: CommandHandler
    private var wasPvp = false

    @BeforeTest
    fun setup() {
        if (!done) {
            loadGame(true)
            done = true
        }
        beginRound()
        // /gg runs /vote on the engine's handler, which holds the plugin's commands on a server.
        vanilla = Vars.netServer.clientCommands
        Vars.netServer.clientCommands = clientCommand
        wasPvp = Vars.state.rules.pvp
        Vars.state.rules.pvp = true
        nextVoteAvailable = timeSource.markNow()
        isVoting = false
    }

    @AfterTest
    fun cleanup() {
        Vars.netServer.clientCommands = vanilla
        Vars.state.rules.pvp = wasPvp
        nextVoteAvailable = timeSource.markNow()
        isVoting = false
    }

    private fun team(size: Int, group: String = "user", body: (List<Pair<Player, PlayerData>>) -> Unit) {
        val members = (1..size).map { newPlayer() }
        val before = members.map { it.first.team() }
        try {
            members.forEach { setPermission(it.first, group, false); it.first.team(Team.crux) }
            body(members)
        } finally {
            members.forEachIndexed { i, it -> it.first.team(before[i]); leavePlayer(it.first) }
        }
    }

    private fun answer(who: Pair<Player, PlayerData>, line: String): String {
        who.second.lastReceivedMessage = ""
        clientCommand.handleMessage(line, who.first)
        return who.second.lastReceivedMessage
    }

    @Test
    fun aBareGgOnPvpStartsTheSurrenderVote() = team(4) { members ->
        val first = answer(members[0], "/gg")
        assertTrue(isVoting)
        assertNotEquals(err("command.permission.false"), first)
        // The same cooldown as /vote gg: the vote it started holds the next one back.
        isVoting = false
        assertEquals(err("command.vote.coolTime"), answer(members[1], "/gg"))
        assertEquals(err("command.vote.coolTime"), answer(members[1], "/vote gg"))
    }

    @Test
    fun ggRefusesWhomVoteGgRefuses() = team(1) { members ->
        val alone = members[0]
        assertEquals(err("command.vote.enough"), answer(alone, "/vote gg"))
        assertEquals(err("command.vote.enough"), answer(alone, "/gg"))
        // A spectator.
        alone.first.team(Team.derelict)
        assertEquals(err("command.vote.ineligible"), answer(alone, "/vote gg"))
        assertEquals(err("command.vote.ineligible"), answer(alone, "/gg"))
        assertFalse(isVoting)
    }

    @Test
    fun outsidePvpOrWithATeamNamedThePermissionIsStillNeeded() = team(4) { members ->
        assertEquals(err("command.permission.false"), answer(members[0], "/gg crux"))
        Vars.state.rules.pvp = false
        assertEquals(err("command.permission.false"), answer(members[0], "/gg"))
        assertFalse(isVoting)
    }

    @Test
    fun withTheVoteCommandSwitchedOffGgStaysRefused() = team(4) { members ->
        Vars.netServer.clientCommands = CommandHandler("/")
        assertEquals(err("command.permission.false"), answer(members[0], "/gg"))
        assertFalse(isVoting)
    }

    @Test
    fun whoHoldsGgKeepsTheAdminCommand() = team(4, "admin") { members ->
        assertNotEquals(err("command.permission.false"), answer(members[0], "/gg"))
        assertFalse(isVoting, "the confirm menu, not a vote")
    }

    @Test
    fun capitalsReachTheCommandAndBadArgumentsStillGetUsage() = team(4) { members ->
        val handler = Vars.netServer.invalidHandler
        val filters = Vars.netServer.admins.chatFilters.size
        try {
            KeyboardLayout.install(clientCommand)
            val player = members[0].first
            Vars.netServer.invalidHandler.handle(player, clientCommand.handleMessage("/Skip", player))
                .let { assertNotNull(it, "a missing argument is answered") }
            Vars.netServer.invalidHandler.handle(player, clientCommand.handleMessage("/GG", player))
            assertTrue(isVoting)
        } finally {
            Vars.netServer.invalidHandler = handler
            while (Vars.netServer.admins.chatFilters.size > filters) Vars.netServer.admins.chatFilters.pop()
        }
    }
}
