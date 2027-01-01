package essential.common.database.data

import arc.util.Log
import kotlinx.coroutines.CancellationException
import essential.common.bundle.Bundle
import essential.common.database.data.update as updateRow
import essential.common.database.table.AchievementTable
import essential.common.database.table.ContributionTable
import essential.common.database.table.PlayerTable
import essential.common.database.thisServerId
import essential.common.permission.Permission
import essential.common.playerNumber
import essential.common.systemTimezone
import essential.core.Commands
import essential.core.Main
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toLocalDateTime
import ksp.table.GenerateCode
import mindustry.gen.Player
import mindustry.gen.Playerc
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.core.stringParam
import org.jetbrains.exposed.v1.r2dbc.*
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.mindrot.jbcrypt.BCrypt
import java.security.MessageDigest
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlin.time.TimeMark

internal val statusJson = Json { ignoreUnknownKeys = true; isLenient = true }

/**
 * Keys under this prefix are achievement progress and the only part of `status` that is saved. A
 * counter named anything else is session state, and will not survive a restart, a reconnect, or a move
 * to another server on the same database.
 */
internal const val RECORD_PREFIX = "record."

/**
 * The `record.*` keys that are not running totals, and so must never be added together when two
 * accounts, or a temporary data object and a real one, are merged.
 *
 * Summing a window turns two half-runs into one whole one and awards something that never happened;
 * summing a timestamp lands so far in the future that the window it guards never closes again. In
 * both cases the merged player keeps their own value and the other side's is dropped.
 *
 * Note the two `.kill` entries. They read as lifetime totals and are not: `AchievementEvents.kt`
 * assigns them `1` rather than incrementing whenever more than ten seconds have passed since the
 * paired `.time` stamp, so they are burst counts. Excluding the timestamp alone does not protect
 * them, because the achievement reads the count directly and never consults the stamp.
 */
internal val NON_TOTAL_RECORD_KEYS = setOf(
    "record.turret.quill.kill.time",
    "record.turret.zenith.kill.time",
    "record.turret.quill.kill",
    "record.turret.zenith.kill",
    "record.pvp.win.streak.current",
    "record.pvp.defeat.streak.current",
    "record.turret.multikill.current",
    "record.omura.horizon.kill.current",
    "record.explosion.kill.current",
    "record.warp.disconnect.duration",
    "record.time.noafk",
)

/**
 * Both merge paths must use this rather than each spelling out a rule: an account merge and a
 * temporary-data merge that disagree about one key is one of them handing out an achievement the
 * other refuses. The suffix test is a backstop, not the rule - a new window that nobody remembered to
 * put in [NON_TOTAL_RECORD_KEYS] is then dropped rather than summed, and dropping progress is the
 * failure worth having.
 */
internal fun isRunningTotalRecordKey(key: String): Boolean =
    key !in NON_TOTAL_RECORD_KEYS &&
            !key.endsWith(".time") &&
            !key.endsWith(".current") &&
            !key.endsWith(".duration")

/** Cut to the width of [column]: the database refuses a longer value, and would refuse it on every later save. */
internal fun String.fitTo(column: Column<*>): String = take((column.columnType as VarCharColumnType).colLength)

internal fun parseLocaleOrDefault(rawLocale: String): String? {
    val normalized = rawLocale.replace('_', '-')
    val locale = Locale.forLanguageTag(normalized)
    if (locale.language.isBlank()) return null

    return if (locale.country.isBlank()) {
        locale.language
    } else {
        "${locale.language}_${locale.country}"
    }
}

@GenerateCode(excludeFromUpdate = ["accountID", "accountPW", "uuid"])
data class PlayerData(
    val id: UInt,
    var name: String,
    var uuid: String,
    var languageTag: String = "en",
    var languageChoice: String? = null,
    var blockPlaceCount: Int = 0,
    var blockBreakCount: Int = 0,
    var level: Int = 0,
    var exp: Int = 0,
    var firstPlayed: LocalDateTime,
    var lastPlayed: LocalDateTime,
    var totalPlayed: Int = 0,
    var attackClear: Int = 0,
    var waveClear: Int = 0,
    var pvpWinCount: Short = 0,
    var pvpLoseCount: Short = 0,
    var pvpEliminatedCount: Short = 0,
    var pvpMvpCount: Short = 0,
    var permission: String = "default",
    var accountID: String? = null,
    var accountPW: String? = null,
    var discordID: String? = null,
    var chatMuted: Boolean = false,
    var effectVisibility: Boolean = false,
    var effectLevel: Short? = null,
    var effectColor: String? = null,
    var hideRanking: Boolean = false,
    var strictMode: Boolean = false,
    var lastLoginDate: LocalDateTime,
    var lastLogoutDate: LocalDateTime? = null,
    var lastPlayedWorldName: String? = null,
    var lastPlayedWorldMode: String? = null,
    var isConnected: Boolean = false,
    /** Which server [isConnected] is true on. Stamped by [update]; see [essential.common.database.thisServerId]. */
    var connectedServer: String? = null,
    var isBanned: Boolean = false,
    var banExpireDate: LocalDateTime? = null,
    var attendanceDays: Int = 0,
    /** The `record.*` half of [status] as JSON; read on load, rewritten from the map on every [update]. */
    var statusData: String? = null,
    /** Fleet-wide trusted IPs of a privileged player; see [essential.common.database.table.PlayerTable.adminTrust]. */
    var adminTrust: String? = null
) {
    // Exp
    var expMultiplier: Double = 1.0
    var currentExp: Int = 0
    var currentPlayTime: Int = 0

    // AFK
    var afk = false
    var afkTime: UShort = 0u
    var mousePosition: Float = 0F

    /** The last chat line or vote command of this session; voting reads it (Trigger.present), afk kicking does not. */
    var lastInput: TimeMark? = null

    // Logging
    var viewHistoryMode = false
    var mouseTracking = false

    // Used by voting. Assigned atomically at construction time so two players constructed close
    // together (the join coroutine can run concurrently for both) never collide on the same id.
    val entityId = playerNumber.getAndIncrement()

    // Statistics
    var currentUnitDestroyedCount = 0
    var currentBuildDestroyedCount = 0
    var currentBuildAttackCount = 0

    var currentContribution: Double = 0.0

    // APM (Actions Per Minute)
    var apm = 0
    var apmTimestamps = ArrayDeque<Long>()

    // achievements status
    var achievementStatus = mutableListOf<String>()

    var animatedName = false

    var temporary = false

    /**
     * The row as this server last read or wrote it. [update] sends only the columns that differ from
     * it, so saving for an unrelated reason no longer reverts a ban, a mute, a group or a password
     * another server wrote to the same row in the meantime. Null on a row this process built itself,
     * which is still written whole.
     */
    var dbSnapshot: PlayerData? = null

    suspend fun update(): Boolean {
        if (temporary) {
            Log.warn("Player data of $name ($uuid) is temporary, the changes are kept in memory only.")
            return false
        }
        // A map, game mode, client locale or typed colour can be any length.
        lastPlayedWorldName = lastPlayedWorldName?.fitTo(PlayerTable.lastPlayedWorldName)
        lastPlayedWorldMode = lastPlayedWorldMode?.fitTo(PlayerTable.lastPlayedWorldMode)
        languageTag = languageTag.fitTo(PlayerTable.languageTag)
        effectColor = effectColor?.fitTo(PlayerTable.effectColor)
        statusData = statusJson.encodeToString(status.filterKeys { it.startsWith(RECORD_PREFIX) })
        val base = dbSnapshot
        // A save that makes the group plain empties the admin trust in the same UPDATE, whatever this copy
        // last saw of it: the revoke's own write can fail unseen, and a demotion must not land without it.
        if (base != null && base.permission != permission && Permission.hasGroup(permission) &&
            !Permission.privileged(uuid, permission)
        ) {
            adminTrust = null
            base.adminTrust = "" // anything but null, so that the save sends the column
        }
        if (base?.isConnected == true && !isConnected) {
            // A leave releases the claim only if it is still this server's: another server's join may
            // have claimed the row since, and clearing that would hide its session from the fleet. A
            // claim this server still has in flight lands first, so the release is the last word.
            claimWrite?.join()
            suspendTransaction {
                PlayerTable.update({ (PlayerTable.uuid eq uuid) and (PlayerTable.connectedServer eq thisServerId) }) {
                    it[PlayerTable.isConnected] = false
                    it[PlayerTable.connectedServer] = null
                }
            }
            connectedServer = null
            base.isConnected = false
            base.connectedServer = null
        } else if (base?.isConnected != isConnected) {
            // Only the write that changes the flag says whose connection it is. A server saving a row
            // for an unrelated reason - a permission apply, an exp award - must not claim a player who
            // is online on one of the other servers, because its next boot clears every row it claimed.
            connectedServer = if (isConnected) thisServerId else null
        }
        return updateRow()
    }

    /**
     * Saves a player who has left and adds [gain] EXP to their row. A delta rather than a value,
     * because another server may have moved the row since they left.
     */
    suspend fun addExpAfterLeave(gain: Int) {
        if (temporary) return
        update()
        if (gain == 0) return
        suspendTransaction {
            PlayerTable.update({ PlayerTable.uuid eq uuid }) { it[PlayerTable.exp] = PlayerTable.exp + gain }
            val total = PlayerTable.select(PlayerTable.exp)
                .where { PlayerTable.uuid eq uuid }
                .map { it[PlayerTable.exp] }
                .firstOrNull()
            if (total != null) {
                PlayerTable.update({ PlayerTable.uuid eq uuid }) { it[PlayerTable.level] = Commands.Exp.calculateLevel(total) }
            }
        }
    }

    /** The last [claimConnection] write; [update]'s release waits for it, so a late claim cannot undo a leave. */
    @Volatile
    private var claimWrite: Job? = null

    /**
     * This server holds the player's session (the caller has set [isConnected]): is_connected and
     * connected_server written now, by themselves, and mirrored into [dbSnapshot] so the ordinary save
     * neither repeats nor reverts them. [isConnected] itself is left alone, so a leave or a warp that
     * clears it meanwhile still releases.
     * Every join claims, over another server's claim too - the later join is the newer fact, and a
     * crashed server's claim would otherwise stand until it boots again. [update] releases only this
     * server's own claim. Game thread; the write runs on IO. Temporary data claims nothing.
     */
    fun claimConnection() {
        connectedServer = thisServerId
        dbSnapshot?.let {
            it.isConnected = true
            it.connectedServer = thisServerId
        }
        if (temporary) return
        claimWrite = Main.scope.launch {
            // A leave or warp that cleared the flag before this ran has released the row already.
            if (!isConnected) return@launch
            try {
                suspendTransaction {
                    PlayerTable.update({ PlayerTable.uuid eq uuid }) {
                        it[PlayerTable.isConnected] = true
                        it[PlayerTable.connectedServer] = thisServerId
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.warn("[Database] could not record $uuid as connected here: ${e.message}")
            }
        }
    }

    /**
     * Built on first read rather than per construction: every row loaded and every [dbSnapshot] copy
     * used to make a Player (and take an entity id) that the join replaces straight away. Each
     * instance still gets its own placeholder, so nothing written to one is seen through another.
     */
    @Volatile
    private var playerOrNull: Playerc? = null

    var player: Playerc
        get() = playerOrNull ?: synchronized(this) { playerOrNull ?: Player.create().also { playerOrNull = it } }
        set(value) {
            playerOrNull = value
        }

    /**
     * Only the `record.*` keys are persisted, through [statusData]. Everything else - a half-finished
     * hub block selection, the pendingLogin confirmation token, the chat page a player is on - belongs
     * to the session that created it: a confirmation that outlives the conversation it belongs to is a
     * confirmation nobody gave.
     *
     * Concurrent because the achievement handlers write it from the game thread while [update] runs
     * from a coroutine.
     */
    val status: MutableMap<String, String> = ConcurrentHashMap()

    init {
        val stored = statusData
        if (!stored.isNullOrBlank()) {
            try {
                status.putAll(statusJson.decodeFromString<Map<String, String>>(stored))
            } catch (e: SerializationException) {
                Log.warn("Unreadable status for $name ($uuid), starting from empty: ${e.message}")
            }
        }
    }

    /**
     * The language this player is written to in.
     *
     * A language they picked with `/lang` first, because that is the only one of the three anybody
     * actually asked for. Otherwise their client's own language, but only when a translation for it
     * ships - the base bundle is English, and answering a German client in English is better than the
     * silence a half-missing bundle gives. Otherwise the server's own `plugin.lang`, which is the
     * language its operator writes the rest of the server in.
     */
    fun localeTag(): String {
        languageChoice?.let { return it }
        val known = if (player.con() != null) player.locale().orEmpty() else languageTag
        if (known.isNotBlank() && Bundle.translated(Locale.forLanguageTag(known.replace('_', '-')))) return known
        return Main.conf.plugin.lang
    }

    val bundle: Bundle get() = Bundle(localeTag())

    fun send(bundle: Bundle, key: String, vararg args: Any) = send(
        bundle.get(key, *args)
    )

    fun send(key: String, vararg args: Any) {
        val message = bundle.get(key, *args)
        player.sendMessage(message)
        lastReceivedMessage = message
    }

    fun err(key: String, vararg args: Any) {
        val message = "[scarlet]" + bundle.get(key, *args)
        player.sendMessage(message)
        lastReceivedMessage = message
    }

    var lastReceivedMessage: String = ""
        set(value) {
            Log.debug("Plugin send message to ${player.name()}: $value")
            field = value
        }

    /**
     * Send a direct message to the player without looking up a bundle resource.
     * This is useful for sending messages that are not localized.
     * @param message The message to send
     */
    fun sendDirect(message: String) {
        player.sendMessage(message)
        lastReceivedMessage = message
    }
}

/** Create player data */
suspend fun createPlayerData(player: Playerc): PlayerData {
    val rawLocale = player.locale()
    val locale = parseLocaleOrDefault(rawLocale)
    if (locale == null) {
        Log.warn("Invalid player locale detected: '${rawLocale}' (player=${player.name()}, uuid=${player.uuid()})")
        player.sendMessage(Bundle(rawLocale)["event.player.invalid.info"])
    }

    // Reading an absent row takes no lock, so two of the six servers processing the same join both
    // pass this check and the unique index on players.uuid refuses the loser's insert. The refusal
    // means the row exists, which is what the read below wants anyway - propagating it instead failed
    // that player's join over a row that was already there. Any other cause is reported by that read
    // coming back empty, and this exception is attached to it as the cause.
    //
    // This depends on the index being there. A players table that came through resources/sql/v4.sql
    // has only its primary key, and on such a server neither insert is refused and one uuid ends up
    // with two rows. The boot now names every index repair it declines to make, which is how an
    // operator finds out which servers those are.
    val refused = runCatching {
        suspendTransaction {
            val notExists = PlayerTable.select(PlayerTable.id)
                .where { PlayerTable.uuid eq player.uuid() }
                .empty()
            if (!notExists) return@suspendTransaction
            PlayerTable.insert {
                it[PlayerTable.name] = player.name()
                it[PlayerTable.uuid] = player.uuid()
                it[PlayerTable.languageTag] = (locale ?: "en").fitTo(PlayerTable.languageTag)
            }
        }
    }.exceptionOrNull()
    // Cancellation is not a refusal and must not be turned into one.
    if (refused is CancellationException) throw refused
    if (refused != null) {
        // Deliberately not phrased as "another server won the race": the uuid unique index is the only
        // expected refusal here, but an operator chasing something else should not find a line telling
        // them it was a race when it was not.
        Log.info("Insert refused for ${player.uuid()}, re-reading: ${refused.message}")
    }

    val entity = suspendTransaction {
        PlayerTable.select(PlayerTable.columns)
            .where { PlayerTable.uuid eq player.uuid() }
            .mapToPlayerDataList().firstOrNull()
    } ?: throw IllegalStateException("Player row for ${player.uuid()} is missing after creation", refused)

    entity.player = player
    return entity
}

suspend fun createPlayerData(name: String, uuid: String, accountID: String, accountPW: String): PlayerData {
    // Matched by uuid only: upstream's name match would hand a new device whoever already holds that name.
    suspendTransaction {
        PlayerTable.insert {
            it[PlayerTable.name] = name
            it[PlayerTable.uuid] = uuid
            it[PlayerTable.accountID] = accountID
            it[PlayerTable.accountPW] = BCrypt.hashpw(accountPW, BCrypt.gensalt())
        }
    }

    val data = suspendTransaction {
        PlayerTable.select(PlayerTable.columns)
            .where { PlayerTable.uuid eq uuid }
            .mapToPlayerDataList()
            .first()
    }

    return data
}

/** Read player data */
suspend fun getPlayerData(uuid: String): PlayerData? {
    return suspendTransaction {
        PlayerTable.selectAll()
            .where { PlayerTable.uuid eq uuid }
            .mapToPlayerDataList()
    }.firstOrNull()
}

/** By the row id, which unlike the uuid is safe to show anyone: it is what `@<id>` in a command means. */
suspend fun getPlayerDataById(id: UInt): PlayerData? {
    return suspendTransaction {
        PlayerTable.selectAll()
            .where { PlayerTable.id eq id }
            .mapToPlayerDataList()
    }.firstOrNull()
}

/** Row ids for these uuids; a uuid with no row (temporary data) is left out. */
suspend fun playerIdsByUuid(uuids: Collection<String>): Map<String, UInt> {
    if (uuids.isEmpty()) return emptyMap()
    return suspendTransaction {
        PlayerTable.select(PlayerTable.uuid, PlayerTable.id)
            .where { PlayerTable.uuid inList uuids }
            .map { it[PlayerTable.uuid] to it[PlayerTable.id] }
            .toList()
    }.toMap()
}

/**
 * Names are no longer unique - a player whose uuid changed gets a fresh row under the same name - so
 * more than one row can answer here. The most recently seen one is the closest thing to "the player
 * this name means right now".
 */
suspend fun getPlayerDataByName(name: String): PlayerData? {
    return suspendTransaction {
        PlayerTable.selectAll()
            .where { PlayerTable.name eq name }
            .orderBy(PlayerTable.lastLoginDate, SortOrder.DESC)
            .mapToPlayerDataList()
    }.firstOrNull()
}

/**
 * Account IDs are unique (see the V8 migration), so unlike [getPlayerDataByName] this can only match one
 * row. Compared case-insensitively: MySQL's utf8mb4_0900_ai_ci collation already treated two IDs
 * differing only in case as the same account, and that behaviour is kept rather than changed underfoot
 * by a move to a database whose default collation is case-sensitive.
 */
suspend fun getPlayerDataByAccountID(accountID: String): PlayerData? {
    return suspendTransaction {
        PlayerTable.selectAll()
            .where { PlayerTable.accountID.lowerCase() eq stringParam(accountID).lowerCase() }
            .mapToPlayerDataList()
    }.firstOrNull()
}

/** Read player data synchronously (for classloader bridge) */
suspend fun getPlayerDataSync(uuid: String): PlayerData? {
    return suspendTransaction {
        PlayerTable.selectAll()
            .where { PlayerTable.uuid eq uuid }
            .mapToPlayerDataList()
    }.firstOrNull()
}

// Used by external plugins
suspend fun getAllPlayerData(): List<PlayerData> {
    return suspendTransaction {
        PlayerTable.selectAll().mapToPlayerDataList()
    }
}

// Used by external plugins
suspend fun getPlayerDataByDiscord(discordID: String): PlayerData? {
    return suspendTransaction {
        PlayerTable.selectAll()
            .where { PlayerTable.discordID eq discordID }
            .mapToPlayerDataList()
    }.firstOrNull()
}

@OptIn(ExperimentalTime::class)
fun createTemporaryPlayerData(player: Playerc): PlayerData {
    val now = Clock.System.now().toLocalDateTime(systemTimezone)
    val data = PlayerData(
        id = 0u,
        name = player.name(),
        uuid = player.uuid(),
        languageTag = parseLocaleOrDefault(player.locale()) ?: "en",
        firstPlayed = now,
        lastPlayed = now,
        lastLoginDate = now
    )
    data.player = player
    return data
}

suspend fun deletePlayerData(uuid: String): Boolean = suspendTransaction {
    val id = PlayerTable.select(PlayerTable.id)
        .where { PlayerTable.uuid eq uuid }
        .map { it[PlayerTable.id] }
        .firstOrNull()
    if (id != null) {
        AchievementTable.deleteWhere { AchievementTable.playerId eq id }
        ContributionTable.deleteWhere { ContributionTable.playerId eq id }
    }
    PlayerTable.deleteWhere { PlayerTable.uuid eq uuid } > 0
}

suspend fun rebindAccountUuid(id: UInt, newUuid: String): Boolean = suspendTransaction {
    val conflictingId = PlayerTable.select(PlayerTable.id)
        .where { PlayerTable.uuid eq newUuid }
        .map { it[PlayerTable.id] }
        .firstOrNull()

    if (conflictingId != null && conflictingId != id) {
        AchievementTable.deleteWhere { AchievementTable.playerId eq conflictingId }
        ContributionTable.deleteWhere { ContributionTable.playerId eq conflictingId }
        PlayerTable.deleteWhere { PlayerTable.id eq conflictingId }
    }

    PlayerTable.update({ PlayerTable.id eq id }) {
        it[PlayerTable.uuid] = newUuid
    } > 0
}

/**
 * Passwords stored before the BCrypt switch are kept verbatim in account_pw, so
 * anything without a known hash prefix is a legacy value. Legacy accounts can
 * only be entered from the device they were created on, which is what the
 * "outdated format" login rejection used to tell players about.
 */
fun String?.isBcryptHash(): Boolean =
    this != null && (startsWith("$2a$") || startsWith("$2b$") || startsWith("$2y$"))

/** Constant-time comparison against a legacy plaintext password. */
fun String?.matchesLegacyPassword(provided: String): Boolean =
    this != null && MessageDigest.isEqual(
        this.toByteArray(Charsets.UTF_8),
        provided.toByteArray(Charsets.UTF_8)
    )

/**
 * Writes the credential columns only.
 *
 * The generated update() deliberately never touches them: every server in the
 * network keeps its own PlayerData for the same row, so a full-row save from a
 * copy that loaded the account before the password changed puts the old value
 * straight back. That is why /changepw appeared to succeed and the login error
 * returned as soon as the player passed through the lobby.
 */
suspend fun updateAccountCredentials(id: UInt, accountID: String?, passwordHash: String): Boolean =
    suspendTransaction {
        PlayerTable.update({ PlayerTable.id eq id }) {
            if (accountID != null) it[PlayerTable.accountID] = accountID
            it[PlayerTable.accountPW] = passwordHash
        } > 0
    }

/**
 * Re-hashes a legacy plaintext password in place. The password itself is kept,
 * only its storage format changes, so the player does not have to pick a new
 * one. The caller's copy is updated as well, which stops it from writing the
 * old format back on its next save.
 */
suspend fun migrateLegacyPassword(data: PlayerData): Boolean {
    val legacy = data.accountPW ?: return false
    if (legacy.isBcryptHash()) return true

    val hash = BCrypt.hashpw(legacy, BCrypt.gensalt())
    if (!updateAccountCredentials(data.id, null, hash)) {
        Log.warn("Failed to migrate the legacy password of account ${data.accountID} (id=${data.id})")
        return false
    }

    data.accountPW = hash
    return true
}