package essential.core

import PluginTest.Companion.clientCommand
import PluginTest.Companion.createPlayer
import PluginTest.Companion.joinPlayer
import PluginTest.Companion.leavePlayer
import PluginTest.Companion.loadGame
import PluginTest.Companion.newPlayer
import PluginTest.Companion.pumpApp
import PluginTest.Companion.serverCommand
import PluginTest.Companion.setPermission
import PluginTest.Companion.waitUntil
import arc.Core
import essential.common.PermissionTuning
import essential.common.database.data.PlayerData
import essential.common.database.data.createTemporaryPlayerData
import essential.common.database.data.getPlayerData
import essential.common.database.runFlywayMigration
import essential.common.database.table.PlayerBannedTable
import essential.common.permission.AdminTrust
import essential.common.permission.Permission
import essential.common.database.table.PlayerTable
import essential.common.database.thisServerId
import essential.common.rootPath
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import mindustry.Vars
import mindustry.gen.Player
import mindustry.net.NetConnection
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.UpdateStatement
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.update
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** One confirm trusts an IP on every server; nothing else creates trust, and a demotion ends it. */
class AdminTrustTest {
    companion object {
        private var done = false
    }

    @BeforeTest
    fun setup() {
        if (!done) {
            loadGame(true)
            done = true
        }
    }

    /** A session of [uuid] from [ip] on device [usid]; another server sees the same IP and another usid. */
    private fun join(uuid: String, usid: String, ip: String): Pair<Player, PlayerData> {
        val p = createPlayer()
        p.con = object : NetConnection(ip) {
            override fun send(`object`: Any?, reliable: Boolean) = Unit
            override fun close() = Unit
        }
        p.con.uuid = uuid
        p.con.usid = usid
        return p to joinPlayer(p)
    }

    private fun freshUuid() = "t" + UUID.randomUUID().toString().replace("-", "").take(23)

    /** What another server knows of [uuid]: nothing local, only the shared row. */
    private fun forgetThisServer(uuid: String) {
        Core.settings.remove("essential-device-$uuid")
        Vars.netServer.admins.unAdminPlayer(uuid)
    }

    private fun storedTrust(uuid: String): String? = runBlocking { getPlayerData(uuid) }?.adminTrust

    @Test
    fun theTrustListIsCappedAndExpires() {
        val now = 100L * 86_400_000L
        var stored: String? = null
        for (i in 1..5) stored = AdminTrust.with(stored, "10.0.0.$i", "test", now + i)
        assertEquals(listOf("10.0.0.3", "10.0.0.4", "10.0.0.5"), AdminTrust.read(stored, now + 6).map { it.ip })
        val later = now + PermissionTuning.TRUST_TTL_DAYS * 86_400_000L + 10
        assertTrue(AdminTrust.read(stored, later).isEmpty(), "past the TTL nothing is trusted")
        assertTrue(AdminTrust.read("not json", now).isEmpty())
    }

    @Test
    fun aConfirmMakesThePlayerAdminOnAnotherServerFromTheSameIp() {
        val ip = "198.51.100.21"
        val (owner, _) = join(freshUuid(), "deviceOnA", ip)
        val uuid = owner.uuid()
        setPermission(owner, "owner", false)
        assertTrue(waitUntil(10000) { storedTrust(uuid)?.contains(ip) == true }, "setperm on an online player trusts their IP")
        leavePlayer(owner)

        forgetThisServer(uuid)
        val (back, backData) = join(uuid, "deviceOnB", ip)
        try {
            assertEquals("deviceOnB", Permission.boundDevice(uuid), "the trusted IP binds this server's device")
            assertTrue(back.admin())
            assertTrue(Permission.check(backData, "js"), "with the owner's nodes")
        } finally {
            leavePlayer(back)
        }
    }

    @Test
    fun anImpostorFromAnotherIpIsHeldBackAndPlaysAsAnOrdinaryPlayer() {
        val (owner, _) = join(freshUuid(), "realDevice", "198.51.100.22")
        val uuid = owner.uuid()
        setPermission(owner, "owner", false)
        leavePlayer(owner)

        forgetThisServer(uuid)
        val (impostor, data) = join(uuid, "copiedUuid", "203.0.113.99")
        try {
            assertTrue(Permission.heldBack(uuid))
            assertNull(Permission.boundDevice(uuid), "an unvisited server binds nothing on first use")
            assertFalse(impostor.admin())
            assertEquals(Permission.default, Permission.effectiveGroup(data))
            assertFalse(Permission.check(data, "js"))
            assertTrue(Permission.check(data, "help"), "but plays with the default group's nodes")
            assertEquals("owner", data.permission, "the shared row is untouched")
        } finally {
            leavePlayer(impostor)
        }
    }

    @Test
    fun anImpostorCannotSetTheOwnersPassword() {
        val (owner, _) = join(freshUuid(), "realDevice", "198.51.100.40")
        val uuid = owner.uuid()
        setPermission(owner, "owner", false)
        leavePlayer(owner)

        forgetThisServer(uuid)
        val before = Permission.default
        // With accounts on, the default group holds changepw.
        Permission.setAuthDefault("user")
        val (impostor, data) = join(uuid, "copiedUuid", "203.0.113.97")
        try {
            assertTrue(Permission.heldBack(uuid))
            assertTrue(Permission.check(data, "changepw"), "otherwise the refusal proves nothing")
            clientCommand.handleMessage("/changepw pass pass", impostor)
            assertFalse(waitUntil(3000) { runBlocking { getPlayerData(uuid) }?.accountPW != null })
        } finally {
            leavePlayer(impostor)
            Permission.setAuthDefault(before)
        }
    }

    /** An offline promotion trusts nothing: the next join is held back until somebody confirms it. */
    @Test
    fun anOfflinePromotionBindsNothingOnFirstUse() {
        val (target, _) = newPlayer()
        val uuid = target.uuid()
        val usid = target.usid()
        leavePlayer(target)
        serverCommand.handleMessage("setperm $uuid admin")
        assertTrue(waitUntil(10000) { runBlocking { getPlayerData(uuid)?.permission } == "admin" })

        val (back, data) = join(uuid, usid, "198.51.100.23")
        try {
            assertNull(Permission.boundDevice(uuid), "no trust on first use")
            assertFalse(back.admin())
            assertEquals(Permission.default, Permission.effectiveGroup(data))

            assertNull(PluginTest.confirmFromDiscord(back), "it completes once the row took the trust")
            assertTrue(back.admin(), "the Discord confirm binds this session")
            assertEquals("admin", Permission.effectiveGroup(data))
            assertTrue(storedTrust(uuid)?.contains("198.51.100.23") == true, "and trusts its IP fleet-wide")
        } finally {
            leavePlayer(back)
        }
    }

    @Test
    fun aDemotionClearsTheTrustAndTheBinding() {
        val ip = "198.51.100.24"
        val (admin, data) = join(freshUuid(), "adminDevice", ip)
        val uuid = admin.uuid()
        try {
            setPermission(admin, "admin", false)
            assertTrue(waitUntil(10000) { storedTrust(uuid) != null })
            setPermission(admin, "user", false)
            assertNull(data.adminTrust)
            assertNull(Permission.boundDevice(uuid))
            assertFalse(Vars.netServer.admins.getInfo(uuid).admin)
            assertTrue(waitUntil(10000) { runBlocking { getPlayerData(uuid) }?.let { it.permission == "user" && it.adminTrust == null } == true })
        } finally {
            leavePlayer(admin)
        }

        forgetThisServer(uuid)
        serverCommand.handleMessage("setperm $uuid admin")
        assertTrue(waitUntil(10000) { runBlocking { getPlayerData(uuid)?.permission } == "admin" })
        val (back, _) = join(uuid, "adminDevice2", ip)
        try {
            assertFalse(back.admin(), "the old IP is no longer trusted after the demotion")
        } finally {
            leavePlayer(back)
        }
    }

    /**
     * A save of the row from this server's copy never writes trust back: the join's re-stamp went to
     * the row on its own, so a demotion made elsewhere afterwards stays a demotion.
     */
    @Test
    fun aRowSaveDoesNotWriteBackTrustClearedElsewhere() {
        val ip = "198.51.100.28"
        val (first, _) = join(freshUuid(), "deviceA", ip)
        val uuid = first.uuid()
        setPermission(first, "admin", false)
        assertTrue(waitUntil(10000) { storedTrust(uuid) != null })
        leavePlayer(first)

        val (back, data) = join(uuid, "deviceA", ip)
        try {
            assertTrue(back.admin())
            assertTrue(waitUntil(10000) { storedTrust(uuid) == data.adminTrust }, "the join's re-stamp is written by itself")

            val elsewhere = runBlocking { getPlayerData(uuid) }!!
            elsewhere.permission = "user"
            elsewhere.adminTrust = null
            runBlocking { elsewhere.update() }

            data.exp += 1
            assertTrue(runBlocking { data.update() })
            val row = runBlocking { getPlayerData(uuid) }!!
            assertNull(row.adminTrust, "the save from the stale copy left the cleared trust alone")
            assertEquals("user", row.permission)
        } finally {
            leavePlayer(back)
        }
    }

    /** ServerAdminer's offline adminAdd and adminRemove write the shared row and say when it landed. */
    @Test
    fun storeGroupWritesTheSharedRow() {
        val (owner, _) = newPlayer()
        val ownerUuid = owner.uuid()
        setPermission(owner, "owner", false)
        leavePlayer(owner)
        assertTrue(waitUntil(10000) { runBlocking { getPlayerData(ownerUuid)?.permission } == "owner" })
        assertTrue(Permission.storeGroup(ownerUuid, "admin", true).get(10, TimeUnit.SECONDS))
        assertEquals("owner", runBlocking { getPlayerData(ownerUuid) }?.permission, "adminAdd leaves an owner an owner")

        val (plain, _) = newPlayer()
        val uuid = plain.uuid()
        leavePlayer(plain)
        assertTrue(Permission.storeGroup(uuid, "admin", true).get(10, TimeUnit.SECONDS))
        assertEquals("admin", runBlocking { getPlayerData(uuid) }?.permission)
        assertTrue(Permission.storeGroup(ownerUuid, "user", false).get(10, TimeUnit.SECONDS))
        val demoted = runBlocking { getPlayerData(ownerUuid) }!!
        assertEquals("user", demoted.permission)
        assertNull(demoted.adminTrust, "adminRemove clears the trust")

        assertFalse(Permission.storeGroup("noSuchUuidAtAll12345", "admin", true).get(10, TimeUnit.SECONDS), "no row is not a success")
    }

    /** A demotion written on another server reaches the session here at the next refresh. */
    @Test
    fun aDemotionElsewhereReachesAnOnlineSessionHere() {
        val (admin, data) = join(freshUuid(), "device", "198.51.100.25")
        val uuid = admin.uuid()
        try {
            setPermission(admin, "admin", false)
            assertTrue(waitUntil(10000) { runBlocking { getPlayerData(uuid) }?.let { it.permission == "admin" && it.adminTrust != null } == true })
            assertTrue(waitUntil(10000) { data.dbSnapshot?.adminTrust != null }, "this server's own save has landed")

            val elsewhere = runBlocking { getPlayerData(uuid) }!!
            elsewhere.permission = "user"
            elsewhere.adminTrust = null
            runBlocking { elsewhere.update() }

            Permission.refresh()
            data.exp += 1 // a live session's fields move while the read is out; the refresh must still find it
            assertTrue(waitUntil(10000) { pumpApp(); data.permission == "user" }, "the shared row's group is adopted")
            assertNull(data.adminTrust)
            assertFalse(admin.admin())
            assertNull(Permission.boundDevice(uuid))
        } finally {
            leavePlayer(admin)
        }
    }

    /** Auth off asks for visitor; a permission.yaml without it falls back to its own default group. */
    @Test
    fun aMissingDefaultGroupFallsBackToTheFileDefault() {
        val mainFile = rootPath.child("permission.yaml")
        val good = mainFile.readString()
        val before = Permission.default
        val (admin, _) = join(freshUuid(), "device", "198.51.100.26")
        val uuid = admin.uuid()
        setPermission(admin, "admin", false)
        leavePlayer(admin)
        try {
            mainFile.writeString(
                "owner:\n  admin: true\n  permission:\n    - all\n" +
                    "admin:\n  inheritance: user\n  admin: true\n  permission:\n    - strict\n" +
                    "user:\n  default: true\n  permission:\n    - rtv\n",
                false
            )
            Permission.load()
            Permission.setAuthDefault("visitor")
            assertEquals("user", Permission.default)

            val (stand, _) = newPlayer()
            try {
                val temporary = createTemporaryPlayerData(stand).also {
                    it.temporary = true
                    it.permission = Permission.default
                }
                assertTrue(Permission.check(temporary, "rtv"), "temporary data plays as an ordinary player")
            } finally {
                leavePlayer(stand)
            }

            forgetThisServer(uuid)
            val (held, heldData) = join(uuid, "otherDevice", "203.0.113.98")
            try {
                assertTrue(Permission.heldBack(uuid))
                assertTrue(Permission.check(heldData, "rtv"), "a held-back session plays as an ordinary player")
                assertFalse(Permission.check(heldData, "strict"))
            } finally {
                leavePlayer(held)
            }
        } finally {
            mainFile.writeString(good, false)
            Permission.load()
            Permission.setAuthDefault(before)
        }
    }

    /** V11 on H2: the boot already ran it, so Flyway is at 11 and the column round-trips. */
    @Test
    fun theH2SchemaCarriesAdminTrust() {
        assertEquals("11", runFlywayMigration("h2", "", "", ""))
        val (target, data) = newPlayer()
        try {
            data.adminTrust = AdminTrust.with(null, "198.51.100.27", "test", System.currentTimeMillis())
            assertTrue(runBlocking { data.update() })
            val stored = assertNotNull(runBlocking { getPlayerData(target.uuid()) })
            assertEquals(listOf("198.51.100.27"), AdminTrust.read(stored.adminTrust, System.currentTimeMillis()).map { it.ip })
        } finally {
            leavePlayer(target)
        }
    }

    private fun claimRow(uuid: String, server: String) = runBlocking {
        suspendTransaction {
            PlayerTable.update({ PlayerTable.uuid eq uuid }) {
                it[PlayerTable.isConnected] = true
                it[PlayerTable.connectedServer] = server
            }
        }
    }

    private fun claimedBy(uuid: String): String? =
        runBlocking { getPlayerData(uuid) }?.takeIf { it.isConnected }?.connectedServer

    /** Another server's join after this one: refused at once, and still refused after this side's refresh. */
    @Test
    fun aJoinElsewhereAfterThisOneRefusesTheConfirm() {
        val (player, data) = join(freshUuid(), "device", "198.51.100.30")
        val uuid = player.uuid()
        try {
            assertTrue(waitUntil(10000) { claimedBy(uuid) == thisServerId }, "every join claims the row")
            claimRow(uuid, "other-server")
            val refused = assertNotNull(PluginTest.confirmFromDiscord(player))
            assertTrue("other-server" in refused, refused)
            assertFalse(player.admin())
            assertEquals("user", data.permission, "the refusal changes no group")
            assertNull(Permission.boundDevice(uuid))

            Permission.refresh()
            assertTrue(waitUntil(10000) { pumpApp(); claimedBy(uuid) == thisServerId }, "the refresh claims the row back")
            assertTrue("other-server" in assertNotNull(PluginTest.confirmFromDiscord(player)), "and remembers the other session")
        } finally {
            leavePlayer(player)
        }
    }

    /** Another server's session before this join: the join sees its claim, and claims over it. */
    @Test
    fun aSessionElsewhereBeforeThisJoinRefusesTheConfirm() {
        val (first, _) = join(freshUuid(), "device", "198.51.100.31")
        val uuid = first.uuid()
        leavePlayer(first)
        claimRow(uuid, "other-server")
        val (back, _) = join(uuid, "device", "198.51.100.31")
        try {
            assertTrue(waitUntil(10000) { claimedBy(uuid) == thisServerId }, "the later join claims the row")
            val refused = assertNotNull(PluginTest.confirmFromDiscord(back))
            assertTrue("other-server" in refused && "reconnect" in refused, refused)
        } finally {
            leavePlayer(back)
        }
    }

    /** A crashed server's claim: claimed over at the join, and a reconnect starts clean. */
    @Test
    fun aStaleClaimGoesWithAReconnect() {
        val (first, _) = join(freshUuid(), "device", "198.51.100.37")
        val uuid = first.uuid()
        leavePlayer(first)
        claimRow(uuid, "crashed-server")
        val (stuck, _) = join(uuid, "device", "198.51.100.37")
        assertNotNull(PluginTest.confirmFromDiscord(stuck), "the stale claim is indistinguishable from a live one")
        leavePlayer(stuck)
        assertNull(claimedBy(uuid), "the leave released this server's own claim")

        val (back, _) = join(uuid, "device", "198.51.100.37")
        try {
            assertNull(PluginTest.confirmFromDiscord(back), "after a reconnect the confirm goes through")
            assertTrue(back.admin())
        } finally {
            leavePlayer(back)
        }
    }

    /** A player who leaves while a refresh's read is out is not claimed back by it. */
    @Test
    fun aRefreshDoesNotClaimAPlayerWhoLeft() {
        val (player, _) = join(freshUuid(), "device", "198.51.100.43")
        val uuid = player.uuid()
        assertTrue(waitUntil(10000) { claimedBy(uuid) == thisServerId })
        claimRow(uuid, "other-server")
        Permission.refresh()
        leavePlayer(player)
        assertFalse(waitUntil(1500) { pumpApp(); claimedBy(uuid) == thisServerId }, "no ghost claim")
        assertEquals("other-server", claimedBy(uuid))
    }

    /** A player warping to another server is no longer this server's, whatever the refresh read. */
    @Test
    fun aRefreshDoesNotClaimAPlayerWarpingAway() {
        val (player, data) = join(freshUuid(), "device", "198.51.100.44")
        val uuid = player.uuid()
        try {
            assertTrue(waitUntil(10000) { claimedBy(uuid) == thisServerId })
            claimRow(uuid, "hub-target")
            Permission.refresh()
            data.isConnected = false // what a warp sets before the client moves
            assertFalse(waitUntil(1500) { pumpApp(); claimedBy(uuid) == thisServerId }, "no ghost claim")
            assertFalse(data.isConnected)
        } finally {
            leavePlayer(player)
        }
    }

    /** A leave here does not clear a claim another server made since. */
    @Test
    fun aLeaveReleasesOnlyThisServersClaim() {
        val (player, _) = join(freshUuid(), "device", "198.51.100.38")
        val uuid = player.uuid()
        assertTrue(waitUntil(10000) { claimedBy(uuid) == thisServerId })
        claimRow(uuid, "other-server")
        leavePlayer(player)
        assertEquals("other-server", claimedBy(uuid))
    }

    /** The group goes to the row before anything is granted; when it does not save, nothing is. */
    @Test
    fun aGroupThatDoesNotSaveGrantsNothing() {
        val (player, data) = join(freshUuid(), "device", "198.51.100.39")
        val uuid = player.uuid()
        try {
            assertTrue(waitUntil(10000) { claimedBy(uuid) == thisServerId })
            runBlocking { suspendTransaction { PlayerTable.deleteWhere { PlayerTable.uuid eq uuid } } }
            val refused = assertNotNull(PluginTest.confirmFromDiscord(player))
            assertTrue("not saved" in refused, refused)
            assertEquals("user", data.permission, "the group is put back")
            assertNull(Permission.boundDevice(uuid))
            assertFalse(player.admin())
        } finally {
            leavePlayer(player)
        }
    }

    /** A database error saving the group is a failed save too: the group goes back and nothing is granted. */
    @Test
    fun aGroupSaveThatThrowsGrantsNothing() {
        val (player, data) = join(freshUuid(), "device", "198.51.100.45")
        val uuid = player.uuid()
        val name = data.name
        try {
            data.name = "x".repeat(300) // longer than players.name holds, so the row save throws
            val refused = assertNotNull(PluginTest.confirmFromDiscord(player))
            assertTrue("not saved" in refused, refused)
            assertEquals("user", data.permission, "the group is put back")
            assertNull(Permission.boundDevice(uuid))
            assertFalse(player.admin())
        } finally {
            data.name = name
            leavePlayer(player)
        }
    }
    /** An undo only restores while the group is still the one it set, and confirms only the same device. */
    @Test
    fun anUndoChecksTheGroupAndTheDevice() {
        val (player, data) = join(freshUuid(), "device", "198.51.100.40")
        val uuid = player.uuid()
        try {
            setPermission(player, "owner", false)
            assertFalse(Undo.permission(uuid, "user", false, "admin"), "the group was changed again since")
            assertEquals("owner", data.permission)

            setPermission(player, "user", false)
            assertTrue(Undo.permission(uuid, "admin", false, "user", "anotherDevice"))
            assertEquals("admin", data.permission)
            assertNull(Permission.boundDevice(uuid), "a different device is not confirmed by the undo")
            assertFalse(player.admin())
        } finally {
            leavePlayer(player)
        }
    }

    /** ServerAdminer's admins action lists the admin-level groups from the shared rows. */
    @Test
    fun theAdminListComesFromTheGroups() {
        val (owner, _) = join(freshUuid(), "device", "198.51.100.41")
        val (plain, _) = join(freshUuid(), "device", "198.51.100.42")
        try {
            setPermission(owner, "owner", false)
            assertTrue(waitUntil(10000) { runBlocking { getPlayerData(owner.uuid())?.permission } == "owner" })
            val listed = Permission.adminLevelPlayers().get(10, TimeUnit.SECONDS)
            assertEquals("owner", listed.find { it["uuid"] == owner.uuid() }?.get("group"))
            assertNull(listed.find { it["uuid"] == plain.uuid() })
        } finally {
            leavePlayer(owner)
            leavePlayer(plain)
        }
    }

    /** The person confirming sees who it is about: server, player, IP - marked when new - and group. */
    @Test
    fun theConfirmNamesTheSessionAndANewIp() {
        val (player, _) = join(freshUuid(), "device", "198.51.100.32")
        try {
            val before = assertNotNull(Permission.describeSession(player.uuid()))
            assertTrue("198.51.100.32 NEW IP (not trusted before)" in before, before)
            assertTrue("group user" in before && player.plainName() in before, before)
            assertNull(PluginTest.confirmFromDiscord(player))
            val after = assertNotNull(Permission.describeSession(player.uuid()))
            assertFalse("NEW IP" in after, after)
            assertTrue("group admin" in after, after)
        } finally {
            leavePlayer(player)
        }
    }

    /** A held-back owner still ranks as the owner: an admin here cannot act on that account. */
    @Test
    fun aTargetRanksByItsStoredGroup() {
        val (owner, _) = join(freshUuid(), "realDevice", "198.51.100.33")
        val uuid = owner.uuid()
        val (admin, adminData) = join(freshUuid(), "adminDevice", "198.51.100.34")
        setPermission(owner, "owner", false)
        setPermission(admin, "admin", false)
        leavePlayer(owner)
        val (impostor, impostorData) = join(uuid, "copied", "203.0.113.97")
        try {
            assertTrue(Permission.heldBack(uuid))
            assertFalse(Permission.outranks(adminData, impostorData), "held back, but still the owner's account")
            PluginTest.clientCommand.handleMessage("/setperm $uuid user", admin)
            assertEquals("owner", impostorData.permission)
        } finally {
            leavePlayer(impostor)
            leavePlayer(admin)
        }
    }

    /** Bindings and vanilla flags from before fleet-wide trust go once, and only once. */
    @Test
    fun theOldBindingsAreDroppedOnce() {
        val admins = Vars.netServer.admins
        val settings = Core.settings
        try {
            settings.remove("essential-trust-reset")
            settings.put("essential-device-oldTofuUuid", "someDevice")
            admins.adminPlayer("oldVanillaUuid", "someDevice")
            Permission.dropTofuBindings()
            assertFalse(settings.has("essential-device-oldTofuUuid"))
            assertFalse(admins.getInfo("oldVanillaUuid").admin)

            settings.put("essential-device-oldTofuUuid", "someDevice")
            Permission.dropTofuBindings()
            assertTrue(settings.has("essential-device-oldTofuUuid"), "a binding grant makes later is kept")
        } finally {
            settings.remove("essential-device-oldTofuUuid")
        }
    }

    /** Undoing the demotion of an admin online here gives them back their rights, not a held-back session. */
    @Test
    fun undoingADemotionConfirmsTheOnlineSession() {
        val (admin, data) = join(freshUuid(), "device", "198.51.100.35")
        val uuid = admin.uuid()
        try {
            setPermission(admin, "admin", false)
            setPermission(admin, "user", false)
            assertNull(Permission.boundDevice(uuid))
            assertNotNull(Undo.take(Undo.CONSOLE, null)).revert(uuid)
            assertEquals("admin", data.permission)
            assertEquals(admin.usid(), Permission.boundDevice(uuid))
            assertTrue(admin.admin())
            assertFalse(Permission.heldBack(uuid))
        } finally {
            leavePlayer(admin)
        }
    }

    /** A reload rewrites only the offline rows whose entry changed, and sees an entry another server dropped. */
    @Test
    fun aReloadAppliesOnlyWhatChanged() {
        val userFile = rootPath.child("permission_user.yaml")
        val good = userFile.readString()
        val (offline, _) = newPlayer()
        val offlineUuid = offline.uuid()
        leavePlayer(offline)
        val (online, onlineData) = join(freshUuid(), "device", "198.51.100.36")
        val onlineUuid = online.uuid()
        try {
            userFile.writeString(good.trimEnd() + "\n$offlineUuid:\n  group: admin\n$onlineUuid:\n  group: user\n  admin: true\n", false)
            Permission.load()
            pumpApp()
            assertTrue(waitUntil(10000) { runBlocking { getPlayerData(offlineUuid)?.permission } == "admin" })
            assertNull(PluginTest.confirmFromDiscord(online, "user"), "the file's admin flag, confirmed here")
            assertTrue(online.admin())

            val row = runBlocking { getPlayerData(offlineUuid) }!!
            row.permission = "user"
            runBlocking { row.update() }
            Permission.load()
            pumpApp()
            Thread.sleep(500)
            assertEquals("user", runBlocking { getPlayerData(offlineUuid)?.permission }, "an unchanged entry is not rewritten")

            // Another server drops the online player's entry; this one then writes the file itself.
            Thread.sleep(20)
            userFile.writeString(good.trimEnd() + "\n$offlineUuid:\n  group: admin\n", false)
            Permission.setGroup(offlineUuid, "admin")
            assertEquals(online.usid(), Permission.boundDevice(onlineUuid), "re-read, not applied yet")
            Permission.refresh()
            assertTrue(waitUntil(10000) { pumpApp(); Permission.boundDevice(onlineUuid) == null }, "the dropped entry is a demotion")
            assertFalse(online.admin())
            assertNull(onlineData.adminTrust)
        } finally {
            userFile.writeString(good, false)
            Permission.load()
            pumpApp()
            leavePlayer(online)
        }
    }

    // Permission.standing: what a game without this plugin is told.

    private fun standing(uuid: String, ip: String?) = Permission.standing(uuid, ip).get(10, TimeUnit.SECONDS)

    private fun admin(uuid: String, ip: String?) = standing(uuid, ip).getValue("admin")

    private fun banned(uuid: String, ip: String?) = standing(uuid, ip).getValue("banned")

    private fun rowGroup(uuid: String): String? = runBlocking { getPlayerData(uuid) }?.permission

    private fun setRow(uuid: String, body: PlayerTable.(UpdateStatement) -> Unit) {
        runBlocking { suspendTransaction { PlayerTable.update({ PlayerTable.uuid eq uuid }, body = body) } }
    }

    private fun trustOf(ip: String, at: Long = System.currentTimeMillis()) = AdminTrust.with(null, ip, "test", at)

    /** The uuid of an ordinary player who has a row and is gone. */
    private fun plainRow(): String {
        val (player, _) = newPlayer()
        leavePlayer(player)
        return player.uuid()
    }

    /** An offline admin whose row trusts [trusted], last recognised here from [seen], which it does not. */
    private fun adminSeenFrom(trusted: String, seen: String): String {
        val (first, _) = join(freshUuid(), "device", trusted)
        val uuid = first.uuid()
        setPermission(first, "admin", false)
        assertTrue(waitUntil(10000) { storedTrust(uuid)?.contains(trusted) == true })
        leavePlayer(first)
        val (again, _) = join(uuid, "device", seen)
        leavePlayer(again)
        assertTrue(waitUntil(10000) { rowGroup(uuid) == "admin" })
        assertTrue(admin(uuid, trusted) && admin(uuid, seen), "otherwise a refusal proves nothing")
        assertFalse(seen in storedTrust(uuid).orEmpty(), "a join adds no trust")
        return uuid
    }

    /** Demoted by [demote], then given the group back by [restore] with no confirm: no IP counts. */
    private fun assertDemotionEndsStanding(uuid: String, ips: List<String>, demote: () -> Unit, restore: () -> Unit) {
        demote()
        assertTrue(waitUntil(10000) { rowGroup(uuid) == "user" && storedTrust(uuid) == null }, "demoted")
        ips.forEach { assertFalse(admin(uuid, it), "demoted, from $it") }
        restore()
        assertTrue(waitUntil(10000) { rowGroup(uuid) == "admin" })
        ips.forEach { assertFalse(admin(uuid, it), "given back without a confirm, from $it") }
    }

    @Test
    fun standingRefusesTheSameUuidFromAnotherIp() {
        val uuid = adminSeenFrom("198.51.100.50", "198.51.100.51")
        assertFalse(admin(uuid, "203.0.113.50"))
        assertFalse(admin(uuid, null))
        assertFalse(admin(uuid, ""))
    }

    @Test
    fun aHeldBackSessionNeverFillsTheRememberedIp() {
        val uuid = adminSeenFrom("198.51.100.52", "198.51.100.53")
        val (impostor, _) = join(uuid, "copiedUuid", "203.0.113.52")
        try {
            assertTrue(Permission.heldBack(uuid))
            assertFalse(admin(uuid, "203.0.113.52"))
            assertTrue(admin(uuid, "198.51.100.53"), "the real session's IP is still the remembered one")
        } finally {
            leavePlayer(impostor)
        }
        assertFalse(admin(uuid, "203.0.113.52"))
    }

    @Test
    fun aHeldBackSessionFromTheRememberedIpForgetsIt() {
        val uuid = adminSeenFrom("198.51.100.90", "198.51.100.91")
        val (impostor, _) = join(uuid, "copiedUuid", "198.51.100.91")
        try {
            assertTrue(Permission.heldBack(uuid))
            assertFalse(admin(uuid, "198.51.100.91"))
            assertTrue(admin(uuid, "198.51.100.90"), "the trusted IP is not touched")
        } finally {
            leavePlayer(impostor)
        }
    }

    @Test
    fun aConfirmOnANewDeviceForgetsTheOldDevicesIp() {
        val uuid = adminSeenFrom("198.51.100.92", "198.51.100.93")
        val (next, _) = join(uuid, "newDevice", "198.51.100.94")
        try {
            assertNull(PluginTest.confirmFromDiscord(next))
            assertTrue(admin(uuid, "198.51.100.94"))
            assertFalse(admin(uuid, "198.51.100.93"))
        } finally {
            leavePlayer(next)
        }
    }

    @Test
    fun aConfirmElsewhereAfterADemotionDoesNotReviveTheRememberedIp() {
        val uuid = adminSeenFrom("198.51.100.95", "198.51.100.96")
        setRow(uuid) { it[permission] = "user"; it[adminTrust] = null }
        setRow(uuid) { it[permission] = "admin"; it[adminTrust] = trustOf("198.51.100.97") }
        assertTrue(admin(uuid, "198.51.100.97"))
        assertFalse(admin(uuid, "198.51.100.96"))
    }

    @Test
    fun theRememberedIpLastsADay() {
        val uuid = adminSeenFrom("198.51.100.98", "198.51.100.99")
        Permission.recognisedIp.computeIfPresent(uuid) { _, seen -> seen.copy(at = seen.at - 86_400_000L) }
        assertFalse(admin(uuid, "198.51.100.99"))
        assertTrue(admin(uuid, "198.51.100.98"), "a trusted IP keeps its 30 days")
    }

    /** Their provider changed the address and the device keeps them admin here: a match must not say otherwise. */
    @Test
    fun anExpiredTrustStillVouchesForTheRememberedIp() {
        val uuid = adminSeenFrom("198.51.100.101", "198.51.100.102")
        val old = System.currentTimeMillis() - (PermissionTuning.TRUST_TTL_DAYS + 1) * 86_400_000L
        setRow(uuid) { it[adminTrust] = trustOf("198.51.100.101", old) }
        leavePlayer(join(uuid, "device", "198.51.100.103").first)
        assertTrue(admin(uuid, "198.51.100.103"))
        assertFalse(admin(uuid, "198.51.100.101"), "expired")
        setRow(uuid) { it[adminTrust] = null }
        assertFalse(admin(uuid, "198.51.100.103"), "revoked")
    }

    /**
     * An online admin whose copy of the row shows no trust while the row has some (stamped by another server
     * since the last read): the revoke skips its own write, so the write of the group has to empty it.
     */
    private fun demoteWithAStaleCopy(ip: String, demote: (String) -> Unit) {
        val (player, data) = join(freshUuid(), "device", ip)
        val uuid = player.uuid()
        try {
            setPermission(player, "admin", false)
            assertTrue(waitUntil(10000) { storedTrust(uuid) != null && data.dbSnapshot?.permission == "admin" })
            data.adminTrust = null
            data.dbSnapshot?.adminTrust = null
            demote(uuid)
            assertTrue(waitUntil(10000) { rowGroup(uuid) == "user" })
            assertNull(storedTrust(uuid), "a demoted row keeps no trust")
        } finally {
            leavePlayer(player)
        }
    }

    @Test
    fun setpermEmptiesTheTrustWithTheGroup() {
        demoteWithAStaleCopy("198.51.100.100") { serverCommand.handleMessage("setperm $it user") }
    }

    @Test
    fun adminRemoveEmptiesTheTrustWithTheGroup() {
        demoteWithAStaleCopy("198.51.100.101") {
            assertTrue(Permission.storeGroup(it, "user", false).get(10, TimeUnit.SECONDS))
        }
    }

    @Test
    fun aDemotionBySetpermEndsStanding() {
        val ips = listOf("198.51.100.54", "198.51.100.55")
        val uuid = adminSeenFrom(ips[0], ips[1])
        assertDemotionEndsStanding(uuid, ips,
            { serverCommand.handleMessage("setperm $uuid user") },
            { serverCommand.handleMessage("setperm $uuid admin") })
        setRow(uuid) { it[adminTrust] = trustOf("198.51.100.56") }
        assertFalse(admin(uuid, ips[1]), "the remembered IP was forgotten, a later confirm does not revive it")
    }

    @Test
    fun aDemotionByAdminRemoveEndsStanding() {
        val ips = listOf("198.51.100.57", "198.51.100.58")
        val uuid = adminSeenFrom(ips[0], ips[1])
        assertDemotionEndsStanding(uuid, ips,
            { assertTrue(Permission.storeGroup(uuid, "user", false).get(10, TimeUnit.SECONDS)) },
            { assertTrue(Permission.storeGroup(uuid, "admin", true).get(10, TimeUnit.SECONDS)) })
        setRow(uuid) { it[adminTrust] = trustOf("198.51.100.59") }
        assertFalse(admin(uuid, ips[1]), "the remembered IP was forgotten")
    }

    @Test
    fun aDemotionByTheFileEndsStanding() {
        val userFile = rootPath.child("permission_user.yaml")
        val good = userFile.readString()
        val ips = listOf("198.51.100.60", "198.51.100.61")
        val uuid = adminSeenFrom(ips[0], ips[1])
        fun entry(group: String) {
            userFile.writeString(good.trimEnd() + "\n$uuid:\n  group: $group\n", false)
            Permission.load()
            pumpApp()
        }
        try {
            assertDemotionEndsStanding(uuid, ips, { entry("user") }, { entry("admin") })
            setRow(uuid) { it[adminTrust] = trustOf("198.51.100.62") }
            assertFalse(admin(uuid, ips[1]), "the remembered IP was forgotten")
        } finally {
            userFile.writeString(good, false)
            Permission.load()
            pumpApp()
        }
    }

    /** What another server's demotion leaves: this one's binding and memory never hear of it. */
    @Test
    fun aDemotionOnTheRowElsewhereEndsStanding() {
        val ips = listOf("198.51.100.63", "198.51.100.64")
        val uuid = adminSeenFrom(ips[0], ips[1])
        // No question between the two writes: a demotion nobody here saw still counts.
        setRow(uuid) { it[permission] = "user"; it[adminTrust] = null }
        ips.forEach { assertFalse(admin(uuid, it)) }
        setRow(uuid) { it[permission] = "admin" }
        ips.forEach { assertFalse(admin(uuid, it), "given back without a confirm, from $it") }
    }

    @Test
    fun expiredTrustGivesNoStanding() {
        val uuid = plainRow()
        val ip = "198.51.100.65"
        val old = System.currentTimeMillis() - (PermissionTuning.TRUST_TTL_DAYS + 1) * 86_400_000L
        setRow(uuid) { it[permission] = "admin"; it[adminTrust] = trustOf(ip, old) }
        assertFalse(admin(uuid, ip))
        setRow(uuid) { it[adminTrust] = trustOf(ip) }
        assertTrue(admin(uuid, ip))
    }

    @Test
    fun theFileEntrysGroupWinsInStanding() {
        val userFile = rootPath.child("permission_user.yaml")
        val good = userFile.readString()
        val ip = "198.51.100.66"
        val demoted = plainRow()
        val promoted = plainRow()
        setRow(demoted) { it[permission] = "admin" }
        try {
            userFile.writeString(good.trimEnd() + "\n$demoted:\n  group: user\n$promoted:\n  group: admin\n", false)
            Permission.load()
            pumpApp()
            assertTrue(waitUntil(10000) { rowGroup(demoted) == "user" && rowGroup(promoted) == "admin" })
            // The rows now say the opposite of the entries.
            setRow(demoted) { it[permission] = "admin"; it[adminTrust] = trustOf(ip) }
            setRow(promoted) { it[permission] = "user"; it[adminTrust] = trustOf(ip) }
            assertFalse(admin(demoted, ip))
            assertTrue(admin(promoted, ip))
        } finally {
            userFile.writeString(good, false)
            Permission.load()
            pumpApp()
        }
    }

    /** What a join gets when the row cannot be read, for a session that never went through the join. */
    private fun temporarySession(uuid: String, usid: String, ip: String): PlayerData {
        val player = createPlayer()
        player.con = object : NetConnection(ip) {
            override fun send(`object`: Any?, reliable: Boolean) = Unit
            override fun close() = Unit
        }
        player.con.uuid = uuid
        player.con.usid = usid
        return createTemporaryPlayerData(player).also { it.temporary = true; it.permission = "admin" }
    }

    @Test
    fun aHeldBackSessionWithoutItsRowForgetsTheRememberedIpToo() {
        val uuid = adminSeenFrom("198.51.100.102", "198.51.100.103")
        Permission.recognise(temporarySession(uuid, "copiedUuid", "198.51.100.103"))
        assertFalse(admin(uuid, "198.51.100.103"))
    }

    @Test
    fun temporaryDataCountsForNothingInStanding() {
        val uuid = adminSeenFrom("198.51.100.67", "198.51.100.68")
        val standIn = temporarySession(uuid, "device", "198.51.100.69")
        Permission.recognise(standIn)
        assertFalse(admin(uuid, "198.51.100.69"), "not remembered from temporary data")
        standIn.temporary = false
        standIn.adminTrust = storedTrust(uuid)
        Permission.recognise(standIn)
        assertTrue(admin(uuid, "198.51.100.69"), "the same session with real data is")

        val (player, data) = join(freshUuid(), "device", "198.51.100.70")
        try {
            data.temporary = true
            data.permission = "admin"
            data.adminTrust = trustOf("198.51.100.70")
            data.chatMuted = true
            data.banExpireDate = LocalDateTime(2999, 1, 1, 0, 0)
            assertEquals(
                mapOf("admin" to false, "muted" to false, "banned" to false),
                standing(player.uuid(), "198.51.100.70")
            )
        } finally {
            leavePlayer(player)
        }
    }

    @Test
    fun standingReportsTheRowsMute() {
        val uuid = plainRow()
        assertEquals(false, standing(uuid, null)["muted"])
        setRow(uuid) { it[chatMuted] = true }
        assertEquals(true, standing(uuid, null)["muted"])
    }

    @Test
    fun aTempBanThatRanOutIsNotBanned() {
        val uuid = plainRow()
        setRow(uuid) { it[isBanned] = true; it[banExpireDate] = LocalDateTime(2000, 1, 1, 0, 0) }
        assertFalse(banned(uuid, "198.51.100.71"))
        setRow(uuid) { it[banExpireDate] = LocalDateTime(2999, 1, 1, 0, 0) }
        assertTrue(banned(uuid, "198.51.100.71"))
        assertTrue(banned(uuid, null))
    }

    @Test
    fun theBanTableCountsByUuidOrIpWhenTheConfigUsesIt() {
        val uuid = freshUuid()
        val other = freshUuid()
        val ip = "198.51.100.72"
        val before = Main.conf
        runBlocking {
            suspendTransaction {
                PlayerBannedTable.insert {
                    it[names] = listOf("banned")
                    it[ips] = listOf(ip, "")
                    it[PlayerBannedTable.uuid] = uuid
                    it[reason] = "test"
                    it[date] = System.currentTimeMillis()
                    it[serverId] = thisServerId
                }
            }
        }
        try {
            Main.conf = before.copy(ban = Ban(useDatabase = false))
            assertFalse(banned(uuid, ip), "a join here would not ask the table")
            Main.conf = before.copy(ban = Ban(useDatabase = true))
            assertTrue(banned(uuid, null), "no row is needed")
            assertTrue(banned(other, ip))
            assertFalse(banned(other, "198.51.100.73"))
            assertFalse(banned(other, null))
            assertFalse(banned(other, ""), "a blank IP matches nobody")
        } finally {
            Main.conf = before
            runBlocking { suspendTransaction { PlayerBannedTable.deleteWhere { PlayerBannedTable.uuid eq uuid } } }
        }
    }

    @Test
    fun standingOnlyReads() {
        val unknown = freshUuid()
        assertEquals(
            mapOf("admin" to false, "muted" to false, "banned" to false),
            standing(unknown, "198.51.100.74")
        )
        assertNull(runBlocking { getPlayerData(unknown) }, "no row")
        assertNull(Vars.netServer.admins.getInfoOptional(unknown), "no PlayerInfo")

        val uuid = adminSeenFrom("198.51.100.75", "198.51.100.76")
        val trust = storedTrust(uuid)
        assertTrue(admin(uuid, "198.51.100.75"))
        assertFalse(admin(uuid, "203.0.113.76"))
        assertFalse(admin(uuid, "203.0.113.76"), "asking about an IP does not remember it")
        assertEquals(trust, storedTrust(uuid), "no trust stamped")
    }

    @Test
    fun aFailedReadIsAnErrorNotANo() {
        fun rename(from: String, to: String) = runBlocking { suspendTransaction { exec("ALTER TABLE $from RENAME TO $to") } }
        val before = Main.conf
        Main.conf = before.copy(ban = Ban(useDatabase = true))
        try {
            rename("player_banned", "player_banned_away")
            try {
                assertFailsWith<ExecutionException> { standing(freshUuid(), "198.51.100.77") }
            } finally {
                rename("player_banned_away", "player_banned")
            }
        } finally {
            Main.conf = before
        }
    }
}
