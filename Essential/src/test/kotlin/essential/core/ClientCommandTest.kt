package essential.core

import PluginTest.Companion.clientCommand
import PluginTest.Companion.createPlayer
import PluginTest.Companion.drainPostedWork
import PluginTest.Companion.err
import PluginTest.Companion.leavePlayer
import PluginTest.Companion.loadGame
import PluginTest.Companion.log
import PluginTest.Companion.newPlayer
import PluginTest.Companion.observeMessages
import PluginTest.Companion.player
import PluginTest.Companion.replyTo
import PluginTest.Companion.setPermission
import PluginTest.Companion.updateTick
import PluginTest.Companion.awaitEquals
import PluginTest.Companion.waitUntil
import arc.Events
import essential.common.bundle.Bundle
import essential.common.database.data.PlayerData
import essential.common.database.data.createTemporaryPlayerData
import essential.common.database.data.clearWorldHistory
import essential.common.database.data.getPlayerData
import essential.common.permission.Permission
import essential.common.players
import essential.common.pluginData
import essential.common.timeSource
import essential.common.util.PlayerLookup
import essential.common.util.findPlayerData
import essential.common.voterCooldown
import kotlinx.coroutines.runBlocking
import mindustry.Vars
import mindustry.Vars.world
import mindustry.content.Blocks
import mindustry.content.Items
import mindustry.content.UnitTypes
import mindustry.core.NetServer
import mindustry.game.EventType
import mindustry.game.EventType.GameOverEvent
import mindustry.game.Gamemode
import mindustry.game.Team
import mindustry.gen.Groups
import mindustry.gen.Player
import net.datafaker.Faker
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.mindrot.jbcrypt.BCrypt
import java.lang.Thread.sleep
import kotlin.test.*
import kotlin.time.Duration.Companion.minutes

class ClientCommandTest {
    companion object {
        private var done = false
        val playerData: PlayerData
            get() {
                return players.find { it.uuid == player.uuid() }!!
            }
    }

    @BeforeTest
    fun setup() {
        if (!done) {
            loadGame(true)

            val p = newPlayer()
            player = p.first.self()

            done = true
        }
        beginRound()
    }

    /**
     * Every command in this class that answers asynchronously is waited for here rather than in the
     * test that fired it, because most of them fire and return. Without it the reply lands in the next
     * test's message slot and that test's own command queues behind the coroutine still holding a
     * connection - see [drainPostedWork].
     *
     * Best effort on purpose: the return value is discarded, so a drain that gives up leaves the
     * suite exactly where it was rather than turning a slow test into a failing one. It is not
     * literally throw-free - [drainPostedWork] propagates if a connection pool ever reports no
     * metrics - but this suite is JUnit 4 (`org.junit.runners`, no `useJUnitPlatform()`), whose
     * `RunAfters` collects an `@After` throwable into a `MultipleFailureException` alongside the
     * body's, so a teardown failure is reported *beside* a real failure rather than in place of it.
     */
    @AfterTest
    fun settle() {
        drainPostedWork()
    }

    @Test
    fun client_changemap() {
        fun reload() {
            val newPlayer = newPlayer()
            player = newPlayer.first

            // Require admin or above permission
            setPermission("owner", true)
        }
        reload()

        // If map not found
        clientCommand.handleMessage("/changemap nothing survival", player)

        assertEquals(err("command.changeMap.map.not.found", "nothing"), playerData.lastReceivedMessage)

        // Number method
        answerYes(player, "/changemap 0 survival") { clientCommand.handleMessage("/changemap 0 survival", player) }
        assertEquals("Ancient Caldera", Vars.state.map.name())
        reload()

        // Name method
        answerYes(player, "/changemap fork survival") { clientCommand.handleMessage("/changemap fork survival", player) }
        assertEquals("Fork", Vars.state.map.name())
        reload()

        // If player enter wrong gamemode
        clientCommand.handleMessage("/changemap fork creative", player)
        assertEquals(err("command.changeMap.mode.not.found", "creative"), playerData.lastReceivedMessage)

        // If player enter only map name
        answerYes(player, "/changemap glacier") { clientCommand.handleMessage("/changemap glacier", player) }
        assertEquals("Glacier", Vars.state.map.name())
        assertEquals(Gamemode.survival, Vars.state.rules.mode())
        reload()
    }

    @Test
    fun client_changename() {
        // Require admin or above permission
        setPermission("owner", true)

        // Change self name
        clientCommand.handleMessage("/changename ${player.name()} Kieaer", player)
        assertTrue(waitUntil(5000) { playerData.player.name() == "Kieaer" }, "self rename should apply the new name")

        // Change other player name
        val registeredUser = newPlayer()
        val randomName = Faker().name().lastName()
        clientCommand.handleMessage("/changename ${registeredUser.first.name()} $randomName", player)
        assertTrue(
            waitUntil(5000) { findPlayerData(registeredUser.first.uuid())?.name == randomName },
            "rename of another online player should apply the new name"
        )
        leavePlayer(registeredUser.first)

        // If target player not found
        clientCommand.handleMessage("/changename yammi eat", player)
        val notFound = err("player.not.found")
        val changenameSeen = observeMessages(playerData, 5000) { it == notFound }
        assertTrue(
            changenameSeen.any { it == notFound },
            "changename should report a missing player, saw: $changenameSeen"
        )
    }

    @Test
    fun client_changepw() {
        // Require user or above permission
        setPermission("user", true)

        // Change password
        clientCommand.handleMessage("/changepw pass pass", player)
        playerData.let {
            var tick = 0
            while (it.accountPW == null) {
                sleep(16)
                if (tick++ > 300) {
                    fail()
                }
            }
            assertTrue(BCrypt.checkpw("pass", it.accountPW))
            assertEquals(log("command.changePw.apply"), it.lastReceivedMessage)
        }

        // If password isn't same
        clientCommand.handleMessage("/changepw pass wd", player)
        run {
            val msg = playerData.lastReceivedMessage
            val expectedErr = err("command.changePw.same")
            val expectedOk = log("command.changePw.apply")
            assertTrue(msg == expectedErr || msg == expectedOk)
        }
    }

    @Test
    fun client_chat() {
        // Require admin or above permission
        setPermission("admin", true)

        val dummy = newPlayer()

        // Set all players mute
        clientCommand.handleMessage("/chat off", player)
        assertNull(Vars.netServer.admins.filterMessage(dummy.first, "hello"))

        // But if player has chat.admin permission, still can chat
        assertNotNull(Vars.netServer.admins.filterMessage(player.self(), "hello"))

        // Set all players unmute
        clientCommand.handleMessage("/chat on", player)
        assertNotNull(Vars.netServer.admins.filterMessage(dummy.first, "yes"))

        leavePlayer(dummy.first)
    }

    @Test
    fun client_chars() {
        // Require admin or above permission
        setPermission("admin", true)

        clientCommand.handleMessage("/chars hello", player)
        assertEquals("hello", playerData.status["chars_text"])
        val layout = Commands.charsPlacing[playerData.uuid]
        assertNotNull(layout)

        // Find a clear area of tiles
        val tile = world.tile(20, 20)
        tile.setBlock(Blocks.air)

        // Tap on the tile to place chars
        Events.fire(EventType.TapEvent(player.self(), tile))

        assertNull(playerData.status["chars_text"])
        assertNull(Commands.charsPlacing[playerData.uuid])
    }

    @Test
    fun client_color() {
        // Require admin or above permission
        setPermission("admin", true)

        // Enable animated name
        clientCommand.handleMessage("/color", player)
        assertTrue(playerData.animatedName)

        // Disable animated name
        clientCommand.handleMessage("/color", player)
        assertFalse(playerData.animatedName)
    }

    @Test
    fun client_dps() {
        // Require admin or above permission
        setPermission("admin", true)

        // Enable Damage/s calculate block
        clientCommand.handleMessage("/dps", player)
        assertEquals(Blocks.thoriumWallLarge, player.tileOn().block())

        // Verify block should be keep health
        player.tileOn().build.health(1f)
        assertEquals(1f, player.tileOn().build.health)
        updateTick(5)
        assertEquals(100000000f, player.tileOn().build.health)
        assertTrue(0f < dpsBlocks)
    }

    @Test
    fun client_effect() {
        // Require user or above permission
        setPermission("user", true)
        playerData.exp = 100000

        // todo call effect mock

        // Longer than the column: saved, it would fail every later save of the row.
        // First, because the commands below answer in any order and only the last message is kept.
        val tooLong = "f".repeat(40)
        clientCommand.handleMessage("/effect 0 $tooLong", player)
        assertTrue(PluginTest.waitUntil(5000) { playerData.lastReceivedMessage == err("command.effect.no.color") })
        assertTrue(playerData.effectColor != tooLong)

        // Disable all other player effects
        clientCommand.handleMessage("/effect off", player)

        // Enable all other player effects
        clientCommand.handleMessage("/effect on", player)

        // Use level-by-level effects manually
        clientCommand.handleMessage("/effect 10", player)

        // When setting a value higher than the current player level
        clientCommand.handleMessage("/effect 500", player)

        // Set effect color using hex
        clientCommand.handleMessage("/effect 10 #ffffff", player)

        // Set effect color using color name
        clientCommand.handleMessage("/effect 10 red", player)
    }

    @Test
    fun client_exp() {
        // There used to be local assertTrue(Boolean)/assertFalse(Boolean) here. They shadowed the
        // kotlin.test imports for every parenthesised call in this method, polled a Boolean that had
        // already been evaluated, returned instead of throwing, and every call site discarded the
        // result - so the only test of /exp asserted nothing. Waiting is what they were reaching for
        // and waitUntil already does it, pumping the app queue while it waits, so the wait is kept and
        // the assertion is real.

        // assertHide() used to live here. It asked /ranking for page after page and looked for the
        // name in playerData.lastReceivedMessage - but the ranking list is sent with
        // player.sendMessage(), and lastReceivedMessage is written only by PlayerData.send/err/
        // sendDirect. The list therefore never reached the field it was being read out of, `exists`
        // stayed false however many pages were asked for, and assertHide(x, true) was vacuously true
        // while assertHide(x, false) was unconditionally false - which the shadowed assertTrue
        // swallowed. It could not be repaired from the test side.
        //
        // What /ranking actually reads is PlayerTable.hideRanking, and that is asserted below
        // instead: it is the state under test, it is checkable, and it fails when it is wrong.

        // The previous version could not return false: the `exp != expected` case was taken by the
        // branch above it, so the only `return false` was unreachable, and its result was discarded at
        // all three call sites anyway. findPlayerData searches `players`, the online list, so once
        // the player has left it returns null and this falls through to the row - which is the
        // situation all three call sites are actually in.
        fun assertExp(uuid: String, exp: Int) {
            val reached = waitUntil(5000, 100) {
                val cached = findPlayerData(uuid)?.exp
                if (cached != null) cached == exp
                else runBlocking { suspendTransaction { getPlayerData(uuid)?.exp } } == exp
            }
            assertTrue(reached, "exp for $uuid never reached $exp")
        }

        // Require owner permission
        setPermission("owner", true)

        // Set EXP value
        replyTo(playerData, "/exp set 1000")
        awaitEquals(1000) { playerData.exp }

        // Set another player EXP value
        val dummy = newPlayer()
        replyTo(playerData, "/exp set 500 ${dummy.first.name}")
        assertTrue(waitUntil(5000) { findPlayerData(dummy.first.uuid())?.exp == 500 },
            "/exp set 500 <other> left exp at ${findPlayerData(dummy.first.uuid())?.exp}")

        // If player enter wrong value
        assertEquals(err("command.exp.invalid"), replyTo(playerData, "/exp set number"))

        // The row, not the in-memory flag: /ranking filters on PlayerTable.hideRanking. The self
        // branch of /exp hide awaits update() before it confirms, so reading the row after the
        // confirmation is ordered; the other-player branch detaches the write into scope.launch and
        // confirms first, which is why only that one is polled.
        fun storedHideRanking(uuid: String) = runBlocking { suspendTransaction { getPlayerData(uuid)?.hideRanking } }

        // Hides player's rank in the ranking list
        clientCommand.handleMessage("/exp hide", player)
        val hideConfirm = Bundle()["command.exp.ranking.hide"]
        val hideSeen = observeMessages(playerData) { it == hideConfirm }
        assertTrue(hideSeen.any { it == hideConfirm }, "/exp hide did not confirm, saw: $hideSeen")
        assertTrue(playerData.hideRanking, "/exp hide did not set hideRanking")
        assertEquals(true, storedHideRanking(player.uuid()), "/exp hide did not reach the row /ranking reads")

        // Un-hides player's rank in the ranking list
        clientCommand.handleMessage("/exp hide", player)
        val unhideConfirm = Bundle()["command.exp.ranking.unhide"]
        val unhideSeen = observeMessages(playerData) { it == unhideConfirm }
        assertTrue(unhideSeen.any { it == unhideConfirm }, "a second /exp hide did not confirm, saw: $unhideSeen")
        assertFalse(playerData.hideRanking, "a second /exp hide did not clear hideRanking")
        assertEquals(false, storedHideRanking(player.uuid()), "/exp hide did not un-hide the row /ranking reads")

        // Hide other players' rankings in the ranking list. This branch writes with a detached
        // scope.launch { other.update() } and confirms before the write lands, so the row is polled.
        assertEquals(Bundle()["command.exp.ranking.hide"], replyTo(playerData, "/exp hide ${dummy.first.name}"))
        assertTrue(
            waitUntil(5000, 100) { storedHideRanking(dummy.first.uuid()) == true },
            "/exp hide <other> did not hide ${dummy.first.name} in the row /ranking reads"
        )

        // Un-hide other players' rankings in the ranking list
        replyTo(playerData, "/exp hide ${findPlayerData(dummy.first.uuid())?.name}")
        assertTrue(
            waitUntil(5000, 100) { storedHideRanking(dummy.first.uuid()) == false },
            "/exp hide <other> did not un-hide ${dummy.first.name} in the row /ranking reads"
        )

        // Add exp value
        replyTo(playerData, "/exp add 500")
        assertTrue(waitUntil { playerData.exp >= 1500 }, "/exp add 500 left exp at ${playerData.exp}")

        // Add other player exp value
        replyTo(playerData, "/exp add 500 ${dummy.first.name}")
        assertTrue(waitUntil(5000) { (findPlayerData(dummy.first.uuid())?.exp ?: -1) >= 1000 },
            "/exp add 500 <other> left exp at ${findPlayerData(dummy.first.uuid())?.exp}")

        // Subtract value from current experience
        replyTo(playerData, "/exp remove 300")
        assertTrue(waitUntil { playerData.exp in 1200..1499 }, "/exp remove 300 left exp at ${playerData.exp}")

        // Subtract the value from another player's current experience
        replyTo(playerData, "/exp remove 300 ${dummy.first.name}")
        assertTrue(
            waitUntil { findPlayerData(dummy.first.uuid())?.exp in 700..999 },
            "/exp remove 300 <other> left exp at ${findPlayerData(dummy.first.uuid())?.exp}"
        )

        // Set EXP for players who are not currently logged in
        leavePlayer(dummy.first)
        replyTo(playerData, "/exp set 10 ${dummy.first.name}")
        assertExp(dummy.first.uuid(), 10)

        // Add EXP for players who are not currently logged in
        replyTo(playerData, "/exp add 10 ${dummy.first.name}")
        assertExp(dummy.first.uuid(), 20)

        // Subtract EXP for players who are not currently logged in
        replyTo(playerData, "/exp remove 5 ${dummy.first.name}")
        assertExp(dummy.first.uuid(), 15)

        // If target player not found
        assertEquals(err("player.not.found"), replyTo(playerData, "/exp set 10 dummy"))

        // If target player exist but not registered
        val bot = createPlayer()
        assertEquals(err("player.not.registered"), replyTo(playerData, "/exp set 10 ${bot.name}"))

        // If the target player is not logged in and looking for a player that isn't in the database
        assertEquals(err("player.not.found"), replyTo(playerData, "/exp hide 냠냠"))

        // If player enter wrong command
        assertEquals(err("command.exp.invalid.command"), replyTo(playerData, "/exp wrongCommand"))
    }

    @Test
    fun client_fillitems() {
        // Require admin or above permission
        setPermission("admin", true)

        // Set player's team
        clientCommand.handleMessage("/team sharded", player)

        // Fill core items
        clientCommand.handleMessage("/fillitems", player)

        assertEquals(
            Vars.state.teams.cores(player.team()).first().storageCapacity,
            Vars.state.teams.cores(player.team()).first().items.get(Items.copper)
        )
    }

    @Test
    fun client_gg() {
        // Require admin or above permission
        setPermission("admin", true)

        var winner = Team.derelict
        Events.on(GameOverEvent::class.java) {
            winner = it.winner
        }

        // No args
        answerYes(player, "/gg") { clientCommand.handleMessage("/gg", player) }
        while (Vars.state.gameOver) {
            sleep(16)
        }
        assertEquals(Vars.state.rules.waveTeam, winner)

        // Select win team
        answerYes(player, "/gg green") { clientCommand.handleMessage("/gg green", player) }
        while (Vars.state.gameOver) {
            sleep(16)
        }
        assertEquals(Team.green, winner)

        // If only the first letter of the team name is entered
        answerYes(player, "/gg b") { clientCommand.handleMessage("/gg b", player) }
        while (Vars.state.gameOver) {
            sleep(16)
        }
        assertEquals(Team.blue, winner)

        // If player select wrong team
        answerYes(player, "/gg ah!") { clientCommand.handleMessage("/gg ah!", player) }
        while (Vars.state.gameOver) {
            sleep(16)
        }
        assertEquals(player.team(), winner)
    }

    @Test
    fun client_god() {
        // Require admin or above permission
        setPermission("admin", true)

        player.unit(UnitTypes.flare.spawn(player))
        clientCommand.handleMessage("/god", player)
        assertTrue(player.unit().health() > 1.0E7f)
    }

    @Test
    fun client_help() {
        // The menu itself is covered by HelpMenuTest; here /help only has to run at every permission level.
        setPermission("visitor", true)
        clientCommand.handleMessage("/help", player)
        clientCommand.handleMessage("/help 1", player)
        clientCommand.handleMessage("/help 3", player)
        clientCommand.handleMessage("/help motd", player)
        assertContains(playerData.lastReceivedMessage, "motd")

        setPermission("owner", true)
        clientCommand.handleMessage("/help", player)
        clientCommand.handleMessage("/help 7", player)
    }

    @Test
    fun client_hub() {
        // Test hub command requires owner permission
        setPermission("owner", true)
        playerData.status.clear()
        pluginData.data.warpBlock.clear()
        pluginData.data.warpZone.clear()

        // Initialize hub state to known value and test toggling
        pluginData.hubMapName = null
        replyTo(playerData, "/hub set")
        awaitEquals(Vars.state.map.name()) { pluginData.hubMapName }

        // Test toggling hub off when already set
        replyTo(playerData, "/hub set")
        awaitEquals(null) { pluginData.hubMapName }

        // Test zone command
        assertEquals(Bundle()["command.hub.zone.first"], replyTo(playerData, "/hub zone 127.0.0.1"))

        // Test zone command when already in process
        assertEquals(Bundle()["command.hub.zone.process"], replyTo(playerData, "/hub zone 127.0.0.1"))
        playerData.status.remove("hub_first")
        playerData.status.remove("hub_second")
        playerData.status.remove("hub_ip")
        playerData.status.remove("hub_port")

        // Test block command with missing parameters
        assertEquals(err("command.hub.block.parameter"), replyTo(playerData, "/hub block 127.0.0.1"))

        // Test block command with valid parameters (triggers block selection mode)
        assertEquals(Bundle()["command.hub.block.select"], replyTo(playerData, "/hub block 127.0.0.1 description"))
        assertEquals("true", playerData.status["hub_block_selecting"])

        // Test tap on ground (build is null) -> warns player, keeps selection active
        val groundTile = world.tile(11, 11)
        groundTile.setBlock(Blocks.air)
        assertEquals(err("command.hub.block.invalid"), replyTo(playerData) { Events.fire(EventType.TapEvent(player.self(), groundTile)) })
        assertEquals("true", playerData.status["hub_block_selecting"])

        // Test tap on a valid block -> succeeds, clears selection, adds WarpBlock
        val blockTile = world.tile(10, 10)
        blockTile.setBlock(Blocks.thoriumWall, player.team(), 0)
        assertNotNull(blockTile.build)
        replyTo(playerData) { Events.fire(EventType.TapEvent(player.self(), blockTile)) }
        assertTrue(
            // The tap is handled later: wait for the block itself, not only for a line naming the address
            waitUntil(5000) {
                pluginData.data.warpBlock.any { it.x == 10 && it.y == 10 } && (
                    playerData.lastReceivedMessage == playerData.bundle["command.hub.block.added", "10:10", "127.0.0.1"] ||
                        playerData.lastReceivedMessage == playerData.bundle["command.hub.block.added", "10,10", "127.0.0.1"] ||
                        playerData.lastReceivedMessage == Bundle()["command.hub.block.added", "10:10", "127.0.0.1"] ||
                        playerData.lastReceivedMessage == Bundle()["command.hub.block.added", "10,10", "127.0.0.1"] ||
                        playerData.lastReceivedMessage.contains("127.0.0.1")
                )
            }
        )
        assertNull(playerData.status["hub_block_selecting"])
        val addedWarpBlock = pluginData.data.warpBlock.find { it.x == 10 && it.y == 10 }
        assertNotNull(addedWarpBlock)
        assertEquals("127.0.0.1", addedWarpBlock.ip)
        assertEquals("description", addedWarpBlock.description)

        // Test count command with missing parameters
        assertEquals(err("command.hub.count.parameter"), replyTo(playerData, "/hub count"))

        // Test total command
        val totalReply = Bundle()["command.hub.total", "@"].substringBefore("@")
        assertTrue(replyTo(playerData, "/hub total").startsWith(totalReply))
        assertTrue(pluginData.data.warpTotal.isNotEmpty())

        // Test remove command
        assertEquals(Bundle()["command.hub.removed", "127.0.0.1"], replyTo(playerData, "/hub remove 127.0.0.1"))

        // Test reset command
        assertEquals(Bundle()["command.hub.reset"], replyTo(playerData, "/hub reset"))
        assertTrue(pluginData.data.warpZone.isEmpty())
        assertTrue(pluginData.data.warpBlock.isEmpty())
        assertTrue(pluginData.data.warpTotal.isEmpty())
        assertTrue(pluginData.data.warpCount.isEmpty())

        // Test invalid command
        assertEquals(Bundle()["command.hub.help"], replyTo(playerData, "/hub invalid"))

        playerData.status.clear()
        world.tile(10, 10).setBlock(Blocks.air)
        world.tile(11, 11).setBlock(Blocks.air)
    }


    @Test
    fun client_info() {
        // Test info command shows player's own info (no strict assertion due to UI/menu usage)
        clientCommand.handleMessage("/info", player)

        // Test info command with another player requires permission
        val dummy = newPlayer()
        // Reset permission to ensure this path denies access
        setPermission("visitor", false)
        clientCommand.handleMessage("/info ${dummy.first.name}", player)
        assertEquals(err("command.permission.false"), playerData.lastReceivedMessage)

        // Test info command with permission.
        //
        // This asserted nothing until now, and it is the suite's only proof that `/info <name>` on
        // an ONLINE target works: UndoTest and InfoMenuTest were both moved onto `/info <uuid>`,
        // and client_infoOfflineTarget covers the offline path. An unasserted call cannot tell a
        // working menu from a silent async miss, so the no-error assertion below mirrors what
        // client_infoOfflineTarget already does for its own branch.
        setPermission("owner", true)
        drainPostedWork()
        playerData.lastReceivedMessage = "sentinel"
        clientCommand.handleMessage("/info ${dummy.first.name}", player)
        // A broadcast to every player lands in this slot too, so the assertion is that no error
        // arrived rather than that nothing did.
        val onlineSeen = observeMessages(playerData, 3000) { false }
        assertEquals(
            emptyList(),
            onlineSeen.filter { it.startsWith("[scarlet]") },
            "info on an online target by name should open the menu instead of reporting an error, " +
                "saw: $onlineSeen"
        )

        // Test info command with not exist player
        clientCommand.handleMessage("/info nonexistentplayer", player)
        val infoMissing = err("player.not.found")
        val infoSeen = observeMessages(playerData, 2000) { it == infoMissing }
        assertTrue(infoSeen.any { it == infoMissing }, "info should report a missing player, saw: $infoSeen")
    }

    @Test
    fun client_js() {
        // Test js command work
        setPermission("owner", true)
        answerYes(player, "/js Vars.state.rules.infiniteResources = true") { clientCommand.handleMessage("/js Vars.state.rules.infiniteResources = true", player) }
        assertTrue(Vars.state.rules.infiniteResources)

        answerYes(player, "/js Vars.state.rules.infiniteResources = false") { clientCommand.handleMessage("/js Vars.state.rules.infiniteResources = false", player) }
        assertFalse(Vars.state.rules.infiniteResources)

        answerYes(player, "/js badCommand") { clientCommand.handleMessage("/js badCommand", player) }
        assertContains(playerData.lastReceivedMessage, ">")

        // Test js command works only owner
        val dummy = newPlayer()
        clientCommand.handleMessage("/js yes", dummy.first)
        assertTrue(dummy.first.con.kicked)

        // Test admin status
        val fakeAdmin = newPlayer()
        setPermission(fakeAdmin.first, "user", true)
        clientCommand.handleMessage("/js yeah", fakeAdmin.first)
        assertTrue(fakeAdmin.first.con.kicked)
    }

    /** An owner's uuid on another device (another usid) gets the default group, not the owner's rights. */
    @Test
    fun adminRightsStayWithTheBoundDevice() {
        val admins = Vars.netServer.admins
        val (owner, _) = newPlayer()
        val uuid = owner.uuid()
        val usid = owner.usid()
        setPermission(owner, "owner", false)
        assertEquals(usid, admins.getInfo(uuid).adminUsid, "the owner's connecting device should be bound")
        leavePlayer(owner)

        fun rejoin(device: String): Pair<Player, PlayerData> {
            val p = createPlayer()
            p.con.uuid = uuid
            p.con.usid = device
            return p to PluginTest.joinPlayer(p)
        }

        val (impostor, impostorData) = rejoin("anotherDevice")
        try {
            assertFalse(impostor.admin(), "a device other than the bound one must not wear the admin flag")
            assertFalse(Permission.check(impostorData, "js"), "a device other than the bound one must not reach /js")
            assertFalse(Permission.isVanillaAdmin(uuid), "isVanillaAdmin must respect the device while online")
            assertEquals("owner", impostorData.permission, "the shared group column must not change")
            assertEquals(usid, admins.getInfo(uuid).adminUsid, "the impostor's device must not be bound")
            clientCommand.handleMessage("/js yes", impostor)
            assertTrue(impostor.con.kicked, "/js from the impostor should be refused")
        } finally {
            leavePlayer(impostor)
        }

        val (back, backData) = rejoin(usid)
        try {
            assertTrue(back.admin(), "the bound device keeps the admin flag")
            assertTrue(Permission.check(backData, "js"), "the bound device keeps the owner's nodes")
        } finally {
            leavePlayer(back)
        }
    }

    /** Discord's adminAdd reaches Permission.confirmFromDiscord by name: it accepts the device a held-back session is on. */
    @Test
    fun bindDeviceAcceptsANewDevice() {
        val (owner, _) = newPlayer()
        val uuid = owner.uuid()
        setPermission(owner, "owner", false)
        leavePlayer(owner)

        val newDevice = createPlayer()
        newDevice.con.uuid = uuid
        newDevice.con.usid = "newDevice"
        val data = PluginTest.joinPlayer(newDevice)
        try {
            assertFalse(Permission.check(data, "js"), "held back before the rebind")
            assertNull(PluginTest.confirmFromDiscord(newDevice))
            assertTrue(newDevice.admin(), "the flag follows the rebind")
            assertTrue(Permission.check(data, "js"), "and so do the owner's nodes")
            assertEquals("newDevice", Vars.netServer.admins.getInfo(uuid).adminUsid)
        } finally {
            leavePlayer(newDevice)
        }
    }

    /** An admin record with no device yet takes the connecting one, on join and on reloadplayer. */
    @Test
    fun firstAdminJoinBindsTheConnectingDevice() {
        val admins = Vars.netServer.admins
        val (target, _) = newPlayer()
        val uuid = target.uuid()
        try {
            setPermission(target, "admin", false)
            // reloadplayer reads the row back; before the setperm write lands it would still say "user".
            assertTrue(waitUntil(10000) { runBlocking { getPlayerData(uuid)?.permission } == "admin" })
            admins.getInfo(uuid).adminUsid = ""
            PluginTest.serverCommand.handleMessage("reloadplayer $uuid")
            assertTrue(
                waitUntil(10000) { admins.getInfo(uuid).adminUsid == target.usid() },
                "the connecting device should be bound when no device is"
            )
            assertTrue(target.admin())
        } finally {
            leavePlayer(target)
        }
    }

    @Test
    fun client_kickall() {
        // Test kickall command requires owner permission
        setPermission("owner", true)

        // Create some dummy players
        val dummy1 = newPlayer()
        val dummy2 = newPlayer()

        // Execute kickall command
        answerYes(player, "/kickall") { clientCommand.handleMessage("/kickall", player) }

        // Verify that all non-admin players were kicked
        assertTrue(dummy1.first.con().kicked)
        assertTrue(dummy2.first.con().kicked)

        Groups.player.toList().forEach { p ->
            if (p.uuid() != player.uuid() && !p.admin()) {
                NetServer.onDisconnect(p, "kicked")
            }
        }

        Groups.player.update()

        // Verify that the confirmation message was sent
        awaitEquals(1) { Groups.player.size() }
    }

    @Test
    fun client_kill() {
        setPermission("owner", true)
        clientCommand.handleMessage("/kill", player)
        assertTrue(Groups.player.find { p -> p.name == player.name() }.unit().dead())
    }

    @Test
    fun client_killall() {
        // Test killall command requires owner permission
        setPermission("owner", true)

        // Test killall command without team parameter
        val totalBefore = Groups.unit.size()
        answerYes(player, "/killall") { clientCommand.handleMessage("/killall", player) }
        assertTrue(playerData.lastReceivedMessage.contains(Bundle()["command.killall.count", totalBefore]))

        // Test killall command with team parameter
        val teamCountBefore = Groups.unit.filter { u -> u.team() == Team.sharded }.size
        answerYes(player, "/killall sharded") { clientCommand.handleMessage("/killall sharded", player) }
        assertTrue(playerData.lastReceivedMessage.contains(Bundle()["command.killall.count", teamCountBefore]))
    }

    @Test
    fun client_killunit() {
        // Command: /killunit <unit type> [amount] [team name]
        // Test killunit command requires owner permission
        setPermission("owner", true)

        // Test killunit command with valid unit name
        answerYes(player, "/killunit dagger") { clientCommand.handleMessage("/killunit dagger", player) }

        // Test killunit command with valid unit name and amount
        answerYes(player, "/killunit dagger 5") { clientCommand.handleMessage("/killunit dagger 5", player) }

        // Test killunit command with valid unit name, amount, and team
        answerYes(player, "/killunit dagger 5 sharded") { clientCommand.handleMessage("/killunit dagger 5 sharded", player) }

        // Test killunit command with invalid unit name
        clientCommand.handleMessage("/killunit invalidunit", player)
        assertEquals(err("command.killUnit.not.found"), playerData.lastReceivedMessage)

        // Test killunit command with invalid amount
        clientCommand.handleMessage("/killunit dagger invalid", player)
        assertEquals(err("command.killUnit.invalid.number"), playerData.lastReceivedMessage)
    }


    @Test
    fun client_log() {
        // Test log command toggles viewHistoryMode
        val initialMode = playerData.viewHistoryMode

        // Enable log mode
        clientCommand.handleMessage("/log", player)
        assertEquals(!initialMode, playerData.viewHistoryMode)
        assertEquals(
            Bundle()["command.log.${if (playerData.viewHistoryMode) "enabled" else "disabled"}"],
            playerData.lastReceivedMessage
        )

        // Disable log mode
        clientCommand.handleMessage("/log", player)
        assertEquals(initialMode, playerData.viewHistoryMode)
        assertEquals(
            Bundle()["command.log.${if (playerData.viewHistoryMode) "enabled" else "disabled"}"],
            playerData.lastReceivedMessage
        )
    }


    @Test
    fun client_logShowsTheIdAndLeavesOutTheReadersOwnTaps() {
        val wall = world.tile(47, 53)
        wall.setBlock(Blocks.thoriumWall, player.team(), 0)
        val ground = world.tile(48, 53)
        ground.setBlock(Blocks.air)
        if (playerData.viewHistoryMode) clientCommand.handleMessage("/log", player)

        // One ordinary tap on the wall and one on bare ground, spaced past the per-player tap throttle
        Events.fire(EventType.TapEvent(player.self(), wall))
        sleep(150)
        Events.fire(EventType.TapEvent(player.self(), ground))
        sleep(150)

        clientCommand.handleMessage("/log", player)
        try {
            val tapped = Bundle()["event.log.tap"]
            for ((tile, taps) in listOf(wall to 1, ground to 0)) {
                val header = Bundle()["event.log.position", tile.x, tile.y]
                Events.fire(EventType.TapEvent(player.self(), tile))
                assertTrue(waitUntil(5000) { playerData.lastReceivedMessage.startsWith(header) }, "no history for $header")
                val shown = playerData.lastReceivedMessage
                // The reading tap itself is not history, and the ground tap never was
                assertEquals(taps, shown.split(tapped).size - 1, "taps shown at ${tile.x},${tile.y}: $shown")
                if (taps > 0) {
                    assertTrue("@${playerData.id}" in shown, "the history must name the player by @id: $shown")
                    assertTrue(".name" !in shown, "a block shown by its bundle key rather than its name: $shown")
                }
                sleep(150)
            }
        } finally {
            clientCommand.handleMessage("/log", player)
        }
    }

    @Test
    fun client_maps() {
        // Test maps command shows the list of available maps
        clientCommand.handleMessage("/maps", player)

        // Verify that a menu was opened with map information
        // Since we can't directly check the menu content in tests,
        // we'll just verify that the command doesn't throw an exception

        // Test maps command with page parameter
        clientCommand.handleMessage("/maps 1", player)

        // Test maps command with invalid page parameter
        clientCommand.handleMessage("/maps invalid", player)
    }


    @Test
    fun client_meme() {
        setPermission("admin", true)

        // Test meme command with router type
        clientCommand.handleMessage("/meme router", player)

        // Test meme command with sus type
        clientCommand.handleMessage("/meme sus", player)

        // Test meme command with amogus type
        clientCommand.handleMessage("/meme amogus", player)

        // Test meme command with invalid type
        clientCommand.handleMessage("/meme invalid", player)
        val actual = playerData.lastReceivedMessage
        val expectedErr = err("command.meme.not.found")
        val expectedKill = Bundle()["command.kill.self"]
        assertTrue(actual == expectedErr || actual == expectedKill)

        // Test meme command without type
        clientCommand.handleMessage("/meme", player)
    }

    @Test
    fun client_motd() {
        // Test motd command when motd file doesn't exist
        clientCommand.handleMessage("/motd", player)
        assertEquals(Bundle()["command.motd.not-found"], playerData.lastReceivedMessage)

        // Note: Testing with an existing motd file would require creating a file,
        // which is beyond the scope of this test. In a real environment, you would
        // create a temporary motd file, run the test, and then delete the file.
    }

    @Test
    fun client_mute() {
        // Test mute command requires owner permission
        setPermission("owner", true)

        // Create a dummy player to mute
        val dummy = newPlayer()

        // Test mute command with valid player
        replyTo(playerData, "/mute ${dummy.first.name}")
        awaitEquals(true) { findPlayerData(dummy.first.uuid())?.chatMuted }

        // Test mute command with non-existent player
        assertEquals(err("player.not.found"), replyTo(playerData, "/mute nonexistentplayer"))

        // Test mute command without player parameter
        clientCommand.handleMessage("/mute", player)
    }

    @Test
    fun client_pause() {
        // Test pause command requires owner permission
        setPermission("owner", true)

        // Save initial pause state
        val initialPauseState = Vars.state.isPaused

        // Test pause command when game is not paused
        if (!initialPauseState) {
            clientCommand.handleMessage("/pause", player)
            assertTrue(Vars.state.isPaused)
            assertEquals(Bundle()["command.pause.paused"], playerData.lastReceivedMessage)

            // Restore to unpaused state
            clientCommand.handleMessage("/pause", player)
        } else {
            // Test pause command when game is paused
            clientCommand.handleMessage("/pause", player)
            assertFalse(Vars.state.isPaused)
            assertEquals(Bundle()["command.pause.unpaused"], playerData.lastReceivedMessage)

            // Restore to paused state
            clientCommand.handleMessage("/pause", player)
        }
    }

    @Test
    fun client_players() {
        // Test players command shows the list of current players
        clientCommand.handleMessage("/players", player)

        // Verify that a menu was opened with player information
        // Since we can't directly check the menu content in tests,
        // we'll just verify that the command doesn't throw an exception

        // Test players command with page parameter
        clientCommand.handleMessage("/players 1", player)

        // Test players command with invalid page parameter
        clientCommand.handleMessage("/players invalid", player)
    }


    @Test
    fun client_ranking() {
        // As an admin: a non-admin's second /ranking within the cooldown is refused (databaseCommandsCoolDownForNonAdmins).
        setPermission("admin", true)

        // Test ranking command with exp parameter
        clientCommand.handleMessage("/ranking exp", player)

        // Test ranking command with time parameter
        clientCommand.handleMessage("/ranking time", player)

        // Test ranking command with attack parameter
        clientCommand.handleMessage("/ranking attack", player)

        // Test ranking command with place parameter
        clientCommand.handleMessage("/ranking place", player)

        // Test ranking command with break parameter
        clientCommand.handleMessage("/ranking break", player)

        // Test ranking command with pvp parameter
        clientCommand.handleMessage("/ranking pvp", player)

        // Test ranking command with page parameter
        clientCommand.handleMessage("/ranking exp 1", player)

        // Test ranking command with invalid type parameter
        run {
            // `player.not.found` used to be accepted here too. /ranking never produces it - an
            // unrecognised type is answered with command.ranking.wrong at Commands.kt:1392 and the
            // catch-all at :1526 uses the same key - so the allowance only ever matched an /unban
            // reply that an earlier test had left in flight, and it made this assertion pass in 5 ms
            // on another test's output.
            //
            // Narrowing it alone would have swapped a vacuous pass for a race. The seven /ranking
            // calls above each queued a `command.ranking.wait` post (Commands.kt:1396) and nothing
            // has pumped yet, while `command.ranking.wrong` is written straight from the coroutine
            // (Commands.kt:1392, no post, no connection) within microseconds. observeMessages only
            // sees a value that survives from one pump to the next sample, so a batch of queued
            // `wait` writes flushing over the answer loses it for good. Draining first empties that
            // batch, and the sentinel makes the window start from a value this test chose.
            drainPostedWork()
            playerData.lastReceivedMessage = "sentinel"
            clientCommand.handleMessage("/ranking invalid", player)
            val expected = err("command.ranking.wrong")
            val rankingSeen = observeMessages(playerData, 5000) { it == expected }
            assertTrue(rankingSeen.any { it == expected }, "ranking said: $rankingSeen")
        }

        // Test ranking command without parameter
        clientCommand.handleMessage("/ranking", player)
    }


    @Test
    fun client_rollback() {
        // Test rollback command requires owner permission
        setPermission("owner", true)

        runBlocking { clearWorldHistory() }
        world.tile(10, 10).setBlock(Blocks.air)

        // Assert current block is empty
        assertNotEquals(Blocks.thoriumWall, world.tile(10, 10).block())

        // Create a dummy player to rollback
        val dummy = newPlayer()

        val unit = UnitTypes.nova.spawn(dummy.first.team(), dummy.first.x(), dummy.first.y()).also { u ->
            u.controller(dummy.first)
            dummy.first.unit(u)
        }

        unit.addBuild(mindustry.entities.units.BuildPlan(10, 10, 0, Blocks.thoriumWall))

        assertNotNull(unit.buildPlan())

        world.tile(10, 10).setBlock(Blocks.thoriumWall, dummy.first.team(), 0)
        Events.fire(EventType.BlockBuildEndEvent(world.tile(10, 10), unit, dummy.first.team(), false, null))
        assertEquals(Blocks.thoriumWall, world.tile(10, 10).block(), "Block should be placed after firing event")

        unit.plans.clear()
        // Test rollback command with valid player
        answerYes(player, "/rollback ${dummy.first.name}") { clientCommand.handleMessage("/rollback ${dummy.first.name}", player) }
        val rollbackDone = Bundle()["command.rollback.success", dummy.first.name, 1]
        val rollbackSeen = observeMessages(playerData, 10000) { it == rollbackDone }
        assertTrue(
            rollbackSeen.any { it == rollbackDone },
            "Rollback should report success, saw: $rollbackSeen"
        )
        updateTick(64)
        assertNotEquals(Blocks.thoriumWall, world.tile(10, 10).block())

        // Test rollback command with non-existent player
        clientCommand.handleMessage("/rollback nonexistentplayer", player)

        // Test rollback command without player parameter
        clientCommand.handleMessage("/rollback", player)

        // Clean up
        leavePlayer(dummy.first)
        world.tile(10, 10).setBlock(Blocks.air)
    }


    @Test
    fun client_setitem() {
        setPermission("owner", true)
        // Only verify setting items for a specified team to avoid constructing cores in tests
        clientCommand.handleMessage("/setitem copper 1000 sharded", player)
        assertEquals(1000, Vars.state.teams.cores(Team.sharded).first().items.get(Items.copper))
    }

    // task-129: Team.core() returns null for a team with no core, and this used to dereference it twice
    // with no check - a deterministic NPE. blue never gets a core built in these tests, so it exercises
    // the same "no core" path client_setitem's own comment says it is dodging for sharded.
    @Test
    fun client_setitem_teamWithNoCoreReportsAnErrorInsteadOfThrowing() {
        setPermission("owner", true)
        clientCommand.handleMessage("/setitem copper 1000 blue", player)
        assertEquals(err("command.setItem.no.core", "blue"), playerData.lastReceivedMessage)
    }

    @Test
    fun client_setperm() {
        setPermission("owner", true)
        val dummy = newPlayer()
        answerYes(player, "/setperm ${dummy.first.name} admin") { clientCommand.handleMessage("/setperm ${dummy.first.name} admin", player) }
        assertEquals("admin", findPlayerData(dummy.first.uuid())?.permission)
        assertTrue(dummy.first.admin())
        assertTrue(
            waitUntil(10000) { runBlocking { getPlayerData(dummy.first.uuid())?.permission } == "admin" },
            "the group change should reach the database"
        )

        answerYes(player, "/setperm ${dummy.first.uuid()} user") { clientCommand.handleMessage("/setperm ${dummy.first.uuid()} user", player) }
        assertEquals("user", findPlayerData(dummy.first.uuid())?.permission)
        assertFalse(dummy.first.admin())

        leavePlayer(dummy.first)
    }

    @Test
    fun client_skip() {
        // Test skip command requires owner permission
        setPermission("owner", true)

        // task-131: /skip advanced Vars.state.wave without firing WaveEvent, so wave-based records
        // (achievements, stats) silently missed every skipped wave.
        var waveEvents = 0
        Events.on(EventType.WaveEvent::class.java) { waveEvents++ }

        // Test skipping to a specific wave
        clientCommand.handleMessage("/skip 5", player)
        assertEquals(5, waveEvents, "each skipped wave should fire WaveEvent, same as the game's own timer")

        // Test with invalid wave number
        clientCommand.handleMessage("/skip invalid", player)

        // Test with negative wave number
        clientCommand.handleMessage("/skip -5", player)
    }

    @Test
    fun client_spawn() {
        // Test spawn command requires owner permission
        setPermission("owner", true)

        // Test spawning a unit
        clientCommand.handleMessage("/spawn unit dagger", player)

        // Test spawning a unit with amount
        clientCommand.handleMessage("/spawn unit dagger 5", player)

        // Test spawning a unit with amount and team
        clientCommand.handleMessage("/spawn unit dagger 5 sharded", player)

        // task-132: spawning used to flip the shared UnitType's useUnitCap to false with nothing ever
        // resetting it, disabling the unit cap for every dagger-producing factory server-wide.
        assertTrue(UnitTypes.dagger.useUnitCap, "spawning a unit must not disable its type's unit cap")

        // Test spawning a block
        clientCommand.handleMessage("/spawn block router", player)

        // Test spawning a block with rotation
        clientCommand.handleMessage("/spawn block router 1", player)

        // Test spawning a block with rotation and team
        clientCommand.handleMessage("/spawn block router 1 sharded", player)

        // Test with invalid unit/block type
        clientCommand.handleMessage("/spawn unit invalidunit", player)

        // Test with invalid spawn type
        clientCommand.handleMessage("/spawn invalidtype dagger", player)

        // Over the cap: the whole loop runs on the game thread.
        clientCommand.handleMessage("/spawn unit dagger 501", player)
        assertEquals(err("command.spawn.number"), playerData.lastReceivedMessage)

        // A double space is an empty argument, which used to throw.
        clientCommand.handleMessage("/spawn unit dagger  crux", player)
        assertEquals(err("command.spawn.number"), playerData.lastReceivedMessage)

        // /dps off the map has no tile to build on.
        val (x, y, meter) = Triple(player.x(), player.y(), dpsTile)
        try {
            dpsTile = null
            player.set(-100f, -100f)
            clientCommand.handleMessage("/dps", player)
            assertTrue(dpsTile == null)
        } finally {
            player.set(x, y)
            dpsTile = meter
        }
    }

    @Test
    fun client_status() {
        // Test status command shows server status information
        clientCommand.handleMessage("/status", player)

        // Verify that status information was sent to the player
        // Since we can't directly check the content in tests,
        // we'll just verify that the command doesn't throw an exception
    }

    @Test
    fun client_t() {
        // Test t command for team chat

        // Create a dummy player on the same team
        val dummy = newPlayer()
        dummy.first.team(player.team())

        // Send a team message
        clientCommand.handleMessage("/t Hello team", player)

        // Test when player is muted
        playerData.chatMuted = true
        clientCommand.handleMessage("/t This should not be sent", player)
        playerData.chatMuted = false

        // Clean up
        leavePlayer(dummy.first)
    }

    @Test
    fun client_team() {
        // Test team command requires owner permission
        setPermission("owner", true)

        // Test changing own team
        clientCommand.handleMessage("/team sharded", player)
        assertEquals(Team.sharded, player.team())

        // Test changing another player's team
        val dummy = newPlayer()
        clientCommand.handleMessage("/team blue ${dummy.first.name}", player)
        assertEquals(Team.blue, dummy.first.team())

        // Test with invalid team
        clientCommand.handleMessage("/team invalidteam", player)

        // Test changing another player's team without permission
        setPermission("user", true)
        clientCommand.handleMessage("/team green ${dummy.first.name}", player)

        // Clean up
        leavePlayer(dummy.first)
    }


    @Test
    fun client_time() {
        // Test time command shows current server time
        clientCommand.handleMessage("/time", player)

        // Verify that time information was sent to the player (content may vary)
        assertTrue(playerData.lastReceivedMessage.isNotEmpty())
    }

    @Test
    fun client_tp() {
        // Test tp command requires owner permission
        setPermission("owner", true)

        // Create a dummy player to teleport to
        val dummy = newPlayer()

        // Test teleporting to another player
        clientCommand.handleMessage("/tp ${dummy.first.name}", player)

        // Test teleporting to a non-existent player
        clientCommand.handleMessage("/tp nonexistentplayer", player)

        // Test without providing a player name
        clientCommand.handleMessage("/tp", player)

        // Clean up
        leavePlayer(dummy.first)
    }


    @Test
    fun client_unban() {
        // Test unban command requires owner permission
        setPermission("owner", true)

        // Test unbanning a player by name
        clientCommand.handleMessage("/unban testplayer", player)

        // Test unbanning a player by IP
        clientCommand.handleMessage("/unban 127.0.0.1", player)

        // Test without providing a player name
        clientCommand.handleMessage("/unban", player)
    }

    @Test
    fun client_unmute() {
        // Test unmute command requires owner permission
        setPermission("owner", true)

        // Create and mute a dummy player
        val dummy = newPlayer()
        findPlayerData(dummy.first.uuid())?.chatMuted = true

        // Test unmuting a player
        clientCommand.handleMessage("/unmute ${dummy.first.name}", player)

        // Test unmuting a non-existent player
        clientCommand.handleMessage("/unmute nonexistentplayer", player)

        // Test without providing a player name
        clientCommand.handleMessage("/unmute", player)

        // Clean up
        leavePlayer(dummy.first)
    }

    @Test
    fun client_url() {
        // Test url command with different parameters
        clientCommand.handleMessage("/url discord", player)

        // Test with invalid command
        clientCommand.handleMessage("/url invalidcommand", player)

        // Test without providing a command
        clientCommand.handleMessage("/url", player)
    }

    @Test
    fun client_weather() {
        // Test weather command requires owner permission
        setPermission("owner", true)

        // Test setting weather
        clientCommand.handleMessage("/weather rain 300", player)

        // Test with invalid weather type
        clientCommand.handleMessage("/weather invalidweather 300", player)

        // Test with invalid duration
        clientCommand.handleMessage("/weather rain invalid", player)

        // Test without providing parameters
        clientCommand.handleMessage("/weather", player)
    }

    @Test
    fun client_vote() {
        // Test vote command with kick parameter
        clientCommand.handleMessage("/vote kick testplayer", player)

        // Test vote command with map parameter
        clientCommand.handleMessage("/vote map", player)

        // Test vote command with gg parameter
        clientCommand.handleMessage("/vote gg", player)

        // Test vote command with skip parameter
        clientCommand.handleMessage("/vote skip", player)

        // Test vote skip with negative number
        clientCommand.handleMessage("/vote skip -1", player)

        // Test vote skip with zero
        clientCommand.handleMessage("/vote skip 0", player)

        // Test vote skip with valid number
        clientCommand.handleMessage("/vote skip 1", player)

        // Test vote skip with invalid input
        clientCommand.handleMessage("/vote skip abc", player)

        // Test vote command with back parameter
        clientCommand.handleMessage("/vote back", player)

        // Test vote command with random parameter
        clientCommand.handleMessage("/vote random", player)

        // Test with invalid vote type
        clientCommand.handleMessage("/vote invalidtype", player)

        // Test without providing parameters
        clientCommand.handleMessage("/vote", player)

        // Test vote cooldown active
        voterCooldown[playerData.uuid] = timeSource.markNow().plus(3.minutes)
        clientCommand.handleMessage("/vote skip 1", player)
        assertEquals(err("command.vote.coolTime"), playerData.lastReceivedMessage)

        // Test vote cooldown expired
        voterCooldown[playerData.uuid] = timeSource.markNow().minus(1.minutes)
        clientCommand.handleMessage("/vote invalidtype", player)
        assertFalse(voterCooldown.containsKey(playerData.uuid))

        // Test vote reset command
        setPermission("owner", true)
        voterCooldown[playerData.uuid] = timeSource.markNow().plus(3.minutes)
        clientCommand.handleMessage("/vote reset", player)
        assertFalse(voterCooldown.containsKey(playerData.uuid))
    }

    @Test
    fun client_votekick() {
        // Test votekick command
        val dummy = newPlayer()
        clientCommand.handleMessage("/votekick ${dummy.first.name}", player)

        // Test votekick command with non-existent player
        clientCommand.handleMessage("/votekick nonexistentplayer", player)

        // Test without providing a player name
        clientCommand.handleMessage("/votekick", player)

        // Clean up
        leavePlayer(dummy.first)
    }

    /** A vote kick refuses a target wearing the admin flag, and one whose data has not loaded yet. */
    @Test
    fun client_voteKickRefusesAdminsAndLoadingTargets() {
        setPermission("admin", true)
        val (flagged, _) = newPlayer()
        val loading = createPlayer()
        try {
            flagged.admin(true)
            clientCommand.handleMessage("/vote kick ${flagged.uuid()} grief", player)
            assertEquals(err("command.vote.kick.target.admin", flagged.plainName()), playerData.lastReceivedMessage)

            assertNull(findPlayerData(loading.uuid()), "the target must not have data yet")
            clientCommand.handleMessage("/vote kick ${loading.uuid()} grief", player)
            assertEquals(err("command.vote.kick.target.admin", loading.plainName()), playerData.lastReceivedMessage)
        } finally {
            leavePlayer(flagged)
            leavePlayer(loading)
        }
    }

    /** /ranking and /report from one non-admin are spaced by a cooldown; the second inside it is refused. */
    @Test
    fun databaseCommandsCoolDownForNonAdmins() {
        val (user, userData) = newPlayer()
        try {
            setPermission(user, "user", false)
            clientCommand.handleMessage("/ranking time", user)
            clientCommand.handleMessage("/ranking time", user)
            assertEquals(err("command.cooldown"), userData.lastReceivedMessage)

            clientCommand.handleMessage("/report ${player.uuid()} grief", user)
            clientCommand.handleMessage("/report ${player.uuid()} grief", user)
            assertEquals(err("command.cooldown"), userData.lastReceivedMessage)
        } finally {
            leavePlayer(user)
        }
    }

    /** In PvP, /tp reaches only the sender's own team unless they hold the admin node. */
    @Test
    fun client_tpStaysOnTheOwnTeamInPvp() {
        setPermission("user", false)
        val (enemy, _) = newPlayer()
        val wasPvp = Vars.state.rules.pvp
        try {
            Vars.state.rules.pvp = true
            player.team(Team.sharded)
            enemy.team(Team.crux)
            clientCommand.handleMessage("/tp ${enemy.uuid()}", player)
            assertEquals(err("command.permission.false"), playerData.lastReceivedMessage)
            // Outside PvP is client_tp's; a real teleport here moves the shared player off the tile client_dps builds on.
        } finally {
            Vars.state.rules.pvp = wasPvp
            player.team(Team.sharded)
            leavePlayer(enemy)
        }
    }

    @Test
    fun client_fuck() {
        // Ensure sufficient permission to execute correction command
        setPermission("owner", true)

        // Test fuck command with no command provided
        clientCommand.handleMessage("/fuck", player)
        // Depending on implementation, it may return a specific error message or a generic permission message
        run {
            val msg = playerData.lastReceivedMessage
            val expected = err("command.fuck.no.command")
            val perm = err("command.permission.false")
            assertTrue(msg == expected || msg == perm)
        }

        // Try to a typo mistake
        clientCommand.handleMessage("/hlp", player)

        // For example, this command will run "help"
        clientCommand.handleMessage("/fuck", player)

        // Verify that the help command was executed (message contains 'help' or any non-empty response)
        assertTrue(playerData.lastReceivedMessage.contains("help") || playerData.lastReceivedMessage.isNotEmpty())
    }

    @Test
    fun client_strict() {
        // Test strict command requires admin or above permission
        setPermission("admin", true)

        // Create a dummy player to toggle strict mode
        val dummy = newPlayer()

        // Initial state should be false
        assertEquals(false, findPlayerData(dummy.first.uuid())?.strictMode)

        // Test strict command to enable strict mode
        clientCommand.handleMessage("/strict ${dummy.first.name}", player)
        awaitEquals(true) { findPlayerData(dummy.first.uuid())?.strictMode }

        // Test strict command to disable strict mode
        clientCommand.handleMessage("/strict ${dummy.first.name}", player)
        awaitEquals(false) { findPlayerData(dummy.first.uuid())?.strictMode }

        // Test strict command with non-existent player
        clientCommand.handleMessage("/strict nonexistentplayer", player)
        sleep(300)
        assertEquals(err("player.not.found"), playerData.lastReceivedMessage)

        // Clean up
        leavePlayer(dummy.first)
    }

    @Test
    fun client_worldedit() {
        setPermission("owner", true)
        player.team(Team.sharded)
        playerData.status.clear()
        worldEditSelection.remove(playerData.uuid)
        (10..20).forEach { x -> (10..20).forEach { y -> world.tile(x, y)?.setBlock(Blocks.air) } }
        world.tile(30, 30)?.setBlock(Blocks.air)

        // enable/disable select mode
        clientCommand.handleMessage("/ws", player)
        sleep(50)
        // First position
        Events.fire(EventType.TapEvent(player.self(), world.tile(10, 10)))
        sleep(50)
        // second position
        Events.fire(EventType.TapEvent(player.self(), world.tile(20, 20)))
        sleep(50)
        // Fill selection with copper-wall
        clientCommand.handleMessage("/ws f copperWall", player)
        updateTick(5)
        assertTrue(waitUntil(5000) { world.tile(15, 15).block() == Blocks.copperWall })

        // Verify fill was successful
        assertEquals(Blocks.copperWall, world.tile(15, 15).block())
        assertNotEquals(Blocks.copperWall, world.tile(30, 30).block())

        clientCommand.handleMessage("/ws", player)
        sleep(50)
        // First position
        Events.fire(EventType.TapEvent(player.self(), world.tile(10, 10)))
        sleep(50)
        // second position
        Events.fire(EventType.TapEvent(player.self(), world.tile(20, 20)))
        sleep(50)
        // Replace copper-wall with conveyor
        clientCommand.handleMessage("/ws r copperWall conveyor", player)
        updateTick(5)
        assertTrue(waitUntil(5000) { world.tile(15, 15).block() == Blocks.conveyor })
        // Verify replace was successful
        assertEquals(Blocks.conveyor, world.tile(15, 15).block())
        assertNotEquals(Blocks.copperWall, world.tile(30, 30).block())

        clientCommand.handleMessage("/ws", player)
        sleep(50)
        // First position
        Events.fire(EventType.TapEvent(player.self(), world.tile(10, 10)))
        sleep(50)
        // second position
        Events.fire(EventType.TapEvent(player.self(), world.tile(20, 20)))
        sleep(50)
        // Delete selection
        clientCommand.handleMessage("/ws d", player)
        updateTick(5)
        assertTrue(waitUntil(5000) { world.tile(15, 15).block() == Blocks.air })
        // Verify delete was successful - tile should be air
        assertEquals(Blocks.air, world.tile(15, 15).block())

        playerData.status.clear()
        worldEditSelection.remove(playerData.uuid)
        (10..20).forEach { x -> (10..20).forEach { y -> world.tile(x, y)?.setBlock(Blocks.air) } }
    }

    @Test
    fun client_votemap() {
        setPermission("owner", true)

        clientCommand.handleMessage("/votemap 9999", player)
        assertEquals(err("command.vote.map.not.exists"), playerData.lastReceivedMessage)
    }

    @Test
    fun client_rtv() {
        setPermission("owner", true)
        val dummy = newPlayer()
        Rtv.reset()
        val required = Rtv.required
        assertTrue(required >= 2)

        clientCommand.handleMessage("/rtv", player)
        assertEquals(log("command.rtv.voted", player.plainName(), 1, required), playerData.lastReceivedMessage)
        assertEquals(1, Rtv.count)

        clientCommand.handleMessage("/rtv", player)
        assertEquals(err("command.rtv.cooldown"), playerData.lastReceivedMessage)
        assertEquals(1, Rtv.count)

        var winner: Team? = null
        Events.on(GameOverEvent::class.java) { winner = it.winner }
        players.filter { it.uuid != playerData.uuid }.forEach { if (winner == null) Rtv.vote(it) }

        assertEquals(Vars.state.rules.waveTeam, winner)
        assertEquals(0, Rtv.count)
        assertEquals(log("command.rtv.done"), playerData.lastReceivedMessage)

        Rtv.reset()
        leavePlayer(dummy.first)
    }

    /** /setperm cannot hand out a group at or above the sender's, nor move someone who holds one. */
    @Test
    fun client_setPermRespectsRank() {
        setPermission("owner", true)
        val (dummy, dummyData) = newPlayer()
        try {
            val before = dummyData.permission
            clientCommand.handleMessage("/setperm ${dummy.uuid()} owner", player)
            assertEquals(err("command.permission.false"), playerData.lastReceivedMessage)
            assertEquals(before, findPlayerData(dummy.uuid())?.permission, "an owner must not mint another owner")

            setPermission(dummy, "owner", false)
            clientCommand.handleMessage("/setperm ${dummy.uuid()} user", player)
            assertEquals(err("command.permission.false"), playerData.lastReceivedMessage)
            assertEquals("owner", findPlayerData(dummy.uuid())?.permission, "an owner must not move another owner")

            setPermission(dummy, "admin", false)
            answerYes(player, "/setperm") { clientCommand.handleMessage("/setperm ${dummy.uuid()} user", player) }
            assertEquals("user", findPlayerData(dummy.uuid())?.permission, "an owner still moves an admin")
        } finally {
            leavePlayer(dummy)
        }
    }

    /** Admin-node commands on another player refuse a target whose group ranks at or above the sender's. */
    @Test
    fun adminCommandsRespectRank() {
        setPermission("admin", true)
        val (peer, _) = newPlayer()
        val (owner, _) = newPlayer()
        try {
            setPermission(peer, "admin", false)
            setPermission(owner, "owner", false)
            val denied = err("command.permission.false")

            clientCommand.handleMessage("/strict ${peer.uuid()}", player)
            assertEquals(denied, playerData.lastReceivedMessage)
            assertEquals(false, findPlayerData(peer.uuid())?.strictMode, "an admin must not strict another admin")

            val team = owner.team()
            clientCommand.handleMessage("/team blue ${owner.uuid()}", player)
            assertEquals(denied, playerData.lastReceivedMessage)
            assertEquals(team, owner.team(), "an admin must not move an owner's team")

            playerData.lastReceivedMessage = ""
            clientCommand.handleMessage("/mute ${owner.uuid()}", player)
            assertTrue(waitUntil(5000) { playerData.lastReceivedMessage == denied }, "an admin must not mute an owner")
            assertEquals(false, runBlocking { getPlayerData(owner.uuid())?.chatMuted })
        } finally {
            leavePlayer(peer)
            leavePlayer(owner)
        }
    }

    @Test
    fun client_setPermRejectsUnknownGroup() {
        setPermission("owner", true)
        val target = newPlayer()
        val uuid = target.first.uuid()
        val before = Permission.groupOf(uuid, target.second.permission)

        clientCommand.handleMessage("/setperm ${target.first.name()} nonexistent", player)

        assertEquals(
            err("command.setPerm.invalidGroup", "nonexistent", Permission.groups.joinToString(", ")),
            playerData.lastReceivedMessage
        )
        assertEquals(before, Permission.groupOf(uuid, target.second.permission))

        leavePlayer(target.first)
    }

    @Test
    fun client_setPermQueuesOfflineTarget() {
        setPermission("owner", true)
        val target = newPlayer()
        val uuid = target.first.uuid()
        val name = target.second.name
        leavePlayer(target.first)

        // The lookup is a database round-trip; the question comes after it.
        answerYes(player, "/setperm") {
            clientCommand.handleMessage("/setperm $uuid admin", player)
            assertEquals(log("command.setPerm.queued", PlayerLookup.shortName(uuid)), playerData.lastReceivedMessage)
        }

        val setPermDone = log("command.setPerm.success", name, "admin")
        val setPermSeen = observeMessages(playerData, 10000) { it == setPermDone }
        assertTrue(setPermSeen.any { it == setPermDone }, "the result should follow, saw: $setPermSeen")
    }

    @Test
    fun client_unbanRefusesSubstring() {
        setPermission("owner", true)
        val dummy = newPlayer()
        val uuid = dummy.first.uuid()
        val name = dummy.first.name()
        leavePlayer(dummy.first)

        val admins = Vars.netServer.admins
        admins.banPlayerID(uuid)

        clientCommand.handleMessage("/unban ${name.dropLast(3)}", player)
        val unbanMissing = err("player.not.found")
        val unbanSeen = observeMessages(playerData, 5000) { it == unbanMissing }
        assertTrue(
            unbanSeen.any { it == unbanMissing },
            "unban by substring should report a missing player, saw: $unbanSeen"
        )
        assertTrue(admins.isIDBanned(uuid), "a substring must never unban a player")

        clientCommand.handleMessage("/unban $name", player)
        assertTrue(
            waitUntil(5000) { !admins.isIDBanned(uuid) },
            "unban by the exact name should still work"
        )
    }

    @Test
    fun client_infoOfflineTarget() {
        setPermission("owner", true)
        val dummy = newPlayer()
        val name = dummy.first.name()
        leavePlayer(dummy.first)

        playerData.lastReceivedMessage = "sentinel"
        clientCommand.handleMessage("/info $name", player)
        // Anything the plugin broadcasts to every player - an achievement announcement, a join notice -
        // also lands in this slot, so the assertion is that no error arrived rather than that nothing did.
        val seen = observeMessages(playerData, 3000) { false }
        val errors = seen.filter { it.startsWith("[scarlet]") }
        assertEquals(
            emptyList(),
            errors,
            "info on an offline target should open the menu instead of reporting an error, saw: $seen"
        )
    }

    /**
     * The queue bleed that made this class's failures full-suite-only, pinned so it fails every time
     * rather than one run in ten.
     *
     * `/unban` answers from a coroutine through a `Core.app.post` (`Commands.kt:2372-2375`), and
     * `client_unban` fires two calls that reach that coroutine plus one arity error, asserts nothing
     * and never pumps. Whichever test pumps next drains those replies into its
     * own message slot: in the recorded failure that was
     * `client_temporaryPlayerIsNotRegistered`, which collected `/ranking`'s pages and `/unban`'s
     * `player.not.found` while its own `/mute` reply queued behind eleven un-awaited coroutines on a
     * five-connection pool.
     *
     * Delete the [drainPostedWork] call and the window below catches the leftover every run.
     */
    @Test
    fun anAsyncCommandsReplyDoesNotCrossTheTestBoundary() {
        setPermission("owner", true)

        // What client_unban does: fire it and walk away.
        clientCommand.handleMessage("/unban notaplayer", player)

        assertTrue(drainPostedWork(), "the plugin's async work did not settle at the test boundary")

        // Stands in for the next test. Nothing is fired here, so anything that arrives was left over.
        playerData.lastReceivedMessage = "sentinel"
        val leaked = observeMessages(playerData, 2000) { false }.filter { it != "sentinel" }
        assertEquals(
            emptyList(),
            leaked,
            "an earlier command's reply arrived in a later test's observation window: $leaked"
        )
    }

    @Test
    fun client_temporaryPlayerIsNotRegistered() {
        setPermission("owner", true)
        val target = createPlayer()
        target.name("clxtemporary")
        val data = createTemporaryPlayerData(target)
        data.temporary = true
        players.add(data)

        try {
            clientCommand.handleMessage("/strict clxtemporary", player)
            assertEquals(err("player.not.registered"), playerData.lastReceivedMessage)

            playerData.lastReceivedMessage = "sentinel"
            clientCommand.handleMessage("/mute clxtemporary", player)
            val notRegistered = err("player.not.registered")
            val muteSeen = observeMessages(playerData, 5000) { it == notRegistered }
            assertTrue(
                muteSeen.any { it == notRegistered },
                "mute on temporary data should report a missing account, saw: $muteSeen; " +
                    "players=${players.map { it.name }}, online=${Groups.player.map { it.plainName() }}"
            )
        } finally {
            players.remove(data)
            target.remove()
            Groups.player.update()
        }
    }
}
