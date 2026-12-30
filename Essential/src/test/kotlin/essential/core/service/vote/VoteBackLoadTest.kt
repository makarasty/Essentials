package essential.core.service.vote

import PluginTest.Companion.expectingErrors
import PluginTest.Companion.leavePlayer
import PluginTest.Companion.loadGame
import PluginTest.Companion.newPlayer
import PluginTest.Companion.pumpApp
import arc.files.Fi
import essential.common.isVoting
import essential.core.Trigger
import essential.core.VoteData
import essential.core.mapsById
import essential.core.VoteType
import mindustry.Vars
import mindustry.content.Blocks
import mindustry.game.Team
import mindustry.gen.Groups
import mindustry.io.SaveIO
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A passed `vote back` either restores the backup or says it could not and restarts the map; it never leaves no world. */
class VoteBackLoadTest {
    @BeforeTest
    fun setup() {
        loadGame(true)
        Trigger.discardMapBackups()
    }

    @AfterTest
    fun cleanup() {
        isVoting = false
        Trigger.discardMapBackups()
        pumpApp()
    }

    /** The message the starter is left with after the vote passed. */
    private fun voteBack(): String {
        val (player, data) = newPlayer()
        isVoting = true
        try {
            VoteSystem(VoteData(type = VoteType.Back, reason = "test", starter = data)).run()
            return data.lastReceivedMessage
        } finally {
            // WorldReloader empties Groups.player, and re-adds a player only when their client answers.
            if (!player.isAdded) player.add()
            Groups.player.update()
            leavePlayer(player)
        }
    }

    @Test
    fun aFileThatIsNoSaveIsReportedAndTheMapStartsAgain() = failsToLoad { it.writeString("not a save") }

    /** The world is read and its load announced before the end of the file is missed. */
    @Test
    fun aBackupCutShortIsReportedAndTheMapStartsAgain() = failsToLoad {
        SaveIO.save(it)
        it.writeBytes(it.readBytes().dropLast(24).toByteArray(), false)
    }

    private fun failsToLoad(write: (Fi) -> Unit) {
        // A map with a file: the test world, and one restored from a save of it, have none to load again
        val map = mapsById().first()
        Vars.world.loadMap(map)
        Vars.logic.play()
        val width = Vars.world.width()
        write(Vars.saveDirectory.child("rollback_${System.currentTimeMillis()}.msav"))

        val answer = expectingErrors("SaveException", "vote back") { voteBack() }

        assertEquals(PluginTest.log("command.vote.back.failed"), answer)
        assertEquals(map.file, Vars.state.map.file)
        assertEquals(width, Vars.world.width(), "the players are left without a world")
        assertTrue(Vars.state.isPlaying, "the map does not run")
    }

    @Test
    fun aGoodBackupIsRestored() {
        val tile = Vars.world.tile(15, 15)
        tile.setBlock(Blocks.copperWall, Team.sharded)
        SaveIO.save(Vars.saveDirectory.child("rollback_${System.currentTimeMillis()}.msav"))
        tile.setBlock(Blocks.air)

        assertEquals(PluginTest.log("command.vote.back.done"), voteBack())
        assertEquals(Blocks.copperWall, Vars.world.tile(15, 15).block())
        Vars.world.tile(15, 15).setBlock(Blocks.air)
    }
}
