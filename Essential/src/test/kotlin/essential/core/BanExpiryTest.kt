package essential.core

import PluginTest.Companion.drainPostedWork
import PluginTest.Companion.expectingErrors
import PluginTest.Companion.leavePlayer
import PluginTest.Companion.loadGame
import PluginTest.Companion.newPlayer
import PluginTest.Companion.pumpApp
import PluginTest.Companion.serverCommand
import PluginTest.Companion.waitUntil
import essential.common.database.data.getPlayerData
import essential.common.pluginData
import essential.common.systemTimezone
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toLocalDateTime
import mindustry.Vars
import mindustry.gen.Player
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** The end of a temporary ban lives in the player's row, and must go with that ban: not before it, not after. */
class BanExpiryTest {
    private lateinit var player: Player
    private lateinit var uuid: String
    private val admins get() = Vars.netServer.admins

    @BeforeTest
    fun setup() {
        loadGame(true)
        player = newPlayer().first
        uuid = player.uuid()
    }

    @AfterTest
    fun cleanup() {
        runBlocking { TempBan.clearBanExpire(uuid) }
        admins.unbanPlayerIP(player.con.address)
        admins.unbanPlayerID(uuid)
        leavePlayer(player)
        pumpApp()
    }

    private fun fromNow(offset: Duration) = (Clock.System.now() + offset).toLocalDateTime(systemTimezone)
    private fun stored(): LocalDateTime? = runBlocking { getPlayerData(uuid)?.banExpireDate }

    private fun banUntil(expire: LocalDateTime) {
        admins.banPlayerID(uuid)
        // The ban event drops an expiry already in the past, off this thread: it must be done before one is planted
        assertTrue(drainPostedWork())
        assertTrue(bannedRow(), "the ban never reached the shared table")
        runBlocking { TempBan.setBanExpire(uuid, expire) }
        assertEquals(true, stored() != null, "the expiry was not stored")
    }

    private fun bannedRow() =
        runBlocking { essential.common.database.data.checkPlayerBannedByIpOrUuid(uuid, "no-such-address") }

    @Test
    fun unbanningAnAddressForgetsTheExpiryOfItsPlayers() {
        banUntil(fromNow(60.minutes))

        assertTrue(admins.unbanPlayerIP(player.con.address))

        assertFalse(admins.isIDBanned(uuid), "the engine lifts the ban of every record on that address")
        assertTrue(waitUntil(10000) { stored() == null }, "the player would still be refused until the old term ends")
    }

    @Test
    fun unbanningForgetsTheExpiryThoughTheSharedRowCannotBeDeleted() {
        banUntil(fromNow(60.minutes))
        rename("player_banned", "player_banned_away")
        try {
            expectingErrors("Unhandled exception in a background coroutine", "player_banned", "PLAYER_BANNED") {
                admins.unbanPlayerID(uuid)
                assertTrue(waitUntil(10000) { stored() == null }, "a failed delete kept the expiry")
                waitUntil(500) { false }
            }
        } finally {
            rename("player_banned_away", "player_banned")
        }
    }

    private fun rename(from: String, to: String) {
        runBlocking { suspendTransaction { exec("ALTER TABLE $from RENAME TO $to") } }
    }

    /** The sweep has chosen the ban but not lifted it yet: an unban by a person must not pass for the sweep's own. */
    @Test
    fun aPersonsUnbanDuringTheSweepForgetsTheExpiry() {
        banUntil(fromNow((-1).minutes))
        runBlocking { TempBan.tick() }

        assertTrue(admins.unbanPlayerID(uuid))

        // No frame passes in between: the sweep's own turn, once it runs, would hide the mistake
        val deadline = System.currentTimeMillis() + 5000
        while (stored() != null && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertEquals(null, stored(), "a later permanent ban would be lifted by the old expiry")
    }

    @Test
    fun aBanExtendedDuringTheSweepIsNotLifted() {
        banUntil(fromNow((-1).minutes))
        runBlocking {
            TempBan.tick()
            TempBan.setBanExpire(uuid, fromNow(60.minutes))
        }
        pumpApp()
        assertTrue(admins.isIDBanned(uuid), "the sweep lifted a ban whose term had just been extended")
    }

    /** The sweep leaves the past expiry in the row for the other servers, so the next ban has to drop it. */
    @Test
    fun aPermanentBanAfterATemporaryOneStays() {
        banUntil(fromNow((-1).minutes))
        runBlocking { TempBan.tick() }
        pumpApp()
        assertFalse(admins.isIDBanned(uuid), "the temporary ban is over, or this test proves nothing")

        admins.banPlayerID(uuid)
        waitUntil(5000) { stored() == null }
        runBlocking { TempBan.tick() }
        pumpApp()

        assertTrue(admins.isIDBanned(uuid), "the sweep lifted a permanent ban by the expiry of an earlier one")
    }

    /** `tempban` fires the same ban event and stores its expiry beside it: either write may reach the row first. */
    @Test
    fun aNewTemporaryBanKeepsItsOwnExpiryInEitherOrder() {
        for (expiryFirst in listOf(true, false)) {
            banUntil(fromNow((-1).minutes))
            runBlocking { TempBan.tick() }
            pumpApp()
            assertFalse(admins.isIDBanned(uuid), "the earlier ban is over, or this test proves nothing")
            assertTrue(waitUntil(10000) { !bannedRow() }, "the earlier ban's row is still there")

            val expire = fromNow(60.minutes)
            if (expiryFirst) runBlocking { TempBan.setBanExpire(uuid, expire) }
            admins.banPlayerID(uuid)
            if (!expiryFirst) runBlocking { TempBan.setBanExpire(uuid, expire) }
            assertTrue(drainPostedWork())
            runBlocking { TempBan.tick() }
            pumpApp()

            assertTrue(stored()?.let { it > fromNow(50.minutes) } == true, "expiry first: $expiryFirst, stored ${stored()}")
            assertTrue(admins.isIDBanned(uuid), "expiry first: $expiryFirst")
            admins.unbanPlayerID(uuid)
            assertTrue(waitUntil(10000) { stored() == null && !bannedRow() })
        }
    }

    /** The Discord bot's temporary ban is the ban with its term, then a ban of each address the player has used. */
    @Test
    fun anAddressBanKeepsTheTermOfARunningTemporaryBan() {
        banUntil(fromNow(60.minutes))
        assertTrue(admins.banPlayerIP(player.con.address))
        assertFalse(waitUntil(1000) { stored() == null }, "the temporary ban became permanent, and other servers would let the player in")
    }

    @Test
    fun anAddressBanAfterATemporaryBanStays() {
        banUntil(fromNow((-1).minutes))
        // The sweep has chosen the old ban and not lifted it when the address is banned
        runBlocking { TempBan.tick() }
        assertTrue(admins.banPlayerIP(player.con.address))
        pumpApp()
        waitUntil(5000) { stored() == null }
        runBlocking { TempBan.tick() }
        pumpApp()

        assertTrue(admins.isIPBanned(player.con.address), "the sweep lifted an address ban by the expiry of an earlier ban")
        assertTrue(admins.isIDBanned(uuid))
    }

    /** Another server that holds its own ban lifts it by this date. */
    @Test
    fun unbanningAnAddressLeavesAPastExpiry() {
        banUntil(fromNow((-1).minutes))
        assertTrue(admins.banPlayerIP(player.con.address))
        assertTrue(waitUntil(10000) { stored() == null }, "the address ban drops the old expiry first")
        runBlocking { TempBan.setBanExpire(uuid, fromNow((-1).minutes)) }
        assertTrue(admins.unbanPlayerIP(player.con.address))
        assertFalse(waitUntil(1000) { stored() == null })
    }

    @Test
    fun aTemporaryBanEndsThoughTheDatabaseIsDown() {
        admins.banPlayerID(uuid)
        assertTrue(drainPostedWork())
        pluginData.data.tempBans[uuid] = fromNow((-1).minutes).toString()
        rename("players", "players_away")
        rename("plugin_data", "plugin_data_away")
        try {
            expectingErrors("temp ban", "plugin_data", "PLUGIN_DATA", "players", "PLAYERS") {
                runBlocking { TempBan.tick() }
                pumpApp()
                assertFalse(admins.isIDBanned(uuid), "the ban was forgotten without being lifted")
                waitUntil(500) { false }
            }
        } finally {
            rename("plugin_data_away", "plugin_data")
            rename("players_away", "players")
        }
    }

    @Test
    fun aTemporaryBanNeedsAtLeastAMinute() {
        for (minutes in listOf("0", "-5")) {
            serverCommand.handleMessage("tempban $uuid $minutes")
            assertFalse(admins.isIDBanned(uuid), "tempban $minutes")
        }
    }
}
