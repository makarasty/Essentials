package essential.core

import PluginTest.Companion.leavePlayer
import PluginTest.Companion.loadGame
import PluginTest.Companion.newPlayer
import PluginTest.Companion.pumpApp
import PluginTest.Companion.waitUntil
import arc.Events
import essential.common.database.data.PlayerData
import essential.common.database.data.getContributionCount
import essential.common.isVoting
import essential.common.mapStartTime
import essential.common.offlinePlayers
import essential.common.permission.Permission
import essential.common.rootPath
import essential.common.timeSource
import essential.core.service.vote.VoteSystem
import kotlinx.coroutines.runBlocking
import mindustry.Vars
import mindustry.game.EventType.GameOverEvent
import mindustry.game.EventType.WorldLoadEvent
import mindustry.game.Team
import mindustry.gen.Player
import mindustry.maps.Map
import mindustry.maps.Maps
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** A round is settled once: whatever fires a game over again before the next world load counts and pays nothing. */
class RoundEndTest {
    private val joined = mutableListOf<Player>()
    private lateinit var originalConf: CoreConfig
    private var pvp = false
    private var attackMode = false
    private var infiniteResources = false

    @BeforeTest
    fun setup() {
        loadGame(true)
        originalConf = Main.conf
        pvp = Vars.state.rules.pvp
        attackMode = Vars.state.rules.attackMode
        infiniteResources = Vars.state.rules.infiniteResources
        newRound()
    }

    @AfterTest
    fun cleanup() {
        isVoting = false
        Vars.maps.setNextMapOverride(null)
        joined.forEach(::leavePlayer)
        Main.conf = originalConf
        Vars.state.rules.pvp = pvp
        Vars.state.rules.attackMode = attackMode
        Vars.state.rules.infiniteResources = infiniteResources
        newRound()
        pumpApp()
    }

    /** A world just loaded, and a match long enough for its end to pay. */
    private fun newRound() {
        Events.fire(WorldLoadEvent())
        mapStartTime = timeSource.markNow().minus(6.minutes)
    }

    private fun join(team: Team = Team.sharded): PlayerData {
        val (player, data) = newPlayer()
        joined.add(player)
        player.team(team)
        data.currentPlayTime = 600
        return data
    }

    private fun nextMapOverride(): Any? =
        Maps::class.java.getDeclaredField("nextMapOverride").apply { isAccessible = true }.get(Vars.maps)

    private fun otherMap(): Map = mapsById().first { !isCurrentMap(it) }

    @Test
    fun aSecondGameOverOfTheSameRoundCountsAndPaysNothing() {
        Vars.state.rules.pvp = true
        val winner = join()
        val loser = join(Team.crux)

        Events.fire(GameOverEvent(Team.sharded))
        val exp = listOf(winner.exp, loser.exp)
        assertTrue(exp[0] > 0, "the first game over pays, or this test proves nothing")

        winner.currentPlayTime = 600
        Events.fire(GameOverEvent(Team.sharded))

        assertEquals(exp, listOf(winner.exp, loser.exp), "match EXP was paid again")
        assertEquals(1, winner.pvpWinCount.toInt(), "the win was counted again")
        assertEquals(1, loser.pvpLoseCount.toInt(), "the loss was counted again")
        assertEquals("1", winner.status["record.pvp.win.streak.current"], "the win streak was counted again")
        assertTrue(waitUntil(10000) { runBlocking { getContributionCount(winner) } > 0 }, "the round's score was not saved")
        assertFalse(waitUntil(1000) { runBlocking { getContributionCount(winner) } > 1 }, "the round was scored again")

        newRound()
        Events.fire(GameOverEvent(Team.sharded))
        assertEquals(2, winner.pvpWinCount.toInt(), "the next round counts again")
    }

    @Test
    fun aVoteThatPassesAfterTheRoundDoesNotPickTheMapAfterNext() {
        join()
        Events.fire(GameOverEvent(Team.sharded))
        var fired = false
        val listener = arc.func.Cons<GameOverEvent> { fired = true }
        Events.on(GameOverEvent::class.java, listener)
        try {
            endMap(otherMap())
        } finally {
            Events.remove(GameOverEvent::class.java, listener)
        }
        assertNull(nextMapOverride(), "the engine has picked the next map already: this one would surface a round later")
        assertFalse(fired, "the round is over, there is nothing left to end")
    }

    @Test
    fun rtvAfterTheRoundSaysTheMapIsChanging() {
        val voter = join()
        Events.fire(GameOverEvent(Team.sharded))
        Rtv.vote(voter)
        assertEquals("[scarlet]" + voter.bundle["command.rtv.changing"], voter.lastReceivedMessage)
        assertEquals(0, Rtv.count)
    }

    /** The engine loads the next map on a timer: a map loaded by hand in between is replaced seconds later. */
    @Test
    fun noMapCommandWorksBetweenTheRoundAndTheNextMap() {
        val data = join()
        PluginTest.setPermission(data.player, "owner", false)
        val map = Vars.state.map
        Events.fire(GameOverEvent(Team.sharded))
        for (command in listOf("/changemap 0", "/vote map 0 reason")) {
            data.lastReceivedMessage = ""
            PluginTest.clientCommand.handleMessage(command, data.player)
            assertEquals("[scarlet]" + data.bundle["command.rtv.changing"], data.lastReceivedMessage, command)
        }
        assertTrue(map === Vars.state.map)
    }

    private fun passMapVote(starter: PlayerData) {
        isVoting = true
        VoteSystem(VoteData(type = VoteType.Map, map = otherMap(), reason = "test", starter = starter)).run()
        assertFalse(isVoting, "the vote did not pass, so nothing was tested")
    }

    @Test
    fun aPassedMapVotePaysTheMatchOnce() {
        Vars.state.rules.attackMode = true
        val data = join(Vars.state.rules.waveTeam)
        val exp = data.exp

        passMapVote(data)

        assertEquals(exp + (600 * data.expMultiplier).toInt(), data.exp)
    }

    @Test
    fun aPassedMapVotePaysNothingInSandbox() {
        Vars.state.rules.attackMode = true
        Vars.state.rules.infiniteResources = true
        val data = join(Vars.state.rules.waveTeam)
        val exp = data.exp

        passMapVote(data)

        assertEquals(exp, data.exp)
    }

    @Test
    fun theMatchHistoryFileIsNoLongerWritten() {
        val file = rootPath.child("data/exp.json")
        file.delete()
        Vars.state.rules.pvp = true
        join()
        Events.fire(GameOverEvent(Team.sharded))
        assertFalse(waitUntil(1500) { file.exists() }, "data/exp.json grew without a limit and nothing read it")
    }

    @Test
    fun playersWhoLeftAreForgottenWhenTheMapChangesWithoutAGameOver() {
        val data = join()
        leavePlayer(joined.removeLast())
        assertTrue(offlinePlayers.any { it.uuid == data.uuid }, "leaving must park the player")

        newRound()

        assertTrue(offlinePlayers.isEmpty(), "they would be paid for a map they never played")
    }

    /** Core's handler runs first and used to empty the list the contribution module reads next. */
    @Test
    fun aLeaversContributionIsSavedAtTheEndOfTheRound() {
        val data = join()
        leavePlayer(joined.removeLast())
        data.currentContribution = 12.0

        Events.fire(GameOverEvent(Team.sharded))

        assertTrue(waitUntil(10000) { runBlocking { getContributionCount(data) } == 1 }, "the leaver's score was lost")
    }

    @Test
    fun fivePvpLossesInARowAreAStreakAndAWinEndsIt() {
        Vars.state.rules.pvp = true
        val data = join(Team.crux)
        repeat(4) {
            Events.fire(GameOverEvent(Team.sharded))
            newRound()
        }
        assertEquals("4", data.status["record.pvp.defeat.streak.current"])

        Events.fire(GameOverEvent(Team.sharded))
        assertEquals("1", data.status["record.pvp.defeat.streak"], "five losses in a row are the achievement")

        newRound()
        Events.fire(GameOverEvent(Team.crux))
        assertEquals("0", data.status["record.pvp.defeat.streak.current"], "a win ends the streak")
    }

    /** Someone who only watches has a team of nobody's, and neither loses nor breaks a streak. */
    @Test
    fun aSpectatorHasNoStreaks() {
        Vars.state.rules.pvp = true
        Main.conf = originalConf.copy(
            feature = originalConf.feature.copy(pvp = originalConf.feature.pvp.copy(manageTeams = true, spector = true))
        )
        val data = join()
        PluginTest.setPermission(data.player, "owner", false)
        assertTrue(Permission.check(data, "pvp.spector"), "the owner group may watch, or this test proves nothing")
        data.player.team(Team.derelict)
        data.status["record.pvp.win.streak.current"] = "3"

        Events.fire(GameOverEvent(Team.sharded))

        assertEquals("3", data.status["record.pvp.win.streak.current"])
        assertEquals("0", data.status.getOrDefault("record.pvp.defeat.streak.current", "0"))
    }
}
