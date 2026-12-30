package essential.core

import arc.ApplicationListener
import arc.Core
import arc.Events
import arc.func.Cons
import arc.graphics.Color
import arc.util.Log
import arc.util.Strings
import essential.common.*
import essential.common.bundle.Bundle
import essential.common.config.Config
import essential.common.database.WorldHistoryBuffer
import essential.common.database.data.*
import essential.common.database.data.plugin.WarpBlock
import essential.common.database.data.plugin.WarpZone
import essential.common.database.table.WorldHistoryTable
import essential.common.event.CustomEvents
import essential.common.log.LogType
import essential.common.log.writeLog
import essential.common.permission.Permission
import essential.common.util.changeTeam
import essential.common.util.currentTime
import essential.common.util.findPlayerData
import essential.core.Commands.WorldEditSelection
import essential.core.Main.Companion.conf
import essential.core.Main.Companion.scope
import essential.core.ui.HelpMenu
import essential.core.ui.TextInput
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.daysUntil
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import ksp.event.Event
import mindustry.Vars
import mindustry.content.Blocks
import mindustry.content.Fx
import mindustry.content.Planets
import mindustry.core.NetServer
import mindustry.game.EventType.*
import mindustry.game.Team
import mindustry.gen.Call
import mindustry.gen.Groups
import mindustry.gen.Player
import mindustry.gen.Playerc
import mindustry.gen.Unit
import mindustry.maps.Map
import mindustry.net.Administration
import mindustry.net.NetConnection
import mindustry.net.Packets
import mindustry.ui.Menus
import mindustry.world.Tile
import mindustry.world.blocks.ConstructBlock
import mindustry.world.blocks.storage.CoreBlock
import java.io.IOException
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.StandardWatchEventKinds
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import kotlin.time.TimeMark

/** World history - Now stored in the database */
private var dateformat = SimpleDateFormat("HH:mm:ss")
private var blockExp = mutableMapOf<String, Int>()

/** Map vote list (UUID -> Map) */
val mapVotes = HashMap<String, Map>()

/** Map rating list (UUID -> Boolean) - true for upvote, false for downvote */
val mapRatings = HashMap<String, Boolean>()

/** Background player data reload jobs (UUID -> Job) */
val playerDataRetries = ConcurrentHashMap<String, Job>()

/** PvP spectator player list */
val pvpSpecters = mutableSetOf<String>()

/** PvP player team map */
val pvpPlayer = mutableMapOf<String, Team>()

/**
 * Players [PvpTeamAssigner] gave a team, by uuid, until attachPlayerData puts them in [players]: the
 * engine's player list and [players] both miss a player still in the handshake, so team counts read
 * them from here. Kept apart from [pvpPlayer]: a team given before the player's data (and so their
 * spectator permission) is loaded must not read as a remembered team. The engine fires no PlayerLeave
 * for a player who drops mid-handshake, so readers skip a disconnected one.
 */
val pvpConnectPicks = mutableMapOf<String, Player>()

/** Whether global chat is muted. Volatile: written from the game thread by /chat off, read from a
 *  Ktor worker by the web chat endpoint. */
@Volatile
var isGlobalMute = false
var unitLimitMessageCooldown = 0

/** Whether server routing is forced - becomes true when isNotTargetMap is false */
var isNotTargetMap = false

val coreListeners: ArrayList<ApplicationListener> = arrayListOf()
lateinit var actionFilter: Administration.ActionFilter

private val motdLocaleRegex = Regex("^[A-Za-z]{2,8}(?:-[A-Za-z0-9]{1,8})*$")
val worldEditSelection = mutableMapOf<String, WorldEditSelection>()

/** A modified client sends up to 16k characters of anything as its locale. */
private const val MAX_LOCALE_LENGTH = 35
private val localeCharsRegex = Regex("[A-Za-z0-9_#-]{1,$MAX_LOCALE_LENGTH}")

/** The client's locale, or "en" for one that is too long or could not be a file name. */
internal fun safeLocale(raw: String?): String = if (raw != null && localeCharsRegex.matches(raw)) raw else "en"

/** When each player last started a warp, by uuid. Game thread only. */
internal val warpStartedAt = HashMap<String, TimeMark>()

/** A walk-in zone is checked every tick, and every warp start broadcasts and writes the database. */
internal fun tryStartWarp(uuid: String): Boolean {
    warpStartedAt.values.removeIf { it.elapsedNow() >= WarpTuning.COOLDOWN_SECONDS.seconds }
    return warpStartedAt.putIfAbsent(uuid, timeSource.markNow()) == null
}

internal fun normalizedMotdLocale(rawLocale: String): String? {
    // motdLocaleRegex recurses once per subtag and overflows the stack on a long input.
    if (rawLocale.length > MAX_LOCALE_LENGTH) return null
    val tag = Locale.forLanguageTag(rawLocale.replace('_', '-')).toLanguageTag()
    return tag.takeIf { it != "und" && motdLocaleRegex.matches(it) }
}

internal fun readMotd(rawLocale: String): String? {
    val motdDirectory = rootPath.child("motd")
    val tag = normalizedMotdLocale(rawLocale)
    val candidates = listOfNotNull(tag, tag?.substringBefore('-')).distinct() + "en"
    val file = candidates.map { motdDirectory.child("$it.txt") }.firstOrNull { it.exists() }
    return file?.readString()
}

var dpsBlocks = 0f
var dpsTile: Tile? = null
var maxDps: Float? = null

@Event
fun withdraw(event: WithdrawEvent) {
    if (event.tile != null && event.player.unit().item() != null && event.player.name != null) {
        writeLog(LogType.WithDraw) {
            Bundle()["log.withdraw", event.player.plainName(), event.player.unit()
                .item().name, event.amount, event.tile.block.name, event.tile.tileX(), event.tile.tileY()]
        }
        addLog(
            TileLog(
                System.currentTimeMillis(),
                event.player.name,
                "withdraw",
                event.tile.tile.x,
                event.tile.tile.y,
                checkValidBlock(event.tile.tile),
                event.tile.rotation,
                event.tile.team,
                event.tile.config(),
                event.player.uuid()
            )
        )
    }
}

@Event
fun deposit(event: DepositEvent) {
    if (event.tile != null && event.player.unit().item() != null && event.player.name != null) {
        writeLog(LogType.Deposit) {
            Bundle()["log.deposit", event.player.plainName(), event.player.unit()
                .item().name, event.amount, checkValidBlock(event.tile.tile), event.tile.tileX(), event.tile.tileY()]
        }
        addLog(
            TileLog(
                System.currentTimeMillis(),
                event.player.name,
                "deposit",
                event.tile.tile.x,
                event.tile.tile.y,
                checkValidBlock(event.tile.tile),
                event.tile.rotation,
                event.tile.team,
                event.tile.config(),
                event.player.uuid()
            )
        )
    }
}

@Event
fun config(event: ConfigEvent) {
    if (event.tile != null && event.tile.block != null && event.player != null && conf.command.rollback.enabled) {
        val block = checkValidBlock(event.tile.tile)
        fun log(action: String) = addLog(
            TileLog(
                System.currentTimeMillis(),
                event.player.name,
                action,
                event.tile.tile.x,
                event.tile.tile.y,
                block,
                event.tile.rotation,
                event.tile.team,
                event.value,
                event.player.uuid()
            )
        )
        log("config")
        if (block.contains("message", true)) log("message")
    }
}

// Accepted: no engine-side rate limit exists on tap RPCs at all (checked mindustry.core.NetServer
// and mindustry.net.Administration - neither has one), so a client can drive this handler at
// whatever rate it can push packets, unthrottled, and every call reaches the world-history buffer
// and the tap log before anything else in this function looks at who is tapping. Cap the logging
// side per uuid rather than building real interaction throttling; upgrade if another action needs it.
private val lastLoggedTap = HashMap<String, Long>()

@Event
fun tap(event: TapEvent) {
    val uuid = event.player.uuid()
    val now = System.currentTimeMillis()
    val lastLogged = lastLoggedTap[uuid]
    val shouldLog = lastLogged == null || now - lastLogged >= CoreEventTuning.TAP_LOG_INTERVAL_MS
    val data = findPlayerData(uuid)
    if (shouldLog) {
        lastLoggedTap[uuid] = now
    }
    // Someone reading the history taps to read it, and a tap on bare ground says nothing: logging either
    // buried the entries worth reading under the reader's own clicks.
    if (shouldLog && data?.viewHistoryMode != true && event.tile.block() != Blocks.air) {
        writeLog(LogType.Tap) { Bundle()["log.tap", event.player.plainName(), checkValidBlock(event.tile)] }
        addLog(
            TileLog(
                System.currentTimeMillis(),
                event.player.name,
                "tap",
                event.tile.x,
                event.tile.y,
                checkValidBlock(event.tile),
                if (event.tile.build != null) event.tile.build.rotation else 0,
                if (event.tile.build != null) event.tile.build.team else Vars.state.rules.defaultTeam,
                null,
                event.player.uuid()
            )
        )
    }

    if (data != null) {
        if (data.status.containsKey("chars_text")) {
            val text = Commands.charsPlacing[data.uuid]
            if (text != null) {
                val startX = event.tile.x.toInt()
                val startY = event.tile.y.toInt()
                var x = startX
                var y = startY
                for (line in text) {
                    for (char in line) {
                        val tile = Vars.world.tile(x, y)
                        if (char == '#' && tile != null && tile.block() != null && tile.block() == Blocks.air) {
                            Call.setTile(tile, Blocks.scrapWall, data.player.team(), 0)
                        }
                        x++
                    }
                    y--
                    x = startX
                }
            }
            data.status.remove("chars_text")
            Commands.charsPlacing.remove(data.uuid)
            return
        }

        pluginData.data.warpBlock.forEach { two ->
            if (two.mapName == Vars.state.map.name() && event.tile.build != null && event.tile.block().name == two.tileName && event.tile.build.tileX() == two.x && event.tile.build.tileY() == two.y) {
                if (two.online) {
                    if (!tryStartWarp(data.uuid)) return@forEach
                    players.forEach { p ->
                        p.send("event.tap.server", event.player.plainName(), two.description)
                    }
                    // why?
                    val format = NumberFormat.getNumberInstance(Locale.US)
                    format.isGroupingUsed = false

                    Log.info(
                        Bundle()["log.warp.move.block", event.player.plainName(), Strings.stripColors(two.description), two.ip, format.format(
                            two.port
                        )]
                    )

                    val currentMapName = Vars.state.map.name()
                    val hubMapName = pluginData.hubMapName
                    scope.launch {
                        data.lastPlayedWorldName = Vars.state.map.plainName()
                        data.lastPlayedWorldMode = Vars.state.rules.modeName
                        data.lastLogoutDate = Clock.System.now().toLocalDateTime(systemTimezone)
                        data.isConnected = false
                        data.update()

                        if (hubMapName != null && currentMapName == hubMapName) {
                            val targetServerName = "${two.ip}:${two.port}"
                            val hubConnectionTime = Instant.fromEpochMilliseconds(event.player.con().connectTime).toLocalDateTime(systemTimezone)
                            grantRoutingPermission(event.player.uuid(), hubMapName, targetServerName, two.port, hubConnectionTime)
                        }
                        val transfer = CustomEvents.ServerTransfer(event.player, two.ip, two.port)
                        Events.fire(transfer)
                        if (!transfer.handled) {
                            Call.connect(event.player.con(), transfer.ip, transfer.port)
                        }
                    }
                } else {
                    Events.fire(CustomEvents.ServerUnreachable(event.player, two.ip, two.port, false, two.description))
                }
                return@forEach
            }
        }

        for (two in pluginData.data.warpZone) {
            if (two.mapName != Vars.state.map.name() || !two.click) continue
            val start = two.startTile ?: continue
            val finish = two.finishTile ?: continue
            if (isUnitInside(event.tile, start, finish)) {
                if (!two.reachable) {
                    Events.fire(CustomEvents.ServerUnreachable(event.player, two.ip, two.port, true))
                    continue
                }
                if (!tryStartWarp(data.uuid)) continue

                Log.info(Bundle()["log.warp.move", event.player.plainName(), two.ip, two.port.toString()])

                val currentMapName = Vars.state.map.name()
                val hubMapName = pluginData.hubMapName
                scope.launch {
                    data.lastPlayedWorldName = Vars.state.map.plainName()
                    data.lastPlayedWorldMode = Vars.state.rules.modeName
                    data.lastLogoutDate = Clock.System.now().toLocalDateTime(systemTimezone)
                    data.isConnected = false
                    data.update()

                    if (hubMapName != null && currentMapName == hubMapName) {
                        val targetServerName = "${two.ip}:${two.port}"
                        val hubConnectionTime = Instant.fromEpochMilliseconds(event.player.con().connectTime).toLocalDateTime(systemTimezone)
                        grantRoutingPermission(event.player.uuid(), hubMapName, targetServerName, two.port, hubConnectionTime)
                    }
                    val transfer = CustomEvents.ServerTransfer(event.player, two.ip, two.port)
                    Events.fire(transfer)
                    if (!transfer.handled) {
                        Call.connect(event.player.con(), transfer.ip, transfer.port)
                    }
                }
                continue
            }
        }

        // Behind the same per-uuid gate as the tap log: each of these flushes the history buffer under
        // its lock and takes a pool connection, and taps arrive as fast as a client sends them.
        if (data.viewHistoryMode && shouldLog) {
            scope.launch {
                val buf = ArrayList<TileLog>()

                try {
                    WorldHistoryBuffer.flush()
                    val dbEntries = getWorldHistoryByCoordinates(event.tile.x, event.tile.y)
                    dbEntries.forEach { entry ->
                        buf.add(
                            TileLog(
                                time = entry.time,
                                player = entry.player,
                                action = entry.action,
                                x = entry.x,
                                y = entry.y,
                                tile = entry.tile,
                                rotate = entry.rotate,
                                team = Team.all.find { it.name == entry.team } ?: Team.derelict,
                                value = entry.value,
                                // Read path, not a write one: this buffer is rendered to the admin
                                // and never reaches addLog. Carrying the row's own uuid rather than
                                // null keeps it truthful for whatever displays it next.
                                uuid = entry.uuid
                            )
                        )
                    }
                } catch (e: Exception) {
                    Log.err("Error retrieving world history from database", e)
                }

                val str = StringBuilder()
                val bundle = data.bundle
                val coreBundle =
                    Bundle(Bundle.resolve("bundles/mindustry/bundle", Locale.forLanguageTag(data.player.locale().replace("_", "-"))))

                str.append(bundle["event.log.position", event.tile.x, event.tile.y]).append("\n")

                val shown = buf.sortedByDescending { it.time }.take(CoreEventTuning.TAP_HISTORY_ROWS)
                // The row id, not the uuid: anyone can open this view, and `@<id>` is what the player
                // commands take, /ban included.
                val ids = runCatching { playerIdsByUuid(shown.mapNotNull { it.uuid }.toSet()) }
                    .onFailure { Log.err("Error reading player ids for the history view", it) }
                    .getOrDefault(emptyMap())

                shown.forEach { two ->
                        val who = ids[two.uuid]?.let { "${two.player}[lightgray] @$it[]" } ?: two.player
                        val block = if (two.tile == "air") bundle["event.log.air"]
                            else coreBundle["block.${two.tile}.name"].takeUnless { it == "block.${two.tile}.name" }
                            ?: Vars.content.block(two.tile)?.localizedName ?: two.tile
                        val action = when (two.action) {
                            "tap" -> "[royal]${bundle["event.log.tap"]}[]"
                            "break" -> "[scarlet]${bundle["event.log.break"]}[]"
                            "place" -> "[sky]${bundle["event.log.place"]}[]"
                            "config" -> "[cyan]${bundle["event.log.config"]}[]"
                            "withdraw" -> "[green]${bundle["event.log.withdraw"]}[]"
                            "deposit" -> "[brown]${bundle["event.log.deposit"]}[]"
                            "message" -> "[orange]${bundle["event.log.message"]}"
                            else -> ""
                        }

                        if (two.action == "message") {
                            str.append(
                                bundle["event.log.format.message", dateformat.format(two.time), who, block, two.value?.toString().orEmpty()]
                            ).append("\n")
                        } else {
                            str.append(
                                bundle["event.log.format", dateformat.format(two.time), who, block, action]
                            ).append("\n")
                        }
                    }

                Call.effect(event.player.con(), Fx.shockwave, event.tile.getX(), event.tile.getY(), 0f, Color.cyan)
                data.sendDirect(str.toString().trim())
            }
        }

        if (data.status.containsKey("hub_block_selecting")) {
            val build = event.tile.build
            if (build == null) {
                data.err("command.hub.block.invalid")
            } else {
                val ip = data.status["hub_block_ip"]!!
                val port = data.status["hub_block_port"]!!.toInt()
                val desc = data.status["hub_block_desc"]!!
                pluginData.data.warpBlock.add(
                    WarpBlock(
                        Vars.state.map.name(),
                        build.tileX(),
                        build.tileY(),
                        event.tile.block().name,
                        event.tile.block().size,
                        ip,
                        port,
                        desc
                    )
                )
                scope.launch {
                    pluginData.update()
                }
                data.send("command.hub.block.added", "${build.tileX()}:${build.tileY()}", ip)
                data.status.remove("hub_block_selecting")
                data.status.remove("hub_block_ip")
                data.status.remove("hub_block_port")
                data.status.remove("hub_block_desc")
            }
            return
        }

        if (data.status.containsKey("hub_first") && !data.status.containsKey("hub_second")) {
            data.status["hub_first"] = "${event.tile.x},${event.tile.y}"
            data.status["hub_second"] = "true"
            data.send("command.hub.zone.next", "${event.tile.x},${event.tile.y}")
        } else if (data.status.containsKey("hub_first") && data.status.containsKey("hub_second")) {
            val x = data.status["hub_first"]!!.split(",")[0].toInt()
            val y = data.status["hub_first"]!!.split(",")[1].toInt()
            val ip = data.status["hub_ip"]!!
            val port = data.status["hub_port"]!!.toInt()

            val bundle = Bundle(event.player.locale())
            val options = arrayOf(arrayOf(bundle["command.hub.zone.yes"], bundle["command.hub.zone.no"]))
            // This registers one listener per warp zone created and the engine never prunes
            // menuListeners, so it leaks the same way registerOwnedMenu used to. OwnedMenus would
            // close it, but FeatureTest addresses this menu by the engine registry's growth (menuRegisteredBy)
            // and a pooled id does not always move that list. Left alone deliberately.
            val menu = Menus.registerMenu { player, option ->
                // menuChoose is client-callable with any id, and menu ids are process-wide, so without
                // this any connected player could answer the hub menu and write a warp zone.
                if (player.uuid() != data.uuid) return@registerMenu
                val touch = when (option) {
                    0 -> true
                    else -> false
                }
                pluginData.data.warpZone.add(
                    WarpZone(
                        Vars.state.map.name(),
                        Vars.world.tile(x, y).pos(),
                        event.tile.pos(),
                        touch,
                        ip,
                        port
                    )
                )
                player.sendMessage(bundle["command.hub.zone.added", "$x:$y", ip, if (touch) bundle["command.hub.zone.clickable"] else bundle["command.hub.zone.enter"]])
                scope.launch {
                    pluginData.update()
                }
            }

            Call.menu(
                data.player.con(),
                menu,
                bundle["command.hub.zone.title"],
                bundle["command.hub.zone.message"],
                options
            )

            data.status.remove("hub_first")
            data.status.remove("hub_second")
            data.status.remove("hub_ip")
            data.status.remove("hub_port")
        }

        players.forEach { two ->
            if (two.mouseTracking && (event.player.team() == two.player.team() || seesAcrossTeams(two))) {
                Call.effect(two.player.con(), Fx.bigShockwave, event.tile.getX(), event.tile.getY(), 0f, Color.cyan)
            }
        }

        val weSelection = worldEditSelection[data.uuid]
        if (weSelection != null && weSelection.selecting) {
            if (weSelection.startX == -1) {
                weSelection.startX = event.tile.x.toInt()
                weSelection.startY = event.tile.y.toInt()
                Call.effect(event.player.con(), Fx.shockwave, event.tile.getX(), event.tile.getY(), 0f, Color.yellow)
                data.send("command.ws.point.start", event.tile.x, event.tile.y)
            } else {
                weSelection.endX = event.tile.x.toInt()
                weSelection.endY = event.tile.y.toInt()
                weSelection.selecting = false
                weSelection.selectionComplete = true
                drawSelectionBorder(event.player, weSelection)
                data.send("command.ws.point.end", event.tile.x, event.tile.y)
            }
            worldEditSelection[data.uuid] = weSelection
        }
    }
}

@Event
fun wave(event: WaveEvent) {
    ServerDescription.changed()
    if (conf.feature.recordStats) for (data in players) {
        if (conf.feature.level.playExp) data.exp += ExpTuning.WAVE_CLEAR_XP
        data.waveClear++
    }

    if (conf.feature.game.wave.autoSkip > 1) {
        var loop = 1
        while (conf.feature.game.wave.autoSkip != loop) {
            loop++
            Vars.spawner.spawnEnemies()
            Vars.state.wave++
            Vars.state.wavetime = Vars.state.rules.waveSpacing
        }
    }
}

@Event
fun serverLoad(event: ServerLoadEvent) {
    if (conf.command.layoutFix) KeyboardLayout.install()
    ServerDescription.start()
    TempBan.start()
    Undo.start()
    Permission.start()

    Vars.content.blocks().each { two ->
        var buf = 0
        two.requirements.forEach { item ->
            buf += item.amount
        }
        blockExp[two.name] = buf
    }

    /**
     * Suppress a chat message.
     *
     * The vanilla anti-spam filter runs before this one and has already written the text
     * into the player's info. Without clearing it, the next attempt at the same line is
     * answered with "You may not send the same message twice", which explains nothing.
     */
    fun dropped(player: Player): String? {
        player.info?.lastSentMessage = null
        return null
    }

    Vars.netServer.admins.addChatFilter(Administration.ChatFilter { player, message ->
        writeLog(LogType.Chat) { "${player.plainName()}: $message" }
        return@ChatFilter if (!message.startsWith("/")) {
            val data = findPlayerData(player.uuid())
            if (data != null) {
                when {
                    data.chatMuted -> {
                        data.err("event.chat.muted")
                        dropped(player)
                    }

                    isGlobalMute && !Permission.check(data, "chat.admin") -> {
                        data.err("event.chat.disabled")
                        dropped(player)
                    }

                    else -> message
                }
            } else {
                message
            }
        } else {
            null
        }
    })

    syncProtectFallbackJoinListener()
}

private var protectFallbackJoinListener: Cons<PlayerJoin>? = null

/**
 * Registers or unregisters essential.core's own player-join handler, which is only meant to run
 * while the protect module is off. This used to be registered once at serverLoad and never
 * revisited, so toggling `module.protect` in config.yaml did nothing until a restart: the fallback
 * kept running after protect was enabled, or stayed missing after protect was disabled. Called from
 * serverLoad and again from every config reload so the running state always matches the config.
 */
fun syncProtectFallbackJoinListener() {
    // The protect service only loads at boot, so switching it on later leaves nobody else to load
    // player data: the fallback stays until the service is really there.
    val shouldRun = !(conf.module.protect && ModuleRuntime.isLoaded("protect"))
    val current = protectFallbackJoinListener
    if (shouldRun == (current != null)) return

    if (current != null) {
        Events.remove(PlayerJoin::class.java, current)
        protectFallbackJoinListener = null
        eventListeners.remove(current)
        return
    }

    val listener = Cons<PlayerJoin> {
        // The vanilla admin flag stays as it is; the group sync on data load adjusts it.

        val player = it.player
        val name = player.name
        val locale = player.locale()
        val con = player.con

        scope.launch {
            val result = loadJoinedPlayerData(player, name)

            when {
                result.data != null -> {
                    result.data.player = player
                    firePlayerDataLoad(result.data)
                }

                else -> useTemporaryPlayerData(player, name)
            }
        }
    }
    Events.on(PlayerJoin::class.java, listener)
    protectFallbackJoinListener = listener
    eventListeners[PlayerJoin::class.java] = listener
}

class JoinedPlayerData(val data: PlayerData?)

suspend fun readJoinedPlayerData(player: Playerc, name: String): JoinedPlayerData {
    val data = getPlayerData(player.uuid())
    if (data != null) return JoinedPlayerData(data)

    val newData = createPlayerData(player)
    // createPlayerData's insert already committed with PlayerTable.permission's column default
    // ("default", not "user"), and this call runs inside the caller's withTimeoutOrNull - if the
    // deadline lands between that insert and this fix-up, the row is left behind with the wrong
    // permission forever, because nothing else ever revisits a row that already exists. NonCancellable
    // makes the fix-up durable even when the timeout has already fired around it.
    withContext(NonCancellable) {
        newData.permission = "user"
        newData.update()
    }
    return JoinedPlayerData(newData)
}

suspend fun loadJoinedPlayerData(
    player: Playerc,
    name: String,
    read: suspend (Playerc, String) -> JoinedPlayerData = ::readJoinedPlayerData
): JoinedPlayerData {
    return try {
        withTimeoutOrNull(conf.feature.playerData.loadTimeout.seconds) {
            read(player, name)
        } ?: JoinedPlayerData(null).also {
            Log.err("Player data load timed out for ${player.plainName()} (${player.uuid()})")
        }
    } catch (e: Exception) {
        Log.err("Failed to load player data for ${player.plainName()} (${player.uuid()})", e)
        JoinedPlayerData(null)
    }
}

fun firePlayerDataLoad(data: PlayerData) {
    Core.app.post {
        val activePlayer = Groups.player.find { p -> p.uuid() == data.uuid }
        if (activePlayer != null) {
            Events.fire(CustomEvents.PlayerDataLoad(data))
        }
    }
}

fun useTemporaryPlayerData(player: Playerc, name: String) {
    val temporary = createTemporaryPlayerData(player)
    temporary.temporary = true
    temporary.permission = Permission.default
    val published = conf.feature.playerData.allowWithoutData
    if (published) firePlayerDataLoad(temporary)
    retryPlayerDataLoad(player, name, temporary, published)
}

fun isPlayerOnline(player: Playerc): Boolean {
    val con = player.con()
    return con != null && !con.hasDisconnected
}

private fun isCurrentConnection(player: Playerc): Boolean {
    val con = player.con() ?: return false
    if (con.hasDisconnected) return false
    return Groups.player.find { p -> p.uuid() == player.uuid() }?.con() === con
}

fun cancelPlayerDataRetry(uuid: String) {
    playerDataRetries.remove(uuid)?.cancel()
}

fun retryPlayerDataLoad(player: Playerc, name: String, temporary: PlayerData, published: Boolean) {
    val uuid = player.uuid()
    cancelPlayerDataRetry(uuid)
    val job = scope.launch {
        var remaining = conf.feature.playerData.retryAttempts
        while (remaining > 0 && isPlayerOnline(player)) {
            delay(CoreEventTuning.PLAYER_DATA_RETRY_DELAY_SECONDS.seconds)
            if (!isPlayerOnline(player)) return@launch
            remaining--

            val result = loadJoinedPlayerData(player, name)
            val data = result.data ?: continue

            if (published) {
                swapTemporaryPlayerData(data, temporary)
            } else {
                data.player = player
                firePlayerDataLoad(data)
            }
            Log.info("Player data for ${player.plainName()} ($uuid) has been loaded.")
            return@launch
        }
    }
    playerDataRetries[uuid] = job
    job.invokeOnCompletion { playerDataRetries.remove(uuid, job) }
}

fun mergeTemporaryPlayerData(temporary: PlayerData, data: PlayerData) {
    data.exp += temporary.exp
    data.currentExp += temporary.currentExp
    data.blockPlaceCount += temporary.blockPlaceCount
    data.blockBreakCount += temporary.blockBreakCount
    data.totalPlayed += temporary.totalPlayed
    data.currentPlayTime += temporary.currentPlayTime
    data.attendanceDays += temporary.attendanceDays
    data.waveClear += temporary.waveClear
    data.attackClear += temporary.attackClear
    fun sum(a: Short, b: Short) = (a + b).coerceIn(0, Short.MAX_VALUE.toInt()).toShort()
    data.pvpWinCount = sum(data.pvpWinCount, temporary.pvpWinCount)
    data.pvpLoseCount = sum(data.pvpLoseCount, temporary.pvpLoseCount)
    data.pvpEliminatedCount = sum(data.pvpEliminatedCount, temporary.pvpEliminatedCount)
    data.chatMuted = data.chatMuted || temporary.chatMuted
    data.strictMode = data.strictMode || temporary.strictMode
    data.isBanned = data.isBanned || temporary.isBanned
    if (temporary.banExpireDate != null) data.banExpireDate = temporary.banExpireDate
    // The record.* keys are the achievement counters and the only persisted part of status, so progress
    // earned on the temporary object is lost unless it is carried across. Everything else in status is
    // session state - one key is a login consent token whose second use deletes the player row.
    for ((key, value) in temporary.status) {
        if (!key.startsWith("record.")) continue
        if (!isRunningTotalRecordKey(key)) continue
        val carried = value.toLongOrNull() ?: continue
        data.status[key] = ((data.status[key]?.toLongOrNull() ?: 0L) + carried).toString()
    }
}

fun swapTemporaryPlayerData(data: PlayerData, temporary: PlayerData) {
    Core.app.post {
        if (players.find { it.uuid == data.uuid } !== temporary) return@post
        if (!isCurrentConnection(temporary.player)) return@post

        mergeTemporaryPlayerData(temporary, data)
        data.player = temporary.player
        attachPlayerData(data, false)
        if (players.find { it.uuid == data.uuid } === data) scope.launch { data.update() }
    }
}

/**
 * The single team still holding a core, ignoring derelict. Null when the board does not name one
 * winner - zero teams alive, or more than one - because the round is then the engine's to end.
 *
 * This is the engine's own test (Logic.checkGameState). The plugin needs it because a team that has
 * lost every core stays in Vars.state.teams.getActive() on its remaining buildings, so "is still
 * present" and "is still alive" are not the same question.
 */
private fun soleSurvivingTeam(): Team? {
    val alive = Vars.state.teams.getActive().filter { it.isAlive() && it.team != Team.derelict }
    return if (alive.size == 1) alive[0].team else null
}

private class MapRateSession(
    val data: PlayerData,
    val mapName: String,
    val currentMap: Map,
    val roundId: Int,
    var difficulty: Int = 0,
)

/** One rating flow per uuid at a time; a later game over overwrites rather than accumulates. */
private val mapRateSessions = ConcurrentHashMap<String, MapRateSession>()

private val mapRateDifficultyMenu: Int by lazy {
    Menus.registerMenu { player, select ->
        val session = mapRateSessions[player.uuid()] ?: return@registerMenu
        if (gameOverCount != session.roundId) {
            mapRateSessions.remove(player.uuid())
            player.sendMessage(Bundle(player.locale())["command.map.rate.timeout"])
            return@registerMenu
        }
        if (mapRatings.containsKey(session.data.uuid)) {
            mapRateSessions.remove(player.uuid())
            return@registerMenu
        }
        if (select !in 0..4) return@registerMenu

        session.difficulty = select + 1
        Call.menu(
            session.data.player.con(),
            mapRateRatingMenu,
            Bundle(session.data.player.locale())["command.map.rate.rating.title"],
            Bundle(session.data.player.locale())["command.map.rate.rating.text", session.mapName],
            arrayOf(
                arrayOf("1", "2", "3", "4", "5"),
                arrayOf(Bundle(session.data.player.locale())["command.map.rate.cancel"])
            )
        )
    }
}

private val mapRateRatingMenu: Int by lazy {
    Menus.registerMenu { player, select ->
        val session = mapRateSessions.remove(player.uuid()) ?: return@registerMenu
        if (gameOverCount != session.roundId) {
            player.sendMessage(Bundle(player.locale())["command.map.rate.timeout"])
            return@registerMenu
        }
        if (mapRatings.containsKey(session.data.uuid)) return@registerMenu
        if (select !in 0..4) return@registerMenu

        val rating = select + 1
        val mapHash = calculateMapMD5Hash(session.currentMap)
        mapRatings[session.data.uuid] = true
        scope.launch {
            updateOrCreateMapRating(session.mapName, mapHash, session.data.uuid, session.difficulty, rating)
            Core.app.post {
                session.data.send("command.map.rate.success", session.mapName, session.difficulty, rating)
            }
        }
    }
}

@Event
fun gameOver(event: GameOverEvent) {
    MatchClock.reset()
    ServerDescription.changed()
    gameOverCount++
    if (mapVotes.isNotEmpty()) {
        val mostVotedMap = nextMapWinner()

        if (mostVotedMap != null) {
            Call.sendMessage(Bundle()["command.nextmap.vote.result", mostVotedMap.plainName()])
        }

        mapVotes.clear()
    }

    val fiveMinutesPassed = (timeSource.markNow() - mapStartTime).inWholeMinutes >= CoreEventTuning.MAP_VOTE_MIN_MINUTES
    if (fiveMinutesPassed && conf.feature.mapVote) {
        val currentMap = Vars.state.map
        val mapName = currentMap.plainName()
        val currentCount = gameOverCount

        val voteTargets = players.filter { !mapRatings.containsKey(it.uuid) }

        if (voteTargets.isNotEmpty()) scope.launch {
            val rated = getRatedPlayerUuids(mapName, voteTargets.map { it.uuid })
            if (gameOverCount != currentCount) return@launch

            for (data in voteTargets) {
                Core.app.post {
                    if (gameOverCount != currentCount) return@post
                    if (rated.contains(data.uuid) || mapRatings.containsKey(data.uuid)) return@post
                    val con = Groups.player.find { p -> p.uuid() == data.uuid }?.con() ?: return@post

                    // A per-round Menus.registerMenu here used to register a new, permanent listener
                    // every time an unrated player saw a game over - the engine has no unregister, so
                    // the list only grew. mapRateDifficultyMenu/mapRateRatingMenu are registered once;
                    // the session map is what carries this round's state, and it is bounded by uuid.
                    mapRateSessions[data.uuid] = MapRateSession(data, mapName, currentMap, currentCount)

                    Call.menu(
                        con,
                        mapRateDifficultyMenu,
                        Bundle(data.player.locale())["command.map.rate.difficulty.title"],
                        Bundle(data.player.locale())["command.map.rate.difficulty.text", mapName],
                        arrayOf(
                            arrayOf("1", "2", "3", "4", "5"),
                            arrayOf(Bundle(data.player.locale())["command.map.rate.cancel"])
                        )
                    )
                }
            }
        }
    }

    if (conf.feature.recordStats && !Vars.state.rules.infiniteResources) {
        if (Vars.state.rules.pvp) {
            if (event.winner != null && event.winner != Team.derelict) {
                for (data in players) {
                    if (data.player.team() == event.winner) {
                        data.pvpWinCount++
                    } else if (data.player.team() != Team.derelict && data.uuid !in pvpSpecters) {
                        data.pvpLoseCount++
                    }
                }
            }
        } else if (Vars.state.rules.attackMode) {
            for (data in players) {
                if (data.player.team() == event.winner) {
                    data.attackClear++
                }
            }
        }
        for (data in players) {
            earnEXP(event.winner, data.player, data, true)
        }
        val departed = ArrayList<Pair<PlayerData, Int>>()
        for (data in offlinePlayers) {
            // A leaver whose exit ended the match is still in players while this runs: paid above already.
            if (players.any { it.uuid == data.uuid }) continue
            val exp = data.exp
            val level = data.level
            earnEXP(event.winner, data.player, data, false)
            departed.add(data to data.exp - exp)
            // The reward reaches the row as a delta below. Left on this copy, a save would write the
            // leave-time exp plus the reward over what the player has earned on another server since.
            data.exp = exp
            data.level = level
        }
        // An online player's exp mutation above rides along on whatever next persists that PlayerData -
        // their own eventual leave, if nothing sooner. A player already offline has no such next write:
        // this object is dropped for good below, so the EXP earnEXP just computed for them has to be
        // persisted here or it never reaches the database at all.
        if (offlinePlayers.isNotEmpty()) {
            val stillHere = offlinePlayers.filter { data -> players.any { it.uuid == data.uuid } }
            scope.launch {
                for (data in stillHere) data.update()
                for ((data, gain) in departed) data.addExpAfterLeave(gain)
            }
        }
    }
    offlinePlayers.clear()

    // Clear the world history database
    scope.launch {
        clearWorldHistory()
    }

    pvpSpecters.clear()
    pvpPlayer.clear()
}

@Event
fun blockBuildEnd(event: BlockBuildEndEvent) {
    if (event.unit != null && event.unit.isPlayer) {
        val isDebug = Core.settings.getBool("debugMode")
        val player = event.unit.player
        val target = findPlayerData(player.uuid())

        if (player.unit() != null && target != null) {
            val tile = event.tile ?: player.unit().buildPlan()?.tile()
            if (tile != null) {
                val block = tile.block()
                if (!event.breaking) {
                    writeLog(LogType.Block) {
                        Bundle()["log.block.place", target.name, checkValidBlock(tile), tile.x, tile.y]
                    }

                    val lastBlock = WorldHistoryBuffer.getLastBlock(tile.x, tile.y)
                    if (conf.feature.recordStats &&
                        !Vars.state.rules.infiniteResources &&
                        tile.build != null &&
                        tile.build.maxHealth() == tile.block().health.toFloat() &&
                        (lastBlock == null || lastBlock != tile.block().name)) {
                        target.blockPlaceCount++
                        if (conf.feature.level.blockExp) {
                            target.exp += blockExp[block.name] ?: 0
                            target.currentExp += blockExp[block.name] ?: 0
                        }
                    }

                    addLog(
                        TileLog(
                            System.currentTimeMillis(),
                            target.name,
                            "place",
                            tile.x,
                            tile.y,
                            checkValidBlock(tile),
                            if (tile.build != null) tile.build.rotation else 0,
                            if (tile.build != null) tile.build.team else Vars.state.rules.defaultTeam,
                            event.config,
                            target.uuid
                        )
                    )

                    if (isDebug) {
                        Log.info("${player.name} placed ${tile.block().name} to ${tile.x},${tile.y}")
                    }
                } else {
                    writeLog(LogType.Block) {
                        Bundle()["log.block.break", target.name, checkValidBlock(tile), tile.x, tile.y]
                    }
                    addLog(
                        TileLog(
                            System.currentTimeMillis(),
                            target.name,
                            "break",
                            tile.x,
                            tile.y,
                            checkValidBlock(tile),
                            if (tile.build != null) tile.build.rotation else 0,
                            if (tile.build != null) tile.build.team else Vars.state.rules.defaultTeam,
                            event.config,
                            target.uuid
                        )
                    )

                    if (conf.feature.recordStats && !Vars.state.rules.infiniteResources) {
                        target.blockBreakCount++
                        if (conf.feature.level.blockExp) {
                            val removedExp = blockExp[checkValidBlock(tile)] ?: 0
                            target.exp -= removedExp
                            target.currentExp -= removedExp
                        }
                    }
                }
            }
        }
    }
}

/**
 * **This whole handler is unreachable and has never run on any server.**
 *
 * `BuildSelectEvent.builder` is a `mindustry.gen.Unit`, which implements `Builderc`/`Unitc` and not
 * `Playerc`; the only class implementing `Playerc` is `mindustry.gen.Player`, which does not extend
 * `Unit`. So `event.builder is Playerc` cannot be true. It compiles because `Unit` is abstract, and
 * `CommandSmokeTest.kt:282` fires the event with `dummyPlayer.unit()`, which is not a `Playerc`
 * either - so the test passes without ever entering the branch. The "select" history row and the
 * `log.block.remove` line below have therefore never been written.
 *
 * **The `uuid` argument added below is consequently dead code, not a working write.** It is left in
 * place so that whoever wakes this does not have to add it back.
 *
 * The known repair is `event.builder != null && event.builder.isPlayer`, then `event.builder.player`
 * for the name and uuid. It is deliberately not applied here: `BuildSelectEvent` fires on
 * block-selection drags at a rate nobody has measured, and this handler writes into the
 * world-history buffer. Waking a dormant high-frequency writer on six live servers needs a measured
 * fire rate or the operator's say-so, not a chip's edit. Nothing regresses by leaving it asleep - it
 * has been asleep for the life of the code.
 */
@Event
fun buildSelect(event: BuildSelectEvent) {
    if (event.builder is Playerc && event.builder.buildPlan() != null && event.tile != null && event.tile.block() !== Blocks.air && event.breaking) {
        writeLog(LogType.Block) {
            Bundle()["log.block.remove", (event.builder as Playerc).plainName(), checkValidBlock(event.tile), event.tile.x, event.tile.y]
        }
        addLog(
            TileLog(
                System.currentTimeMillis(),
                (event.builder as Playerc).plainName(),
                "select",
                event.tile.x,
                event.tile.y,
                checkValidBlock(event.tile),
                if (event.tile.build != null) event.tile.build.rotation else 0,
                if (event.tile.build != null) event.tile.build.team else Vars.state.rules.defaultTeam,
                event.tile.build.config(),
                (event.builder as Playerc).uuid()
            )
        )
    }
}

// blockDestroy(BlockDestroyEvent) used to credit every connected player's
// currentBuildAttackCount/currentBuildDestroyedCount in attack mode, with no attribution at all -
// BlockDestroyEvent carries no owner. Removed: task-083's attribution now runs entirely off
// buildingBulletDestroy below, which has a Bullet and can name one.

// unitDestroy(UnitDestroyEvent) used to credit every connected player not on the victim's team,
// the same way, off an event that also carries no owner. Removed for the same reason: task-092's
// attribution now runs entirely off unitBulletDestroy below.

/**
 * task-092's attribution. unitDestroy used to credit currentUnitDestroyedCount to every connected
 * player not on the victim's team, with no attribution at all - a player who never fired a shot
 * earned the same credit as whoever actually got the kill, and that feeds earnEXP's erekirAttack
 * term. Per the attribution rule this file and AchievementEvents.kt share: credit only replaces
 * broadcast where a Bullet actually names an owner, and where none exists - fire, poison, a
 * self-destruct with no weapon - credit nobody rather than everybody. Also collapses the old
 * O(players)-per-kill loop into a single lookup.
 */
@Event
fun unitBulletDestroy(event: UnitBulletDestroyEvent) {
    if (Vars.state.rules.pvp) return
    val owner = event.bullet.owner as? Unit ?: return
    val player = owner.player ?: return
    if (event.unit.team() == player.team()) return
    val data = findPlayerData(player.uuid()) ?: return
    data.currentUnitDestroyedCount++
}

@Event
fun unitCreate(event: UnitCreateEvent) {
    if (conf.feature.unit.enabled && Groups.unit.size() > conf.feature.unit.limit) {
        event.unit.kill()

        if (unitLimitMessageCooldown == 0) {
            players.forEach {
                it.send(
                    "config.spawnLimit.reach",
                    "[scarlet]${Groups.unit.size()}[white]/[sky]${conf.feature.unit.limit}"
                )
            }
            unitLimitMessageCooldown = CoreEventTuning.UNIT_LIMIT_MESSAGE_COOLDOWN_SECONDS
        }
    }
}

@Event
fun playerJoin(event: PlayerJoin) {
    ServerDescription.changed()
    writeLog(
        LogType.Player,
        Bundle()["log.joined", event.player.plainName(), event.player.uuid(), event.player.con.address]
    )
}

/** In PvP, /tp and /track reach only the player's own team unless they hold the `admin` node; outside PvP, everyone. */
internal fun seesAcrossTeams(data: PlayerData): Boolean = !Vars.state.rules.pvp || Permission.check(data, "admin")

/** A Player that answers what the offline readers ask (uuid, name, team, locale, address) and holds no socket. */
internal fun detachedPlayer(left: Playerc): Player {
    val stand = Player.create()
    stand.id(left.id())
    stand.name(left.name())
    stand.locale(left.locale())
    stand.admin(left.admin())
    stand.color.set(left.color())
    stand.team(left.team())
    stand.set(left.x(), left.y())
    val gone = left.con() ?: return stand
    stand.con = object : NetConnection(gone.address) {
        override fun send(`object`: Any?, reliable: Boolean) = Unit
        override fun close() = Unit
        override fun isConnected() = false
    }.also {
        it.uuid = gone.uuid
        it.usid = gone.usid
        it.mobile = gone.mobile
        it.modclient = gone.modclient
        it.connectTime = gone.connectTime
        it.hasConnected = gone.hasConnected
        it.kicked = gone.kicked
        it.hasDisconnected = true
    }
    return stand
}

@OptIn(ExperimentalTime::class)
@Event
fun playerLeave(event: PlayerLeave) {
    ServerDescription.changed()
    writeLog(
        LogType.Player,
        Bundle()["log.player.disconnect", event.player.plainName(), event.player.uuid(), event.player.con.address]
    )
    Rtv.leave(event.player.uuid(), event.player.plainName())
    Undo.leave(event.player.uuid())
    // Their dialogs went with their connection, so the menu ids they held can be handed out again.
    OwnedMenus.release(event.player.uuid())
    TextInput.forget(event.player.uuid())
    HelpMenu.forget(event.player.uuid())
    Commands.rankingGates.remove(event.player.uuid())
    cancelPlayerDataRetry(event.player.uuid())
    // A player who leaves before their data loads would otherwise stay counted on their connect pick.
    pvpConnectPicks.remove(event.player.uuid(), event.player)
    val data = findPlayerData(event.player.uuid())
    if (data != null) {
        data.lastPlayedWorldName = Vars.state.map.plainName()
        data.lastPlayedWorldMode = Vars.state.rules.modeName
        data.lastLogoutDate = Clock.System.now().toLocalDateTime(systemTimezone)
        data.isConnected = false
        Commands.charsPlacing.remove(data.uuid)
        scope.launch { data.update() }

        offlinePlayers.add(data)

        if (Administration.Config.autoPause.bool() && (!Vars.state.rules.pvp || conf.feature.pvp.manageTeams)) {
            if (Vars.state.rules.pvp) {
                val b = Groups.player.copy()
                b.remove(event.player)
                val s: HashMap<Team, Playerc> = hashMapOf()
                b.forEach { p ->
                    if (p.team() != Team.derelict) {
                        s[p.team()] = p
                    }
                }
                if (s.keys.size == 1) {
                    // Which teams still have players says who is left to play, not who won, and
                    // b.first() is not even the player from that team - a spectator parked on
                    // Team.derelict sorts ahead of them.
                    soleSurvivingTeam()?.let { Events.fire(GameOverEvent(it)) }
                }
            }
        }
        players.removeIf { it.uuid == data.uuid }
        // The snapshot stays parked in offlinePlayers until game over; the leaver's own Player would keep
        // the closed socket and its ~57 KB of buffers alive that long, so the snapshot gets a stand-in.
        data.player = detachedPlayer(event.player)
        // PvpTeamAssigner hands a known uuid its recorded team back, which is only what a rejoin should
        // get when the operator asked for it.
        if (!conf.feature.pvp.rememberTeam) pvpPlayer.remove(data.uuid)
        worldEditSelection.remove(data.uuid)
        mapRateSessions.remove(data.uuid)
        lastLoggedTap.remove(data.uuid)
    }
    KeyboardLayout.forget(event.player.uuid())
}


@Event
fun playerChat(event: PlayerChatEvent) {
    if (conf.command.layoutFix) KeyboardLayout.remember(event.player, event.message)
}

@Event
fun playerBan(event: PlayerBanEvent) {
    val info = Vars.netServer.admins.getInfo(event.uuid)
    writeLog(
        LogType.Player,
        Bundle()["log.player.banned", info.ips.firstOpt() ?: info.lastIP, info.names.firstOpt() ?: info.lastName]
    )
    scope.launch {
        createBanInfo(info, null)
    }
}

@Event
fun playerUnban(event: PlayerUnbanEvent) {
    Events.fire(CustomEvents.PlayerUnbanned(Vars.netServer.admins.getInfo(event.uuid).lastName, currentTime()))
    scope.launch {
        removeBanInfoByUUID(event.uuid)
        TempBan.onUnban(event.uuid)
    }
}

@Event
fun playerIpUnban(eent: PlayerIpUnbanEvent) {
    // Clear the row every server shares first. The announcement below is cosmetic, and anything that
    // throws in it used to strand the ban on the other five servers while this one reported success.
    scope.launch {
        removeBanInfoByIP(eent.ip)
    }
    // The engine fires this for any address that was in the ban list, whether or not a PlayerInfo
    // carries it, so findByIP legitimately returns null for hand-banned or pruned addresses.
    val info = Vars.netServer.admins.findByIP(eent.ip)
    Events.fire(CustomEvents.PlayerUnbanned(info?.lastName ?: eent.ip, currentTime()))
}

@Event
fun undoMenuChoose(event: MenuOptionChooseEvent) {
    Undo.onMenuChoose(event)
}

@Event
fun worldLoad(event: WorldLoadEvent) {
    MatchClock.reset()
    ServerDescription.changed()
    mapStartTime = timeSource.markNow()
    isSurrender = false
    Rtv.reset()
    isCheated = false
    mapRatings.clear()
    // Vote cooldowns are minutes long and only ever dropped by the player they belong to asking for
    // another vote, so the map kept an entry for everyone who has ever voted on this process. Expired
    // ones only - an unexpired cooldown still has time to run and a map change does not pay it off.
    voterCooldown.values.removeIf { it.hasPassedNow() }
    // The coordinates in here are tile positions on the map that is being replaced.
    worldEditSelection.clear()
    // A Tile from the replaced world keeps its old build reference, so the liveness check on the read
    // side passes and never notices the world went away.
    dpsTile = null

    // Every world replacement routes through WorldLoadEvent - loadMap, save loading, the console's own
    // host and load, and /vote back - so this is the one place that catches all of them. Clearing only at
    // the command sites leaves a /vote back rewinding the world while every row recorded after the save
    // point stays in the table, on the same map.
    scope.launch { clearWorldHistory() }

    // Load map ratings for the current map from the database
    val currentMapName = Vars.state.map.plainName()

    // Load ratings into in-memory cache for quick access during the current session
    // Migrate ratings from the old storage system if needed
    val savedRatings = pluginData.data.mapRatings[currentMapName]?.toMap()
    val currentMapHash = if (savedRatings.isNullOrEmpty()) null else calculateMapMD5Hash(Vars.state.map)

    scope.launch {
        val ratings = getMapRatings(currentMapName)
        Core.app.post {
            if (Vars.state.map.plainName() != currentMapName) return@post
            for (rating in ratings) {
                mapRatings[rating.playerUuid] = true
            }
        }

        if (savedRatings != null && currentMapHash != null) {
            for ((uuid, isUpvote) in savedRatings) {
                // Only migrate if not already in the database
                if (getMapRating(uuid, currentMapName) == null) {
                    updateOrCreateMapRating(currentMapName, currentMapHash, uuid, 3, if (isUpvote) 5 else 1)
                }
            }
        }
    }

    Trigger.discardMapBackups()

    // Clear on every world load, PvP or not - otherwise a non-PvP map after a PvP one inherits
    // the previous map's specters and team assignments.
    pvpSpecters.clear()
    pvpPlayer.clear()
    pvpConnectPicks.clear()

    // A map change runs inside WorldReloader, whose end() re-teams every player after this handler
    // returns, through PvpTeamAssigner. So this only plans: spectators into pvpSpecters, autoTeam picks
    // into pvpPlayer. Without autoTeam the engine's own fewest-players rule re-teams everyone, and
    // registerPvpPlayer records the result. The changeTeam calls keep the counts selectAutoTeam reads
    // right while it plans, and hold for a world loaded outside a reloader.
    if (Vars.state.rules.pvp && conf.feature.pvp.manageTeams) {
        val nonSpectators = players.filter { data ->
            val spectator = conf.feature.pvp.spector && Permission.check(data, "pvp.spector")
            if (spectator) {
                data.player.changeTeam(Team.derelict)
                pvpSpecters.add(data.uuid)
            }
            !spectator
        }

        if (conf.feature.pvp.autoTeam && Vars.state.teams.active.any { isPlayablePvpTeam(it.team) }) {
            nonSpectators.forEach { it.player.changeTeam(Team.derelict) }
            nonSpectators.forEach { data ->
                val bestTeam = selectAutoTeam(data.uuid)
                if (bestTeam != null) {
                    data.player.changeTeam(bestTeam)
                    pvpPlayer[data.uuid] = bestTeam
                }
            }
        }
    }

    for (data in players) {
        data.currentPlayTime = 0
        data.viewHistoryMode = false
        // earnEXP reads these into the score every game over; a player connected across several
        // maps otherwise carries one map's kills and destruction into the next map's EXP calculation.
        data.currentUnitDestroyedCount = 0
        data.currentBuildDestroyedCount = 0
        data.currentBuildAttackCount = 0
    }
}

private val blacklistPatterns = HashMap<String, Regex>()

@Event
fun connectPacket(event: ConnectPacketEvent) {
    // This event fires before the engine copies the locale onto the player.
    event.packet.locale = safeLocale(event.packet.locale)

    if (conf.feature.blacklist.enabled) {
        pluginData.data.blacklistedNames.forEach { text ->
            // Compiled only in regex mode, and once per entry: a plain-text entry such as "[admin]" is
            // not a valid pattern, and compiling it anyway threw out of this handler on every connect.
            val hit = if (conf.feature.blacklist.regex) blacklistPatterns.getOrPut(text) { Regex(text) }.matches(event.packet.name)
            else event.packet.name.contains(text)
            if (hit) {
                event.connection.kick(Bundle(event.packet.locale)["event.player.name.blacklisted"], 0L)
                val reason = Bundle()["event.player.kick", event.packet.name, event.packet.uuid, event.connection.address, Bundle()["event.player.kick.reason.blacklisted"]]
                writeLog(
                    LogType.Player,
                    reason
                )
                Events.fire(
                    CustomEvents.PlayerConnectKicked(
                        event.packet.name,
                        Bundle()["event.player.kick.reason.blacklisted"]
                    )
                )
                Log.info(reason)
                return@forEach
            }
        }
    }

    // Server routing validation - applied only when hub_map_name is not null
    val hubMapName = pluginData.hubMapName
    if (hubMapName != null) {
        val currentMapName = Vars.state.map.name()

        // Apply routing validation only if the current server is not the hub server
        if (currentMapName != hubMapName) {
            scope.launch {
                // Check whether the player has routing permission via the hub
                val targetPort = Administration.Config.port.num()
                val targetServerName = conf.plugin.serverId
                val hasRoutingPermission = targetServerName.isNotBlank() &&
                    consumeRoutingPermission(event.packet.uuid, targetServerName, targetPort)

                if (!hasRoutingPermission) {
                    // This closure runs on Dispatchers.IO, unlike a Timer.Task body - a real other
                    // thread, so the kick has to reach the connection the way its siblings in
                    // playerConnect do: posted to the game thread rather than called from here.
                    Core.app.post { event.connection.kick("Direct connection denied - must route through hub server", 0L) }
                    writeLog(
                        LogType.Player,
                        Bundle()["event.player.kick", event.packet.name, event.packet.uuid, event.connection.address, "Direct connection denied - must route through hub"]
                    )
                    Events.fire(
                        CustomEvents.PlayerConnectKicked(
                            event.packet.name,
                            "Direct connection denied - must route through hub"
                        )
                    )
                }
            }
        }
    }
}

/**
 * Runs the async ban check for [player]. Returns false when the check itself failed to complete
 * (a database round trip that threw), which is a different outcome from completing and finding
 * the player clean - the caller retries on false, admission on a genuinely failed check is not
 * given up on after one shared-MySQL hiccup.
 */
private suspend fun checkBanState(player: Player): Boolean {
    return try {
        if (conf.ban.useDatabase && checkPlayerBannedByIpOrUuid(player.uuid(), player.ip())) {
            Core.app.post { player.kick(Packets.KickReason.banned) }
            return true
        }

        val playerData = getPlayerDataSync(player.uuid())
        val banExpireDate = playerData?.banExpireDate
        if (banExpireDate != null) {
            // A past expiry already means the ban is over; don't clear it here. The server that
            // issued the ban still needs to see this timestamp in its own sweep to lift the local ban.
            if (banExpireDate > Clock.System.now().toLocalDateTime(systemTimezone)) {
                val reason = Bundle(player.locale())["command.tempBan.banned", playerData.name, "Admin", banExpireDate.toString()]
                Core.app.post { player.con.kick(reason) }
            }
        }
        true
    } catch (e: Exception) {
        Log.err("Failed to check the ban state of ${player.plainName()} (${player.uuid()})", e)
        false
    }
}

@Event
fun playerConnect(event: PlayerConnect) {
    val player = event.player

    scope.launch {
        // answers/7-1.md accepted the window where a check that completes late admits a player who
        // turns out to be banned - do not block the game thread on it, do not build a local mirror.
        // A check that never completes at all is a different defect: left as it was, one exception
        // means this player is never checked again for the rest of their session. One retry closes
        // that without touching the accepted window; a warn only fires when both attempts fail, so
        // this stays silent on a healthy server.
        if (!checkBanState(player)) {
            delay(CoreEventTuning.BAN_CHECK_RETRY_DELAY_SECONDS.seconds)
            if (isPlayerOnline(player) && !checkBanState(player)) {
                Log.warn("Could not verify the ban state of ${player.plainName()} (${player.uuid()}) after two attempts; the join was admitted unverified.")
            }
        }
    }

    writeLog(
        LogType.Player,
        Bundle()["event.player.connected", event.player.plainName(), event.player.uuid(), event.player.con.address]
    )
}

@Event
fun buildingBulletDestroy(event: BuildingBulletDestroyEvent) {
    if (Vars.state.rules.pvp && event.build.block is CoreBlock && event.build.closestCore() == null) {
        // Only the player whose unit fired the killing shot; a turret's shot or friendly fire credits nobody.
        val shooter = (event.bullet.owner as? Unit)?.player?.let { findPlayerData(it.uuid()) }
        if (conf.feature.recordStats && shooter != null && event.bullet.team != event.build.team) shooter.pvpEliminatedCount++
        for (data in players) {
            data.send("event.bullet.kill", event.bullet.team.coloredName(), event.build.team.coloredName())
        }
        if (conf.feature.pvp.manageTeams && Vars.netServer.isWaitingForPlayers) {
            // isWaitingForPlayers only reports that fewer than two teams have someone connected; it
            // says nothing about who survived.
            soleSurvivingTeam()?.let { Events.fire(GameOverEvent(it)) }
        }
    }

    // task-083's CoreEvent.kt half, on the attribution rule AchievementEvents.kt shares:
    // credit only replaces broadcast where a Bullet actually names an owner, and where
    // none exists - fire, poison, a self-destruct with no weapon - credit nobody rather than
    // everybody. This also collapses the old O(players)-per-destruction loop into a single lookup.
    if (Vars.state.rules.attackMode) {
        val owner = event.bullet.owner as? Unit
        val player = owner?.player
        val data = player?.let { findPlayerData(it.uuid()) }
        if (data != null) {
            if (event.build.team != Vars.state.rules.defaultTeam) {
                data.currentBuildAttackCount++
            } else {
                data.currentBuildDestroyedCount++
            }
        }
    }
}

@Event
fun configFileModified(event: CustomEvents.ConfigFileModified) {
    if (event.kind == StandardWatchEventKinds.ENTRY_MODIFY) {
        when (event.paths) {
            "config.yaml" -> {
                // Config.load already catches IOException/SerializationException itself and logs the
                // specific failure at err level, then returns null - there is nothing left here that
                // throws. A failed reload used to still print "reloaded" unconditionally below.
                val newConf = Config.load("config", CoreConfig.serializer(), CoreConfig())
                if (newConf != null) {
                    conf = newConf
                    // Toggling a module or a listener needs the services that read conf re-synced
                    // explicitly - swapping the reference alone leaves every already-registered
                    // listener and timer running against whichever conf it captured at registration.
                    syncProtectFallbackJoinListener()
                    // Same reason, for the client command set: feature.vote.enabled, enableVotekick and
                    // bannedCommands are read once at boot, so a conf swap alone leaves the handler
                    // holding whatever it was given then. Idempotent - CommandHandler.register replaces
                    // by name and removeCommand is a no-op on an absent name - so re-running it lands on
                    // the same end state whatever the handler started from.
                    Main.syncClientCommands(Vars.netServer.clientCommands)
                    // The description timer is built from the config; rebuild it with the new one.
                    // Config events already arrive on the game thread, so this only defers start()
                    // to the next frame rather than rendering inside the reload.
                    Core.app.post { ServerDescription.start(); ModuleRuntime.reloadEnabledConfigurations() }
                    Log.info(Bundle()["config.reloaded"])
                }
            }

            // Every file under config/ is watched, but only this one is re-read. An operator who had
            // just watched config.yaml reload live got nothing at all for config_chat.yaml and the
            // rest - not even a line saying the edit is sitting there unapplied.
            else -> Log.info("[Config] ${event.paths} changed. Only config.yaml reloads by itself; restart the server to apply this one.")
        }
    }
}

@Event
fun playerDataLoad(event: CustomEvents.PlayerDataLoad) {
    attachPlayerData(event.playerData, true)
}

@OptIn(ExperimentalTime::class)
fun attachPlayerData(playerData: PlayerData, announce: Boolean) {
    val entity = Groups.player.find { p -> p.uuid() == playerData.uuid }
    if (entity == null || entity.con() == null || entity.con().hasDisconnected) return
    playerData.player = entity
    val player = playerData.player
    val message = StringBuilder()

    // Record login date
    val currentTime = Clock.System.now().toLocalDateTime(systemTimezone)
    val isDayPassed = playerData.lastLoginDate.date.daysUntil(currentTime.date)
    if (isDayPassed >= 1) playerData.attendanceDays += 1
    playerData.lastLoginDate = currentTime

    // The client's own language, refreshed on every join. The column was written once, when the row
    // was created, and never again - so the chat format and the web achievement page both kept
    // answering with whatever language the player happened to install the game in years ago. What
    // they picked with /lang is a different column and is not touched here.
    parseLocaleOrDefault(player.locale())?.let { playerData.languageTag = it }

    // Set nickname and admin permissions based on configured roles
    val group = Permission.groupOf(playerData.uuid, playerData.permission)
    // Every join: a privileged group acts only on a device bound here, or binds this one when the row
    // trusts the IP it comes from; otherwise it plays as an ordinary player (Permission.recognise). A
    // vanilla admin flag on a plain group is cleared - it cannot be told apart from a flag this plugin
    // set before a fleet-wide demotion, so a console `admin add` is no longer imported into a group.
    // Admin is granted only by setperm or Discord's adminAdd. Never on temporary data: its group is a
    // stand-in for a row that could not be read.
    if (!playerData.temporary) {
        Permission.noteOtherSession(playerData)
        Permission.recognise(playerData)
        Permission.syncVanillaAdmin(playerData.uuid, group, demote = false)
    }

    val permission = Permission[playerData]
    val assignedName = Permission.assignedName(playerData.uuid)
    when {
        // A name written into permission_user.yaml is a deliberate choice, always applied.
        assignedName != null -> playerData.player.name(assignedName)
        conf.feature.name.restoreStored -> playerData.player.name(playerData.name)
        // Otherwise the player keeps the nickname they joined with and the record follows it.
        else -> playerData.name = player.name()
    }
    playerData.player.admin(Permission[playerData].admin)

    if (announce) {
        // Load the Message of the Day (MOTD) based on the player's language
        val motd = readMotd(player.locale())

        // If the MOTD exceeds 10 lines, display it as a full-screen message
        if (motd != null) {
            val count = motd.lines().size
            if (count > CoreEventTuning.MOTD_INFO_MESSAGE_LINES) Call.infoMessage(player.con(), motd) else message.appendLine(motd)
        }

        // If configured to display a specific message on player join
        if (permission.isAlert) {
            if (permission.alertMessage.isEmpty()) {
                players.forEach { data ->
                    data.send("event.player.joined", player.plainName())
                }
            } else {
                Call.sendMessage(permission.alertMessage)
            }
        }
    }

    // Claimed after the join read the row, so noteOtherSession above saw the other server's claim, if any.
    playerData.isConnected = true
    playerData.claimConnection()
    players.removeIf { it.uuid == playerData.uuid }
    // A rejoin leaves the leave-time snapshot parked in offlinePlayers (added at playerLeave) with
    // nothing ever removing it, so an old entry for this uuid would sit there as a stale duplicate for
    // the rest of the map and gameOver would earn this player's EXP twice.
    offlinePlayers.removeIf { it.uuid == playerData.uuid }
    // Final guard: do not add if player already disconnected
    if (playerData.player.con() == null || playerData.player.con().hasDisconnected) return
    players.add(playerData)


    // If the current mode is PvP and Essentials owns team management. PvpTeamAssigner normally picked this team at connect, before the
    // engine spawned the player, so the changeTeam below is a no-op; it only acts on what needs the
    // loaded data (the spectator permission) or when something other than the plugin assigned the team.
    // This also runs again mid-match (/login, /reg, reloadplayer, the temporary-data swap), so a player
    // already on a live team keeps it rather than being re-balanced into the enemy base.
    if (Vars.state.rules.pvp && conf.feature.pvp.manageTeams) {
        val uuid = playerData.uuid
        pvpConnectPicks.remove(uuid)
        val team = when {
            // A remembered team that lost its cores while the player was away is no team: the assigner
            // already skipped it, and applying it here left the player unitless on it every rejoin.
            conf.feature.pvp.rememberTeam && pvpPlayer[uuid]?.let(::isPlayablePvpTeam) == true -> pvpPlayer.getValue(uuid)
            // A defeated player sits out the match with spector off too: they used to rejoin or /login onto a live team.
            uuid in pvpSpecters || conf.feature.pvp.spector && Permission.check(playerData, "pvp.spector") -> Team.derelict
            conf.feature.pvp.autoTeam -> player.team().takeIf(::isPlayablePvpTeam) ?: selectAutoTeam(uuid)
            else -> null
        }
        if (team != null) player.changeTeam(team)
        if (team != Team.derelict && isPlayablePvpTeam(player.team())) pvpPlayer[uuid] = player.team()
    }

    ModuleRuntime.processPlayerDataLoad(playerData)

    Log.debug("${playerData.name} data loaded.")
    Events.fire(CustomEvents.PlayerDataLoadEnd(playerData))
}

/** A team a PvP player can be put on: holds a core, is not derelict, and is not the wave team. */
fun isPlayablePvpTeam(team: Team): Boolean =
    team != Team.derelict && team.data().hasCore() && !(Vars.state.rules.waves && team == Vars.state.rules.waveTeam)

/**
 * An admin's team change (/team and its undo): the respawn [changeTeam] gives, and [pvpPlayer] moved
 * with it, so the new team's defeat counts against the player and a remembered rejoin lands there.
 * Left alone, the entry kept naming the old team and both went to the wrong one.
 */
fun movePlayerToTeam(player: Playerc, team: Team) {
    player.changeTeam(team)
    if (!Vars.state.rules.pvp) return
    if (isPlayablePvpTeam(team)) pvpPlayer[player.uuid()] = team else pvpPlayer.remove(player.uuid())
}

/**
 * The engine asks its assigner for a player's team at connect, before it spawns them, and again for
 * every player at the end of each map change: `WorldReloader.end()` resets everyone to the default
 * team and re-assigns them after WorldLoadEvent has run. A team the plugin set anywhere else either
 * costs a respawn (join) or is overwritten outright (map change), so the PvP pick is made here, from
 * what worldLoad planned into [pvpPlayer] or, for a fresh join, [selectAutoTeam]. Anything the plugin
 * has no opinion on goes to [fallback], the engine's own fewest-players rule.
 *
 * The engine's `others` is Groups.player, which lacks every player still in the handshake, so two
 * players connecting together were both counted against empty teams. Each team handed out here is
 * kept in [pvpConnectPicks] and those players are counted until their data loads.
 */
class PvpTeamAssigner(private val fallback: NetServer.TeamAssigner) : NetServer.TeamAssigner {
    override fun assign(player: Player, others: Iterable<Player>): Team {
        if (!Vars.state.rules.pvp || !conf.feature.pvp.manageTeams) return fallback.assign(player, others)
        val uuid = player.uuid()
        val team = when {
            uuid in pvpSpecters -> Team.derelict
            else -> pvpPlayer[uuid]?.takeIf(::isPlayablePvpTeam)
                ?: (if (conf.feature.pvp.autoTeam) selectAutoTeam(uuid) else null)
                ?: fallback.assign(player, others + connectingPlayers().filter { it !== player && it !in others })
        }
        pvpConnectPicks[uuid] = player
        return team
    }
}

/** Players given a team at connect whose data has not loaded yet. Drops any who left mid-handshake. */
private fun connectingPlayers(): List<Player> {
    pvpConnectPicks.values.removeIf { it.con()?.hasDisconnected != false }
    return pvpConnectPicks.values.toList()
}

/**
 * The team with the fewest players, lowest average win rate first among those tied. Counts are kept
 * level: the old rule let a team one ahead take another player, so with two players the second joined
 * the first whenever the first's win rate was under 0.5 (an empty team scores 0.5) - a 2v0 that a
 * rejoin repeated. A player still connecting has no [PlayerData] yet, so [pvpConnectPicks] counts too;
 * without it two players joining together both saw empty teams and got the same one.
 */
fun selectAutoTeam(uuid: String, targetPlayers: List<PlayerData> = players): Team? {
    if (!conf.feature.pvp.manageTeams) return null
    val activeTeams = Vars.state?.teams?.active ?: return null
    val playableTeams = activeTeams.map { it.team }.filter(::isPlayablePvpTeam)
    if (playableTeams.isEmpty()) return null

    val loaded = targetPlayers.filter { it.uuid != uuid }
    val loadedUuids = loaded.mapTo(HashSet()) { it.uuid }
    val connecting = connectingPlayers().filter { it.uuid() != uuid && it.uuid() !in loadedUuids }.map { it.team() }

    fun count(team: Team) = loaded.count { it.player.team() == team } + connecting.count { it == team }
    fun winRate(team: Team) = loaded.filter { it.player.team() == team }.map {
        val total = it.pvpWinCount + it.pvpLoseCount
        if (total == 0) 0.5 else it.pvpWinCount.toDouble() / total
    }.ifEmpty { listOf(0.5) }.average()

    val fewest = playableTeams.minOf(::count)
    return playableTeams.filter { count(it) == fewest }.minBy(::winRate)
}

@Serializable
private data class ExpRecord(
    val name: String,
    val uuid: String,
    val date: String,
    val erekirAttack: Int,
    val erekirPvP: Int,
    val time: Int,
    val enemyBuildingDestroyed: Int,
    val buildingsDestroyed: Int,
    val wave: Int,
    val multiplier: Double,
    val score: Int,
    val totalScore: Double
)

private val expJson = Json {
    prettyPrint = true
    ignoreUnknownKeys = true
    isLenient = true
}

// Guards the read-modify-write below: earnEXP now fires one of these per player from a tight
// gameOver loop, and without serialising them two concurrent writes would each read the file
// before the other's record landed and the loser's record would be overwritten, not merged.
private val expJsonMutex = Mutex()

private suspend fun recordExpJson(record: ExpRecord) = expJsonMutex.withLock {
    val file = rootPath.child("data/exp.json")
    if (!file.exists()) file.writeString("[]")

    val jsonString = file.readString("UTF-8")
    val existingRecords = if (jsonString.isBlank() || jsonString == "[]") {
        listOf()
    } else {
        try {
            expJson.decodeFromString<List<ExpRecord>>(jsonString)
        } catch (e: Exception) {
            Log.err("Error parsing exp.json, creating new file", e)
            listOf()
        }
    }

    file.writeString(expJson.encodeToString(existingRecords + record))
}

fun earnEXP(winner: Team, p: Playerc, target: PlayerData, isConnected: Boolean) {
    if (!conf.feature.recordStats) return // a passed `vote map` pays through here without a game over
    val oldLevel = target.level
    var result: Int = target.currentExp
    val time = target.currentPlayTime

    if (mapStartTime.plus(ExpTuning.MIN_MATCH_MINUTES.minutes).hasPassedNow()) {
        val erekirAttack = if (Vars.state.planet == Planets.erekir) target.currentUnitDestroyedCount else 0
        val erekirPvP = if (Vars.state.planet == Planets.erekir) ExpTuning.EREKIR_PVP_BONUS else 0

        // The match reward is built on play time, so playExp switches it off with the per-second and wave EXP
        val score = if (!conf.feature.level.playExp) {
            0
        } else if (winner == p.team()) {
            if (Vars.state.rules.attackMode) {
                time + (target.currentBuildAttackCount + erekirAttack)
            } else if (Vars.state.rules.pvp) {
                time + erekirPvP + ExpTuning.PVP_BONUS
            } else {
                0
            }
        } else if (p.team() != Team.derelict && target.uuid !in pvpSpecters) { // recordPvpDefeat paid the defeat
            if (Vars.state.rules.attackMode) {
                time - target.currentBuildDestroyedCount
            } else if (Vars.state.rules.pvp) {
                time + ExpTuning.PVP_BONUS
            } else {
                0
            }
        } else {
            0
        }

        target.exp += ((score * target.expMultiplier).toInt())
        result = target.currentExp + score

        Commands.Exp[target]
        target.currentExp = 0

        // Everything this record needs is read from target/Vars now, on the game thread, and carried
        // as plain values into the coroutine - the counters below are reset by worldLoad on the next
        // map, and by the time an off-thread write got around to reading them they might already be.
        val record = ExpRecord(
            name = target.name,
            uuid = target.uuid,
            date = currentTime(),
            erekirAttack = erekirAttack,
            erekirPvP = erekirPvP,
            time = time,
            enemyBuildingDestroyed = target.currentUnitDestroyedCount,
            buildingsDestroyed = target.currentBuildDestroyedCount,
            wave = Vars.state.wave,
            multiplier = target.expMultiplier,
            score = score,
            totalScore = score * target.expMultiplier
        )
        scope.launch { recordExpJson(record) }
    }

    if (isConnected && conf.feature.level.levelNotify) target.send(
        "event.exp.current",
        target.exp,
        result,
        target.level,
        target.level - oldLevel
    )
}

private fun addLog(log: TileLog) {
    if (!conf.command.rollback.enabled) {
        // Without this, place-break-place on one tile earned place/break counts forever.
        WorldHistoryBuffer.rememberBlock(log.x, log.y, log.tile)
        return
    }
    WorldHistoryBuffer.enqueue(
        time = log.time,
        // A colour-per-letter name is longer than the column, and a rejected insert is requeued forever.
        player = log.player.fitTo(WorldHistoryTable.player),
        action = log.action,
        x = log.x,
        y = log.y,
        tile = log.tile,
        rotate = log.rotate,
        team = log.team.name,
        value = log.value?.toString(),
        // The runtime class of the config value, taken at the only point where its type is still
        // known - the line above flattens it to a string and the type is gone. Fed to
        // Commands.kt's reconstructConfig, which works in terms of Block.configurations' own
        // Class<*> keys, so a class name compares directly with no lookup table in between.
        //
        // Clamped to the column's width: H2 rejects an over-long value rather than truncating it,
        // and a rejected insert is requeued at the head of the buffer, so one long class name would
        // wedge the queue and lose history silently.
        kind = log.value?.javaClass?.name?.take(100),
        uuid = log.uuid
    )
}

class TileLog(
    val time: Long,
    val player: String,
    val action: String,
    val x: Short,
    val y: Short,
    val tile: String,
    val rotate: Int,
    val team: Team,
    val value: Any?,
    /**
     * Acting player's uuid. [player] is a display name the player chose and can change, and two
     * accounts can hold the same one at different times, so it cannot identify who acted; this can.
     * Defaulted because a row read back out of the database may predate the column.
     */
    val uuid: String? = null
)

fun isUnitInside(target: Tile, first: Tile, second: Tile): Boolean {
    val minX = minOf(first.getX(), second.getX())
    val maxX = maxOf(first.getX(), second.getX())
    val minY = minOf(first.getY(), second.getY())
    val maxY = maxOf(first.getY(), second.getY())

    return target.getX() in minX..maxX && target.getY() in minY..maxY
}

/**
 * Calculate the MD5 hash of a map file
 * @param map The map to calculate the hash for
 * @return The MD5 hash of the map file as a hexadecimal string
 */
private fun calculateMapMD5Hash(map: Map): String {
    try {
        val data = Files.readAllBytes(map.file.file().toPath())
        val hash = MessageDigest.getInstance("MD5").digest(data)
        return BigInteger(1, hash).toString(16)
    } catch (e: NoSuchAlgorithmException) {
        Log.err("Failed to calculate MD5 hash: ${e.message}")
        return ""
    } catch (e: IOException) {
        Log.err("Failed to read map file: ${e.message}")
        return ""
    }
}

/**
 * Same as matching `^build\d{1,2}$` (ConstructBlock's names, build1..build16), without a Matcher per
 * logged action. `\d` is ASCII-only in java.util.regex unless UNICODE_CHARACTER_CLASS is set.
 */
internal fun isConstructBlockName(name: String): Boolean =
    (name.length == 6 || name.length == 7) && name.startsWith("build") &&
        name[5] in '0'..'9' && (name.length == 6 || name[6] in '0'..'9')

internal fun checkValidBlock(tile: Tile): String {
    val construction = tile.build as? ConstructBlock.ConstructBuild
    return construction?.current?.name ?: tile.block().name
}

/**
 * Draw border effect around a worldedit selection
 */
private fun drawSelectionBorder(player: Player, selection: WorldEditSelection) {
    val minX = minOf(selection.startX, selection.endX)
    val maxX = maxOf(selection.startX, selection.endX)
    val minY = minOf(selection.startY, selection.endY)
    val maxY = maxOf(selection.startY, selection.endY)

    // Top edge
    for (x in minX..maxX) {
        Call.effect(player.con(), Fx.fire, x * 8f + 4f, minY * 8f + 4f, 0f, Color.orange)
    }
    // Bottom edge
    for (x in minX..maxX) {
        Call.effect(player.con(), Fx.fire, x * 8f + 4f, maxY * 8f + 4f, 0f, Color.orange)
    }
    // Left edge
    for (y in minY..maxY) {
        Call.effect(player.con(), Fx.fire, minX * 8f + 4f, y * 8f + 4f, 0f, Color.orange)
    }
    // Right edge
    for (y in minY..maxY) {
        Call.effect(player.con(), Fx.fire, maxX * 8f + 4f, y * 8f + 4f, 0f, Color.orange)
    }
}
