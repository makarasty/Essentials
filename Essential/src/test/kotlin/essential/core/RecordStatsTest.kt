package essential.core

import PluginTest.Companion.leavePlayer
import PluginTest.Companion.loadGame
import PluginTest.Companion.newPlayer
import PluginTest.Companion.waitUntil
import arc.Events
import essential.common.database.data.PlayerData
import essential.common.mapStartTime
import essential.common.timeSource
import mindustry.Vars
import mindustry.content.Blocks
import mindustry.content.UnitTypes
import mindustry.game.EventType.BuildingBulletDestroyEvent
import mindustry.game.EventType.GameOverEvent
import mindustry.game.EventType.WaveEvent
import mindustry.game.Team
import mindustry.gen.Bullet
import mindustry.gen.Player
import mindustry.world.Build
import mindustry.world.blocks.ConstructBlock
import mindustry.world.blocks.storage.CoreBlock.CoreBuild
import org.mockito.Mockito
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * feature.recordStats off keeps a server's games out of the statistics its database shares with the
 * others. Every case runs with the key on first: an event that counts nothing either way proves nothing.
 */
class RecordStatsTest {
    private lateinit var originalConf: CoreConfig
    private lateinit var base: Feature
    private lateinit var player: Player
    private lateinit var data: PlayerData
    private var pvp = false
    private var attackMode = false
    private var infiniteResources = false

    @BeforeTest
    fun setup() {
        loadGame(true)
        originalConf = Main.conf
        base = originalConf.feature
        pvp = Vars.state.rules.pvp
        attackMode = Vars.state.rules.attackMode
        infiniteResources = Vars.state.rules.infiniteResources
        Vars.state.rules.infiniteResources = false
        newPlayer().let { player = it.first; data = it.second }
    }

    @AfterTest
    fun restore() {
        Main.conf = originalConf
        Vars.state.rules.pvp = pvp
        Vars.state.rules.attackMode = attackMode
        Vars.state.rules.infiniteResources = infiniteResources
        mapStartTime = timeSource.markNow()
        pvpSpecters.remove(data.uuid)
        pvpPlayer.remove(data.uuid)
        leavePlayer(player)
    }

    /** Everything /ranking and /info read that a game can move. */
    private fun stats() = listOf(
        data.exp, data.totalPlayed, data.pvpWinCount.toInt(), data.pvpLoseCount.toInt(), data.pvpEliminatedCount.toInt(),
        data.attackClear, data.waveClear, data.blockPlaceCount, data.blockBreakCount
    )

    private fun recordStats(on: Boolean) {
        Main.conf = originalConf.copy(feature = base.copy(recordStats = on))
    }

    private fun countsOnlyWhenOn(what: String, moved: () -> Int, action: () -> Unit) {
        beginRound()
        recordStats(true)
        val before = moved()
        action()
        assertTrue(moved() != before, "$what must count with recordStats on, or this case checks nothing")

        recordStats(false)
        val frozen = stats()
        beginRound()
        action()
        assertEquals(frozen, stats(), "$what must change no statistics with recordStats off")
    }

    @Test
    fun aPvpWinIsNotCounted() {
        Vars.state.rules.pvp = true
        player.team(Team.sharded)
        countsOnlyWhenOn("a PvP win", { data.pvpWinCount.toInt() }) {
            mapStartTime = timeSource.markNow().minus(6.minutes)
            Events.fire(GameOverEvent(Team.sharded))
        }
    }

    @Test
    fun aPvpLossAtGameOverIsNotCounted() {
        Vars.state.rules.pvp = true
        player.team(Team.sharded)
        countsOnlyWhenOn("a PvP loss", { data.pvpLoseCount.toInt() }) {
            mapStartTime = timeSource.markNow().minus(6.minutes)
            Events.fire(GameOverEvent(Team.crux))
        }
    }

    @Test
    fun aFallenCoreIsNotCounted() {
        Vars.state.rules.pvp = true
        countsOnlyWhenOn("a fallen core", { data.exp }) {
            pvpSpecters.remove(data.uuid)
            player.team(Team.malis) // no core on the test map: a defeated team
            pvpPlayer[data.uuid] = Team.malis
            Trigger.recordPvpDefeat(data)
            assertTrue(data.uuid in pvpSpecters, "the defeat itself is still noticed")
        }
    }

    @Test
    fun aDestroyedCoreIsNotCreditedToTheShooter() {
        // Off, or a core falling with one side online would also end the match
        base = originalConf.feature.copy(pvp = originalConf.feature.pvp.copy(manageTeams = false))
        Vars.state.rules.pvp = true
        val build = Mockito.mock(CoreBuild::class.java).apply {
            block = Blocks.coreShard
            team = Team.crux
        }
        val unit = UnitTypes.nova.spawn(player.team(), player.x, player.y).also {
            it.controller(player)
            player.unit(it)
        }
        val bullet = Bullet.create().apply { team = Team.sharded; owner = unit }
        try {
            countsOnlyWhenOn("a core kill", { data.pvpEliminatedCount.toInt() }) {
                buildingBulletDestroy(BuildingBulletDestroyEvent(build, bullet))
            }
        } finally {
            unit.remove()
        }
    }

    @Test
    fun anAttackClearAndAWaveAreNotCounted() {
        Vars.state.rules.pvp = false
        Vars.state.rules.attackMode = true
        player.team(Team.sharded)
        countsOnlyWhenOn("an attack clear", { data.attackClear }) { Events.fire(GameOverEvent(Team.sharded)) }
        countsOnlyWhenOn("a wave", { data.waveClear }) { Events.fire(WaveEvent()) }
    }

    @Test
    fun aVotedMapPaysNoExperience() {
        Vars.state.rules.pvp = true
        player.team(Team.sharded)
        countsOnlyWhenOn("a passed map vote", { data.exp }) {
            mapStartTime = timeSource.markNow().minus(6.minutes)
            endMap()
        }
    }

    @Test
    fun playTimeIsNotCounted() {
        fun aFewSeconds() {
            val start = data.currentPlayTime
            assertTrue(waitUntil(10000) { data.currentPlayTime >= start + 3 }, "the once-a-second timer did not run")
        }
        countsOnlyWhenOn("play time", { data.totalPlayed }) { aFewSeconds() }
    }

    @Test
    fun blocksAreNotCounted() {
        val unit = UnitTypes.nova.spawn(player.team(), player.x, player.y).also {
            it.controller(player)
            player.unit(it)
        }
        val tile = Vars.world.tile(12, 12)
        val block = tile.block()
        val team = tile.team()
        try {
            var next = Blocks.duo
            countsOnlyWhenOn("a built and removed block", { data.blockPlaceCount + data.blockBreakCount }) {
                tile.setBlock(Blocks.air)
                ConstructBlock.constructFinish(tile, next, unit, 0, player.team(), null)
                Build.beginBreak(unit, player.team(), tile.x.toInt(), tile.y.toInt())
                ConstructBlock.deconstructFinish(tile, next, unit)
                next = Blocks.hail // the same block again on this tile would not count either way
            }
        } finally {
            tile.setBlock(block, team, 0)
            unit.remove()
        }
    }
}
