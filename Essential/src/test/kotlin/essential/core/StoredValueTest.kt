package essential.core

import PluginTest.Companion.leavePlayer
import PluginTest.Companion.loadGame
import PluginTest.Companion.newPlayer
import PluginTest.Companion.waitUntil
import arc.Events
import essential.common.database.WorldHistoryBuffer
import essential.common.database.data.getPlayerData
import essential.common.database.data.getWorldHistoryByCoordinates
import kotlinx.coroutines.runBlocking
import mindustry.Vars
import mindustry.content.Blocks
import mindustry.game.EventType
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Values a client or a map chooses, on their way into and out of the database. */
class StoredValueTest {
    @BeforeTest
    fun setup() {
        loadGame(true)
    }

    @Test
    fun valuesWiderThanTheirColumnsDoNotBlockThePlayerSave() {
        val (player, data) = newPlayer()
        try {
            data.lastPlayedWorldName = "m".repeat(80)
            data.lastPlayedWorldMode = "g".repeat(80)
            data.languageTag = "abcdefgh_123"
            data.effectColor = "c".repeat(40)

            val row = runBlocking {
                assertTrue(data.update())
                getPlayerData(data.uuid)!!
            }

            assertEquals("m".repeat(50), row.lastPlayedWorldName)
            assertEquals("g".repeat(50), row.lastPlayedWorldMode)
            assertEquals("abcdefgh_1", row.languageTag)
            assertEquals("c".repeat(20), row.effectColor)
        } finally {
            leavePlayer(player)
        }
    }

    @Test
    fun aNameWiderThanTheHistoryColumnIsStillRecorded() {
        val (player, _) = newPlayer()
        val tile = Vars.world.tile(14, 14)
        try {
            tile.setBlock(Blocks.copperWall, player.team())
            player.name("n".repeat(400))

            Events.fire(EventType.TapEvent(player, tile))

            val rows = runBlocking {
                WorldHistoryBuffer.flush()
                getWorldHistoryByCoordinates(14, 14)
            }
            assertTrue(rows.any { it.player == "n".repeat(100) }, "the tap never reached the history")
        } finally {
            tile.setBlock(Blocks.air)
            leavePlayer(player)
        }
    }

    @Test
    fun aHistoryRowWithoutAValueIsStillShown() {
        val (player, data) = newPlayer()
        val tile = Vars.world.tile(16, 16)
        try {
            WorldHistoryBuffer.enqueue(
                time = System.currentTimeMillis(),
                player = "valueless",
                action = "message",
                x = 16,
                y = 16,
                tile = "message",
                rotate = 0,
                team = "sharded",
                value = null,
            )
            data.viewHistoryMode = true

            Events.fire(EventType.TapEvent(player, tile))

            assertTrue(waitUntil(5000) { data.lastReceivedMessage.contains("valueless") }, "no history reply")
        } finally {
            data.viewHistoryMode = false
            leavePlayer(player)
        }
    }
}
