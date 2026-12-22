package essential.core.service.protect

import arc.Core
import arc.Events
import arc.util.Log
import essential.common.bundle.Bundle
import essential.common.database.data.*
import essential.common.database.table.PlayerTable
import essential.common.event.CustomEvents
import essential.common.event.CustomEvents.PlayerDiscordRequested
import essential.common.event.CustomEvents.PlayerReported
import essential.common.log.LogType
import essential.common.log.writeLog
import essential.common.permission.Permission
import essential.common.util.PlayerLookup
import essential.core.CommandsTuning
import essential.core.ui.askTextFor
import essential.core.ui.pickPlayerFor
import essential.common.util.currentTime
import essential.common.util.passesCooldown
import essential.core.Main.Companion.scope
import essential.core.service.protect.ProtectService.Companion.conf
import kotlinx.coroutines.launch
import ksp.command.ClientCommand
import mindustry.Vars
import mindustry.gen.Groups
import mindustry.net.Administration.PlayerInfo
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.core.stringParam
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.mindrot.jbcrypt.BCrypt

class Commands {
    companion object {
        private const val PLAYER_NOT_FOUND = "player.not.found"
        private const val LOGIN_ATTEMPTS = 5
        private const val LOGIN_WINDOW_MS = 60_000L

        /** Recent /login times by IP, not by uuid: a client picks its uuid. Game thread only. */
        internal val loginAttempts = HashMap<String, ArrayDeque<Long>>()

        private fun takeLoginAttempt(address: String): Boolean {
            val expired = System.currentTimeMillis() - LOGIN_WINDOW_MS
            loginAttempts.values.removeAll { it.last() <= expired }
            val recent = loginAttempts.getOrPut(address) { ArrayDeque() }
            recent.removeAll { it <= expired }
            if (recent.size >= LOGIN_ATTEMPTS) return false
            recent.add(System.currentTimeMillis())
            return true
        }
    }
    @ClientCommand(name = "login", parameter = "<id> <password>", description = "Log-in to account.")
    fun login(playerData: PlayerData, arg: Array<out String>) {
        val bundle = playerData.bundle
        val player = playerData.player
        val currentUuid = player.uuid()

        if (!takeLoginAttempt(player.con().address)) {
            playerData.err("command.cooldown")
            return
        }

        scope.launch {
            val target = suspendTransaction {
                PlayerTable.selectAll().where { PlayerTable.accountID.lowerCase() eq stringParam(arg[0]).lowerCase() }.mapToPlayerDataList()
            }.firstOrNull()
            val existingDeviceAccount = getPlayerData(currentUuid)

            // Verified off the game thread: BCrypt's cost factor must not stall
            // the world tick.
            val stored = target?.accountPW
            val legacyStored = stored != null && !stored.isBcryptHash()
            val passwordMatches = when {
                stored == null -> false
                legacyStored -> stored.matchesLegacyPassword(arg[1])
                else -> runCatching { BCrypt.checkpw(arg[1], stored) }.getOrDefault(false)
            }
            // A legacy password is re-hashed the moment it has been proven, so
            // the account works on other devices without the player having to
            // run /changepw first. The password itself never changes.
            val migratedLegacyPassword = passwordMatches && legacyStored && migrateLegacyPassword(target)

            Core.app.post {
                if (target == null) {
                    playerData.err("command.login.not.found")
                    return@post
                }
                if (target.accountPW == null) {
                    playerData.err("command.login.default.password")
                    return@post
                }
                if (!passwordMatches) {
                    playerData.err("command.login.not.found")
                    return@post
                }

                if (target.isConnected) {
                    player.sendMessage(bundle["command.login.already"])
                    return@post
                }

                // Confirming deletes this device's row, and claiming someone's row takes only their uuid, so a
                // registered or privileged one is never deleted here.
                if (existingDeviceAccount != null && existingDeviceAccount.id != target.id &&
                    Permission.privileged(currentUuid, existingDeviceAccount.permission)
                ) {
                    playerData.err("command.permission.false")
                    return@post
                }

                val hasConflict = existingDeviceAccount != null && existingDeviceAccount.id != target.id
                if (hasConflict) {
                    if (existingDeviceAccount.accountPW != null) {
                        playerData.err("command.login.device.registered")
                        return@post
                    }
                    if (playerData.status["pendingLogin"] != arg[0]) {
                        playerData.status["pendingLogin"] = arg[0]
                        player.sendMessage(bundle["command.login.warn.delete"])
                        return@post
                    }
                    playerData.status.remove("pendingLogin")
                }

                scope.launch {
                    try {
                        moveAccountToDevice(target.id, currentUuid, hasConflict)
                        target.uuid = currentUuid
                        Core.app.post {
                            val activePlayer = Groups.player.find { p -> p.uuid() == currentUuid }
                            if (activePlayer != null) {
                                Events.fire(CustomEvents.PlayerDataLoad(target))
                                activePlayer.sendMessage(bundle["command.login.success"])
                                if (migratedLegacyPassword) {
                                    activePlayer.sendMessage(bundle["command.login.migrated"])
                                }
                            }
                        }
                    } catch (e: Exception) {
                        Log.err("Failed to login account ${arg[0]}", e)
                        Core.app.post { playerData.err("command.login.not.found") }
                    }
                }
            }
        }
    }

    @ClientCommand(name = "reg", parameter = "<id> <password> <password_repeat>", description = "Register account")
    fun register(playerData: PlayerData, arg: Array<out String>) {
        val bundle = playerData.bundle
        val player = playerData.player
        
        if (conf.account.getAuthType() == ProtectConfig.AuthType.Password) {
            if (arg.size != 3) {
                player.sendMessage(bundle["command.reg.usage"])
            } else if (arg[1] != arg[2]) {
                player.sendMessage(bundle["command.reg.incorrect"])
            } else if (arg[0].length > CommandsTuning.ACCOUNT_ID_MAX_LENGTH) {
                playerData.err("command.reg.failed")
            } else {
                val currentUuid = player.uuid()
                scope.launch {
                    val idTaken = !suspendTransaction {
                        PlayerTable.select(PlayerTable.accountID).where {
                            PlayerTable.accountID.lowerCase() eq stringParam(arg[0]).lowerCase()
                        }.empty()
                    }
                    if (idTaken) {
                        Core.app.post { player.sendMessage(bundle["command.reg.exists"]) }
                        return@launch
                    }

                    val existing = getPlayerData(currentUuid)
                    // Registering over an account would replace its password and reset its group to "user",
                    // lifting a punishment or demoting an admin; all it takes is the uuid.
                    if (existing != null && (existing.accountPW != null || Permission.privileged(currentUuid, existing.permission))) {
                        Core.app.post { player.sendMessage(bundle["command.reg.exists"]) }
                        return@launch
                    }
                    val data = if (existing != null) {
                        val hash = BCrypt.hashpw(arg[1], BCrypt.gensalt())
                        if (!updateAccountCredentials(existing.id, arg[0], hash)) {
                            Core.app.post { playerData.err("command.reg.failed") }
                            return@launch
                        }
                        existing.accountID = arg[0]
                        existing.accountPW = hash
                        existing.permission = "user"
                        existing.update()
                        existing
                    } else {
                        val created = createPlayerData(player.name(), currentUuid, arg[0], arg[1])
                        created.permission = "user"
                        created.update()
                        created
                    }
                    Log.info(bundle["log.data_created", player.plainName()])
                    Core.app.post {
                        val activePlayer = Groups.player.find { p -> p.uuid() == currentUuid }
                        if (activePlayer != null) {
                            Events.fire(CustomEvents.PlayerDataLoad(data))
                            activePlayer.sendMessage(bundle["command.reg.success"])
                        }
                    }
                }
            }
        } else if (conf.account.getAuthType() == ProtectConfig.AuthType.Discord) {
            if (Vars.mods.getMod("essential-discord") != null) {
                Events.fire(PlayerDiscordRequested(player.uuid()))
            } else {
                player.sendMessage(bundle["command.reg.unavailable-server"])
            }
        } else {
            player.sendMessage(bundle["command.reg.unavailable"])
        }
    }

    @ClientCommand(name = "report", parameter = "[player] [reason...]", description = "Report a player")
    fun report(playerData: PlayerData, arg: Array<out String>) {
        // Before the cooldown: the command runs again for the pick and takes it then.
        if (arg.isEmpty()) {
            pickPlayerFor(playerData, "report") { askTextFor(playerData, "report", "#${it.entityId}", "command.menu.report.reason") }
            return
        }
        if (arg.size == 1) {
            // Re-run with the resolved session id: a name that leaves before the text is sent must not match someone else.
            // An offline name stays as typed: /report reports offline players too.
            val found = PlayerLookup.findOnline(arg[0])
            if (PlayerLookup.ambiguous(found, arg[0], playerData)) return
            val who = (found as? PlayerLookup.Result.Found)?.value?.let { p -> PlayerLookup.sessionId(p.uuid())?.let { "#$it" } } ?: arg[0]
            askTextFor(playerData, "report", who, "command.menu.report.reason")
            return
        }
        if (!playerData.passesCooldown("report")) return
        val online = PlayerLookup.findOnline(arg[0])
        if (online is PlayerLookup.Result.Found) {
            submitReport(playerData, online.value.uuid(), arg[1])
            return
        }
        if (PlayerLookup.ambiguous(online, arg[0], playerData)) return

        scope.launch {
            val target = PlayerLookup.offline(arg[0], playerData) ?: return@launch
            Core.app.post { submitReport(playerData, target.uuid, arg[1]) }
        }
    }

    private fun submitReport(playerData: PlayerData, uuid: String, reason: String) {
        val player = playerData.player
        val infos: PlayerInfo = Vars.netServer.admins.getInfo(uuid)
        val name = infos.plainLastName()
        val date = currentTime()
        val text: String = Bundle()["command.report.texts", name, player.plainName(), reason, infos.lastName, infos.names, infos.id, infos.lastIP, infos.ips]
        writeLog(LogType.Report, date + text, name)
        Log.info(Bundle()["command.report.received", player.plainName(), name, reason])
        playerData.send("command.report.done", name)
        Events.fire(PlayerReported(player.plainName(), name, reason))
    }
}

/**
 * Both statements share one transaction: run apart, a rebind that failed after the delete had
 * committed left the player with neither their old data nor the account they logged in to. A rebind
 * that matches no row is that same loss with no error, so it fails the transaction instead.
 */
internal suspend fun moveAccountToDevice(targetId: UInt, uuid: String, deleteExisting: Boolean) {
    suspendTransaction {
        if (deleteExisting) {
            deletePlayerData(uuid)
        }
        check(rebindAccountUuid(targetId, uuid)) { "No account row $targetId to bind to $uuid" }
    }
}
