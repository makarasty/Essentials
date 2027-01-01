package essential.core

import PluginTest.Companion.clientCommand
import PluginTest.Companion.err
import PluginTest.Companion.leavePlayer
import PluginTest.Companion.loadGame
import PluginTest.Companion.newPlayer
import PluginTest.Companion.pumpApp
import PluginTest.Companion.setPermission
import PluginTest.Companion.waitUntil
import arc.Events
import arc.func.Cons
import arc.util.CommandHandler
import essential.common.bundle.Bundle
import essential.common.command.CommandRegistry
import essential.common.database.data.PlayerData
import essential.common.isSurrenderVoting
import essential.common.isVoting
import essential.common.nextVoteAvailable
import essential.common.playerSurrenderCooldown
import essential.common.teamSurrenderCooldown
import essential.common.timeSource
import essential.core.ui.UiHarness
import mindustry.Vars
import mindustry.content.Blocks
import mindustry.core.Logic
import mindustry.game.EventType.GameOverEvent
import mindustry.game.EventType.WorldLoadEvent
import mindustry.game.Team
import mindustry.gen.Call
import mindustry.gen.FollowUpMenuCallPacket
import mindustry.gen.Groups
import mindustry.gen.Player
import mindustry.ui.Menus
import mindustry.world.Tile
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
    private var filters = 0
    private val placed = mutableListOf<Tile>()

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
        teamSurrenderCooldown.clear()
        playerSurrenderCooldown.clear()
        isVoting = false
        filters = Vars.netServer.admins.chatFilters.size
        // Teams no test map has, so a surrender takes down nothing another test relies on.
        if (Vars.state.teams.cores(Team.sharded).isEmpty) core(Team.sharded, 12, 12)
        core(Team.green, Vars.world.width() - 12, Vars.world.height() - 12)
    }

    @AfterTest
    fun cleanup() {
        Vars.netServer.clientCommands = vanilla
        Vars.state.rules.pvp = wasPvp
        BlockIpHook.replacement = null
        UiHarness.netServer(false)
        Vars.netServer.clientCommands = vanilla
        nextVoteAvailable = timeSource.markNow()
        isVoting = false
        // A vote left running ends at its next tick; one that outlived the test would end the next test's vote.
        waitUntil(5000) { Vars.netServer.admins.chatFilters.size <= filters }
        placed.forEach { Call.setTile(it, Blocks.air, Team.derelict, 0) }
        placed.clear()
    }

    private fun core(team: Team, x: Int, y: Int) {
        val tile = Vars.world.tile(x, y)
        Call.setTile(tile, Blocks.coreShard, team, 0)
        placed.add(tile)
    }

    private fun standing(team: Team) = !Vars.state.teams.cores(team).isEmpty

    private fun gaveUp(within: Long = 5000) = waitUntil(within) { !standing(Team.green) }

    /** Who the engine's own end-of-round check names the winner, or null while the round goes on. */
    private fun engineWinner(): Team? {
        var winner: Team? = null
        val listener = Cons<GameOverEvent> { winner = it.winner }
        val attack = Vars.state.rules.attackMode
        Events.on(GameOverEvent::class.java, listener)
        try {
            Vars.state.rules.attackMode = true // as the PvP game mode sets it
            Vars.state.gameOver = false
            Logic::class.java.getDeclaredMethod("checkGameState").apply { isAccessible = true }.invoke(Vars.logic)
        } finally {
            Events.remove(GameOverEvent::class.java, listener)
            Vars.state.rules.attackMode = attack
            Vars.state.gameOver = false
            beginRound()
        }
        return winner
    }

    private fun yes(who: Pair<Player, PlayerData>) {
        Vars.netServer.admins.filterMessage(who.first, "y")
    }

    /** Runs [block] and returns the id of the confirm menu it opens. */
    private fun asked(block: () -> Unit): Int {
        val before = OwnedMenus.allocationCount
        block()
        assertTrue(waitUntil(5000) { OwnedMenus.allocationCount > before }, "a confirm menu should open")
        return OwnedMenus.idsAllocatedAfter(before).single()
    }

    private fun choose(who: Pair<Player, PlayerData>, menu: Int, option: Int) {
        Menus.menuChoose(who.first, menu, option)
        pumpApp()
    }

    /** BlockIP's vote rule refuses these, as it does a newcomer or a bot that has not played long enough. */
    private fun untrusted(who: List<Pair<Player, PlayerData>>) {
        val refused = who.map { it.second.uuid }.toSet()
        BlockIpHook.replacement = { uuid, _, _ -> if (uuid in refused) "5 of 10 active min" else null }
    }

    private fun team(size: Int, group: String = "user", body: (List<Pair<Player, PlayerData>>) -> Unit) {
        val members = (1..size).map { newPlayer() }
        val before = members.map { it.first.team() }
        try {
            members.forEach { setPermission(it.first, group, false); it.first.team(Team.green) }
            body(members)
        } finally {
            members.forEachIndexed { i, it ->
                if (Groups.player.contains { p -> p === it.first }) {
                    it.first.team(before[i])
                    leavePlayer(it.first)
                }
            }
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
        // A spectator.
        alone.first.team(Team.derelict)
        assertEquals(err("command.vote.ineligible"), answer(alone, "/vote gg"))
        assertEquals(err("command.vote.ineligible"), answer(alone, "/gg"))
        assertFalse(isVoting)
    }

    @Test
    fun aPlayerAloneInTheTeamGivesUpAfterOneConfirmAndTheOtherTeamWins() = team(1) { members ->
        val alone = members[0]
        val first = asked { clientCommand.handleMessage("/gg", alone.first) }
        assertFalse(isVoting)
        choose(alone, first, 1)
        assertFalse(gaveUp(2500), "Cancel gives up nothing")
        assertTrue(nextVoteAvailable.hasPassedNow(), "and starts no cooldown")

        val second = asked { clientCommand.handleMessage("/vote gg", alone.first) }
        choose(alone, second, 0)
        assertTrue(gaveUp(), "Yes gives up at once")
        assertEquals(Team.sharded, engineWinner())
        assertTrue(waitUntil(3000) { !isVoting })

        core(Team.green, Vars.world.width() - 12, Vars.world.height() - 12)
        assertEquals(err("command.vote.coolTime"), answer(alone, "/gg"))
    }

    @Test
    fun withAThirdTeamOnlyTheOneThatGaveUpLoses() = team(1) { members ->
        core(Team.blue, Vars.world.width() - 12, 12)
        choose(members[0], asked { clientCommand.handleMessage("/gg", members[0].first) }, 0)
        assertTrue(gaveUp())
        assertTrue(standing(Team.sharded) && standing(Team.blue))
        assertEquals(null, engineWinner(), "the round goes on")
    }

    @Test
    fun aMenuLeftOpenIntoTheNextRoundGivesUpNothing() = team(1) { members ->
        val menu = asked { clientCommand.handleMessage("/gg", members[0].first) }
        Vars.state.rules = Vars.state.rules.copy()
        choose(members[0], menu, 0)
        assertFalse(isVoting)
        assertFalse(gaveUp(2500))
    }

    @Test
    fun twoVotersMustBothAgree() = team(2) { members ->
        clientCommand.handleMessage("/gg", members[0].first)
        assertTrue(isVoting)
        assertFalse(gaveUp(2500))
        yes(members[1])
        assertTrue(gaveUp())
        assertEquals(Team.sharded, engineWinner())
    }

    @Test
    fun threeVotersMustAllAgree() = team(3) { members ->
        clientCommand.handleMessage("/gg", members[0].first)
        yes(members[1])
        assertFalse(gaveUp(2500), "two of three are not enough")
        yes(members[2])
        assertTrue(gaveUp())
    }

    @Test
    fun fourVotersNeedTwoAsBefore() = team(4) { members ->
        clientCommand.handleMessage("/gg", members[0].first)
        assertFalse(gaveUp(2500))
        yes(members[1])
        assertTrue(gaveUp())
    }

    @Test
    fun whenTheThirdOfThreeLeavesTheTwoWhoAgreedCarryIt() = team(3) { members ->
        clientCommand.handleMessage("/gg", members[0].first)
        yes(members[1])
        assertFalse(gaveUp(1500))
        leavePlayer(members[2].first)
        assertTrue(gaveUp())
    }

    @Test
    fun aStarterLeftAloneByADisconnectIsAskedBeforeGivingUp() = team(2) { members ->
        clientCommand.handleMessage("/gg", members[0].first)
        val menu = asked { leavePlayer(members[1].first) }
        assertFalse(gaveUp(2500), "the other leaving is no answer")
        choose(members[0], menu, 0)
        assertTrue(gaveUp())
    }

    @Test
    fun anAfkTeammateDoesNotCount() = team(2) { members ->
        members[1].second.afk = true
        members[1].second.lastInput = null
        val menu = asked { clientCommand.handleMessage("/gg", members[0].first) }
        choose(members[0], menu, 0)
        assertTrue(gaveUp())
    }

    @Test
    fun newcomersWhoPlayAreAskedBeforeARegularGivesUp() = team(4) { members ->
        untrusted(members.drop(1))
        clientCommand.handleMessage("/gg", members[0].first)
        assertTrue(isVoting, "not alone: three more play in the team")
        assertFalse(gaveUp(2500))
        yes(members[1])
        assertTrue(gaveUp())
    }

    @Test
    fun newcomersCannotGiveAwayARegularsGame() = team(4) { members ->
        untrusted(members.drop(1))
        clientCommand.handleMessage("/gg", members[1].first)
        assertTrue(isVoting, "a newcomer may start")
        yes(members[2])
        assertFalse(gaveUp(2500), "two of four, but the regular did not agree")
        yes(members[0])
        assertTrue(gaveUp())
    }

    @Test
    fun botsCannotOutvoteTheRealPlayers() = team(6) { members ->
        untrusted(members.drop(3))
        clientCommand.handleMessage("/gg", members[3].first)
        yes(members[4])
        yes(members[5])
        assertFalse(gaveUp(2500), "three bots are half the team")
        yes(members[0])
        yes(members[1])
        assertFalse(gaveUp(2500), "two of the three real players")
        yes(members[2])
        assertTrue(gaveUp())
    }

    @Test
    fun theRealPlayersNeedNoBotToGiveUp() = team(6) { members ->
        untrusted(members.drop(3))
        clientCommand.handleMessage("/gg", members[0].first)
        yes(members[1])
        yes(members[2])
        assertTrue(gaveUp())
    }

    @Test
    fun aLoneNewcomerGivesUp() = team(1) { members ->
        untrusted(members)
        choose(members[0], asked { clientCommand.handleMessage("/gg", members[0].first) }, 0)
        assertTrue(gaveUp())
    }

    @Test
    fun aTeamOfNewcomersGivesUpItsOwnGame() = team(3) { members ->
        untrusted(members)
        clientCommand.handleMessage("/gg", members[0].first)
        yes(members[1])
        assertFalse(gaveUp(2500))
        yes(members[2])
        assertTrue(gaveUp())
    }

    @Test
    fun anotherPluginsGateOnVoteDoesNotStopGg() = team(4) { members ->
        var refused = false
        val guarded = CommandHandler("/")
        guarded.register(CommandRegistry.registered("vote"), "[args...]", "") { _ -> refused = true }
        Vars.netServer.clientCommands = guarded
        clientCommand.handleMessage("/gg", members[0].first)
        assertFalse(refused)
        assertTrue(isVoting)
    }

    @Test
    fun theMenuGoesToTheOneLeftInTheTeamNotToAStarterWhoLeftIt() = team(2) { (ann, bob) ->
        clientCommand.handleMessage("/gg", ann.first)
        val menu = asked {
            ann.first.team(Team.derelict)
            yes(bob)
        }
        choose(ann, menu, 0)
        assertFalse(gaveUp(2500), "a spectator's Yes gives up nobody's game")
        choose(bob, menu, 0)
        assertTrue(gaveUp())
    }

    @Test
    fun aYesPressedWhenNoLongerAloneGivesUpNothing() = team(2) { (ann, bob) ->
        clientCommand.handleMessage("/gg", ann.first)
        val menu = asked { ann.first.team(Team.derelict) }
        ann.first.team(Team.green)
        choose(bob, menu, 0)
        ann.first.team(Team.derelict)
        assertFalse(gaveUp(2500))
    }

    private fun kickOf(target: Pair<Player, PlayerData>) = "/vote kick #${target.second.entityId} grief"

    @Test
    fun aSurrenderHoldsBackNoKickOfWhoCalledIt() = team(5) { members ->
        val (griefer, kicker) = members
        clientCommand.handleMessage("/gg", griefer.first)
        clientCommand.handleMessage(kickOf(griefer), kicker.first)
        yes(members[2])
        yes(members[3])
        assertTrue(waitUntil(5000) { griefer.second.isBanned }, "the kick vote runs and passes")
        assertTrue(standing(Team.green), "the surrender it replaced is gone")
        assertEquals(err("command.vote.coolTime"), answer(griefer, "/gg"), "its caller waits")
        assertNotEquals(err("command.vote.coolTime"), answer(members[2], "/gg"), "the team does not")
    }

    @Test
    fun aKickOnAnotherTeamReplacesASurrenderAndSaysSo() = team(6) { members ->
        val (ann, bob) = members
        val blue = members.drop(2)
        blue.forEach { it.first.team(Team.blue) }
        clientCommand.handleMessage("/gg", ann.first)
        clientCommand.handleMessage(kickOf(blue[1]), blue[0].first)
        assertEquals(Bundle()["command.vote.gg.replaced"], bob.second.lastReceivedMessage)
        assertFalse(gaveUp(2500))
        assertNotEquals(err("command.vote.coolTime"), answer(ann, "/gg"), "the kick was not about its caller")
    }

    @Test
    fun aKickOfATeammateLeavesWhoCalledTheSurrenderFree() = team(4) { members ->
        val (ann, bob, carl) = members
        clientCommand.handleMessage("/gg", ann.first)
        clientCommand.handleMessage(kickOf(carl), bob.first)
        assertTrue(isVoting && !isSurrenderVoting, "the kick vote took the surrender's place")
        assertNotEquals(err("command.vote.coolTime"), answer(ann, "/gg"))
    }

    @Test
    fun aFailedSurrenderCoolsDownItsCallerAndItsTeamOnly() = team(4) { members ->
        val (ann, bob, carl, dan) = members
        carl.first.team(Team.blue)
        dan.first.team(Team.blue)
        setPermission(bob.first, "admin", false) // holds vote.pass, so their "no" ends the vote
        clientCommand.handleMessage("/gg", ann.first)
        Vars.netServer.admins.filterMessage(bob.first, "n")
        assertTrue(waitUntil(5000) { !isVoting })
        assertEquals(err("command.vote.coolTime"), answer(bob, "/vote gg"), "the team waits")
        assertNotEquals(err("command.vote.coolTime"), answer(carl, "/gg"), "another team does not")
        ann.first.team(Team.malis)
        assertEquals(err("command.vote.coolTime"), answer(ann, "/gg"), "the caller waits in any team")
    }

    @Test
    fun aNewMapClearsTheSurrenderCooldowns() = team(1) { (alone) ->
        choose(alone, asked { clientCommand.handleMessage("/gg", alone.first) }, 0)
        assertTrue(gaveUp())
        assertTrue(waitUntil(3000) { !isVoting })
        Events.fire(WorldLoadEvent())
        beginRound()
        alone.first.team(Team.green)
        core(Team.green, Vars.world.width() - 12, Vars.world.height() - 12)
        asked { clientCommand.handleMessage("/gg", alone.first) }
    }

    @Test
    fun whoJoinsTheTeamLaterIsAskedAndCounted() = team(2) { (ann, bob) ->
        val carl = UiHarness.joined("user")
        Vars.netServer.clientCommands = clientCommand
        try {
            carl.player.team(Team.blue)
            clientCommand.handleMessage("/gg", ann.first)
            carl.player.team(Team.green)
            yes(bob)
            assertFalse(gaveUp(2500), "the third counts now")
            val menu = carl.packets.filterIsInstance<FollowUpMenuCallPacket>().single()
            Menus.menuChoose(carl.player, menu.menuId, 0)
            // Only the menu needed a running server: the buildings a surrender takes down have nobody to go to.
            UiHarness.netServer(false)
            Vars.netServer.clientCommands = clientCommand
            assertTrue(gaveUp())
        } finally {
            leavePlayer(carl.player)
        }
    }

    @Test
    fun thoseWhoJoinedLaterCannotCarryItWithoutThoseWhoWereThere() = team(5) { members ->
        val late = members.drop(2)
        late.forEach { it.first.team(Team.blue) }
        clientCommand.handleMessage("/gg", members[0].first)
        late.forEach { it.first.team(Team.green) }
        late.forEach { yes(it) }
        assertFalse(gaveUp(2500), "one of the two who were there has not agreed")
        yes(members[1])
        assertTrue(gaveUp())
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
    fun whoHoldsGgCallsTheSurrenderVoteTooAndStillEndsAGameByNamingATeam() = team(4, "admin") { members ->
        asked { clientCommand.handleMessage("/gg green", members[1].first) }
        assertFalse(isVoting)
        clientCommand.handleMessage("/gg", members[0].first)
        assertTrue(isVoting && isSurrenderVoting, "a bare /gg is the team's vote")
    }

    @Test
    fun anAdminAloneGivesUpOnlyTheirOwnTeam() = team(1, "admin") { (alone) ->
        choose(alone, asked { clientCommand.handleMessage("/gg", alone.first) }, 0)
        assertTrue(gaveUp())
        assertEquals(Team.sharded, engineWinner())
    }

    @Test
    fun withVotingOffAnAdminIsToldSoAndNoGameEnds() = team(2, "admin") { members ->
        Vars.netServer.clientCommands = CommandHandler("/")
        assertEquals(err("command.vote.unavailable"), answer(members[0], "/gg"))
        assertFalse(isVoting)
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
