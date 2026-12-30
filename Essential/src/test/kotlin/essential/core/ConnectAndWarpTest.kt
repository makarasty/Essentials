package essential.core

import PluginTest.Companion.expectingErrors
import PluginTest.Companion.leavePlayer
import PluginTest.Companion.loadGame
import PluginTest.Companion.newPlayer
import PluginTest.Companion.waitUntil
import arc.Core
import arc.Events
import arc.func.Cons
import arc.util.Log
import essential.common.database.data.createBanInfo
import essential.common.database.data.plugin.WarpBlock
import essential.common.database.data.plugin.WarpZone
import essential.common.database.data.removeBanInfoByIP
import essential.common.event.CustomEvents
import essential.common.pluginData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mindustry.Vars
import mindustry.content.Blocks
import mindustry.game.EventType.ConnectPacketEvent
import mindustry.game.EventType.TapEvent
import mindustry.game.Team
import mindustry.net.Administration
import mindustry.net.NetConnection
import mindustry.net.Packets
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Who may connect, and handing a player to another server: other plugins listen to both, on the game thread. */
class ConnectAndWarpTest {
    private lateinit var originalConf: CoreConfig

    @BeforeTest
    fun setup() {
        loadGame(true)
        originalConf = Main.conf
    }

    @AfterTest
    fun cleanup() {
        Main.conf = originalConf
    }

    private fun connection(address: String = "192.168.0.7") = object : NetConnection(address) {
        override fun send(`object`: Any?, reliable: Boolean) = Unit
        override fun close() = Unit
    }

    private fun connect(con: NetConnection, name: String, uuid: String = "connect-test") {
        val packet = Packets.ConnectPacket()
        packet.name = name
        packet.uuid = uuid
        packet.usid = uuid
        packet.locale = "en"
        con.uuid = uuid
        Events.fire(ConnectPacketEvent(con, packet))
    }

    /** The threads an event of [type] was fired on while [block] ran and until one came. */
    private inline fun <reified T> threadsOf(crossinline seen: (T) -> kotlin.Unit = {}, block: () -> kotlin.Unit): List<Thread> {
        val threads = CopyOnWriteArrayList<Thread>()
        val listener = Cons<T> { threads.add(Thread.currentThread()); seen(it) }
        Events.on(T::class.java, listener)
        try {
            block()
            waitUntil(10000) { threads.isNotEmpty() }
        } finally {
            Events.remove(T::class.java, listener)
        }
        return threads
    }

    private fun gameThreadOnly(what: String, threads: List<Thread>) =
        assertEquals(listOf(Thread.currentThread()), threads, "$what must reach listeners once and on the game thread")

    @Test
    fun aRefusalByTheHubRuleIsAnnouncedOnTheGameThread() {
        val hub = pluginData.hubMapName
        pluginData.hubMapName = "a map this server is not on"
        val con = connection()
        try {
            gameThreadOnly("a refused direct connection", threadsOf<CustomEvents.PlayerConnectKicked> { connect(con, "direct") })
            assertTrue(con.kicked)
        } finally {
            pluginData.hubMapName = hub
        }
    }

    @Test
    fun aRefusalByTheSharedBanTableIsAnnouncedOnTheGameThread() {
        val address = "203.0.113.77"
        val info = Administration.PlayerInfo().apply { id = "banned-connect-test"; ips.add(address); names.add("banned") }
        runBlocking { createBanInfo(info, null) }
        Main.conf = originalConf.copy(ban = originalConf.ban.copy(useDatabase = true))
        val con = connection(address)
        try {
            gameThreadOnly("a refused banned player", threadsOf<CustomEvents.PlayerConnectKicked> { connect(con, "banned", info.id) })
            assertTrue(con.kicked)
        } finally {
            runBlocking { removeBanInfoByIP(address) }
        }
    }

    @Test
    fun aWarpBlockAndAWarpZoneHandThePlayerOverOnTheGameThread() {
        val (player, data) = newPlayer()
        val tile = Vars.world.tile(12, 12)
        val blocks = ArrayList(pluginData.data.warpBlock)
        val zones = ArrayList(pluginData.data.warpZone)
        tile.setBlock(Blocks.copperWall, Team.sharded)
        try {
            val map = Vars.state.map.name()
            pluginData.data.warpBlock.add(WarpBlock(map, 12, 12, tile.block().name, 1, "127.0.0.1", 6567, "warp").apply { online = true })
            gameThreadOnly("a block's transfer", threadsOf<CustomEvents.ServerTransfer>({ it.handled = true }) { tap(TapEvent(player, tile)) })
            assertFalse(data.isConnected, "the row must say the player is gone before the other server reads it")

            pluginData.data.warpBlock.clear()
            pluginData.data.warpZone.add(
                WarpZone(map, Vars.world.tile(10, 10).pos(), Vars.world.tile(14, 14).pos(), true, "127.0.0.1", 6567).apply { reachable = true }
            )
            warpStartedAt.clear()
            gameThreadOnly("a zone's transfer", threadsOf<CustomEvents.ServerTransfer>({ it.handled = true }) { tap(TapEvent(player, tile)) })
        } finally {
            pluginData.data.warpBlock.clear()
            pluginData.data.warpBlock.addAll(blocks)
            pluginData.data.warpZone.clear()
            pluginData.data.warpZone.addAll(zones)
            warpStartedAt.clear()
            tile.setBlock(Blocks.air)
            leavePlayer(player)
        }
    }

    @Test
    fun aBrokenNamePatternRefusesOnlyItsOwnText() {
        val names = pluginData.data.blacklistedNames
        val added = listOf("[broken", "bad.*", ".*guy")
        Main.conf = originalConf.copy(
            feature = originalConf.feature.copy(blacklist = originalConf.feature.blacklist.copy(enabled = true, regex = true))
        )
        names.addAll(added)
        try {
            val clean = connection()
            connect(clean, "someone")
            assertFalse(clean.kicked, "one invalid pattern must not refuse everybody")

            // Matches two entries, and is refused once.
            val bad = connection()
            gameThreadOnly("a refused name", threadsOf<CustomEvents.PlayerConnectKicked> { connect(bad, "bad guy") })
            assertTrue(bad.kicked, "the valid patterns after the broken one still count")
        } finally {
            names.removeAll(added.toSet())
        }
    }

    @Test
    fun leavingWhileTheDataLoadsIsNotALoadFailure() {
        val (player, _) = newPlayer()
        val errors = CopyOnWriteArrayList<String>()
        val logger = Log.logger
        Log.logger = Log.LogHandler { level, text -> if (level == Log.LogLevel.err) errors.add(text) }
        try {
            runBlocking {
                val load = launch(Dispatchers.IO) { loadJoinedPlayerData(player, player.name()) { _, _ -> awaitCancellation() } }
                delay(200)
                load.cancelAndJoin()
            }
            assertTrue(errors.isEmpty(), "a cancelled load was logged as a failure: $errors")
        } finally {
            Log.logger = logger
            leavePlayer(player)
        }
    }

    /** A timeout inside the read is a cancellation by type only: nobody left, so it is a failed load. */
    @Test
    fun aTimeoutInsideTheReadIsStillAFailure() {
        val (player, _) = newPlayer()
        try {
            expectingErrors("Failed to load player data") {
                val result = runBlocking {
                    loadJoinedPlayerData(player, player.name()) { _, _ -> withTimeout(50) { awaitCancellation() } }
                }
                assertNull(result.data)
            }
        } finally {
            leavePlayer(player)
        }
    }

    /** The server list reads this key instead of the real count for as long as it is set. */
    @Test
    fun theTotalPlayerCountGoesWithTheWarpsItWasCountedFrom() {
        fun count(on: Boolean) {
            Main.conf = originalConf.copy(feature = originalConf.feature.copy(count = on))
        }
        assertTrue(pluginData.data.warpBlock.isEmpty() && pluginData.data.warpZone.isEmpty() && pluginData.data.warpCount.isEmpty())
        try {
            count(true)
            Core.settings.put("totalPlayers", 50)
            assertTrue(waitUntil(8000) { !Core.settings.has("totalPlayers") }, "the map has no warps, so nothing counts the total")
        } finally {
            Core.settings.remove("totalPlayers")
        }
    }
}
