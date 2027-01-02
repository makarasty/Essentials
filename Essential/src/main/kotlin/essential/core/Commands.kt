package essential.core

import arc.Core
import arc.Events
import arc.graphics.Colors
import arc.util.*
import arc.util.Timer
import com.github.lalyos.jfiglet.FigletFont
import essential.*
import essential.common.*
import essential.common.bundle.Bundle
import essential.common.command.CommandRegistry
import essential.common.database.WorldHistoryBuffer
import essential.common.database.data.*
import essential.common.database.data.plugin.WarpCount
import essential.common.database.data.plugin.WarpTotal
import essential.common.database.table.AchievementTable
import essential.common.database.table.PlayerTable
import essential.common.event.CustomEvents
import essential.common.log.LogType
import essential.common.log.writeLog
import essential.common.permission.Permission
import essential.common.util.PlayerLookup
import essential.common.util.currentTime
import essential.common.util.findPlayerData
import essential.common.util.passesCooldown
import essential.core.Main.Companion.conf
import essential.core.Main.Companion.scope
import essential.core.ui.ChoicePicker
import essential.core.ui.Confirm
import essential.core.ui.PICKER_PAGE_SIZE
import essential.core.ui.HelpMenu
import essential.core.ui.PagedMenu
import essential.core.ui.TextInput
import essential.core.ui.copy
import essential.core.ui.pageArg
import essential.core.ui.pickPlayerFor
import essential.core.ui.runAsPlayer
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.format
import kotlinx.datetime.toLocalDateTime
import ksp.command.ClientCommand
import ksp.command.ServerCommand
import mindustry.Vars
import mindustry.content.Blocks
import mindustry.content.Weathers
import mindustry.core.GameState
import mindustry.game.EventType.GameOverEvent
import mindustry.game.EventType.WaveEvent
import mindustry.game.Gamemode
import mindustry.game.Team
import mindustry.gen.Call
import mindustry.gen.Groups
import mindustry.gen.Player
import mindustry.gen.Playerc
import mindustry.gen.Unit
import mindustry.maps.Map
import mindustry.net.NetConnection
import mindustry.net.Packets
import mindustry.type.Item
import mindustry.type.UnitType
import mindustry.ui.Menus
import mindustry.world.Tile
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.mindrot.jbcrypt.BCrypt
import java.util.Locale
import java.util.MissingResourceException
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.floor
import kotlin.math.pow
import kotlin.random.Random
import kotlin.reflect.full.declaredFunctions
import kotlin.reflect.full.findAnnotation
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.ExperimentalTime


/**
 * Menu ids for menus that act on behalf of one player.
 *
 * A menu id is an index into `Menus.menuListeners`, one process-wide list, and `menuChoose` is a
 * remote any client may call with any id - the engine hands every id it receives straight to the
 * listener registered under it. So a menu that acts for the player it was opened for has to check
 * the responder itself; nothing under `Menus` does it.
 *
 * `Menus.registerMenu` appends to that list and the engine exposes no unregister at all. Registering
 * one per menu opened leaked a listener, and the `PlayerData` its closure captured, on every /info,
 * /players, /maps and four more sites, for the life of the server. Sharing a single id per player
 * closed that leak and opened something worse: `Call.menu` shows a *new* dialog every time
 * (`UI.showMenu`), and answering one hides only that one (`UI.lambda$showMenu$27` is
 * `cb.get(opt); dialog.hide()`), so dialogs stack on the client. A dialog left unanswered and later
 * revealed then drove whatever that player had registered most recently, with its own option
 * indices - and index 0 is "ban" on every confirm menu, "close" on /info's and "<-" on the paging
 * ones, so it is the most natural click in the interface.
 *
 * So each slot registers its engine listener exactly **once**, and a slot is handed out again only
 * when nothing can still answer on it. That is knowable rather than guessed: a plain menu dialog
 * leaves the client's screen in exactly two ways, and both report it to the server.
 *
 *  - An option click, which sends `menuChoose(id, option)` and then hides that dialog.
 *  - Escape or back, which arc's `Dialog.closeOnBack` turns into `menuChoose(id, -1)` and a hide.
 *    The engine range-checks the id and not the option, so -1 reaches the dispatcher like any other
 *    option. [dispatch] refuses it: a dismissal is not a choice, and one listener here treated it as
 *    one.
 *
 * `Slot.open` counts the dialogs shown on a slot and [dispatch] retires one per click, so the pool
 * grows to the high-water mark of *concurrently open* owned dialogs and then stops. No id is ever
 * reused while a dialog can still answer on it, which is the whole of the constraint.
 *
 * Accepted: `menuChoose` is a remote the client drives, so a player can send more of them than they
 * were shown dialogs and retire their own slot early, then have one of their own stale dialogs drive
 * their own newer listener. Only ever their own - the owner check refuses a recycled slot to everyone
 * else - but "their own" is not the same as harmless: for an admin the newer listener is a ban
 * confirmation, so the ceiling accepted here is **an admin able to ban a third party by driving their
 * own client off-protocol**. Accepted because it takes a modified client to reach: a stock one cannot
 * double-send, since `Dialog.hide(Action)` sets `ignoreTouchDown` for the fade. A per-show token
 * instead of a count closes it, and that is the upgrade if a modified client is ever in scope.
 *
 * Accepted: a linear scan over that list under one lock. Everything here is main-thread in
 * production - `menuChoose` arrives through `ArcNetProvider$3.received` -> `Core.app.post` - so the
 * lock is uncontended and the list is only as long as the dialogs open right now. An id-keyed map
 * and per-slot locking if either ever stops being true.
 */
internal object OwnedMenus {
    private class Slot(val id: Int) {
        var owner: String? = null
        var listener: ((Player, Int) -> kotlin.Unit)? = null

        /**
         * Dialogs shown on this id that the client has not answered or dismissed yet.
         *
         * This counts shows, not claims, which is only safe because every caller registers and shows
         * adjacently on the main thread - see the note on [register].
         */
        var open = 0

        /** Allocation order, so a caller can name the slot a block took. */
        var seq = 0L
    }

    private val slots = ArrayList<Slot>()
    private var allocations = 0L

    /** Allocations so far. Snapshot it, run something, then ask [idsAllocatedAfter]. */
    val allocationCount: Long
        get() = synchronized(slots) { allocations }

    /**
     * The ids [register] handed out after allocation number [after], oldest first. This is how a test
     * names the menu a command just opened: counting `Menus.menuListeners` cannot do it any more,
     * because a recycled slot registers nothing with the engine at all.
     */
    fun idsAllocatedAfter(after: Long): List<Int> = synchronized(slots) {
        slots.filter { it.seq > after }.sortedBy { it.seq }.map { it.id }
    }

    /** Claims a slot for [owner] and returns the menu id to show it under. */
    fun register(owner: PlayerData, listener: (Player, Int) -> kotlin.Unit): Int = synchronized(slots) {
        // Free first; then a slot whose owner is no longer online, because their dialogs went with
        // their connection and the owner check in dispatch refuses anything that somehow survived.
        // Without that second branch a player who opens a menu and quits without answering it pins
        // its id for the life of the server, which is the original leak again by a slower route.
        // Only then a new one, so the pool settles at the high-water mark and stops growing.
        val slot = slots.firstOrNull { it.open == 0 }
            ?: slots.firstOrNull { s -> players.none { it.uuid == s.owner } }
            ?: newSlot()
        slot.owner = owner.uuid
        slot.listener = listener
        // Reset rather than left alone, for the branch above: a slot taken from a departed owner
        // still carries their count, and leaving it would keep that slot permanently ineligible for
        // the first branch, so every menu the next player opened would be handed the same recycled
        // id - the shared-id defect back again, by way of its own fix.
        //
        // Zero, not one, because a registered slot is free until it is shown. THAT IS ONLY SAFE
        // BECAUSE EVERY CALLER SHOWS IMMEDIATELY, on the same main-thread turn. `/info` used to
        // register at the top of the command and show only after resolving the target - a database
        // round-trip and a `Core.app.post` away for an offline one - and the slot was the first free
        // one for that whole window. If you add a caller that cannot show at once, do not add a
        // reservation flag here: move the registration down to where the show is, the way `/info`
        // did. Accounting for the gap leaks a slot for every registration that never shows.
        slot.open = 0
        slot.seq = ++allocations
        slot.id
    }

    /**
     * Frees everything [uuid] held. Their dialogs went with their connection, so nothing can answer on
     * these ids any more. Called from the `PlayerLeave` handler beside `Undo.leave`, which does the
     * same job for the same reason. Without it a player who opens a menu, drops without answering it
     * and rejoins holds that id for the rest of their presence - `players` says they are online again,
     * so neither reuse branch will take it - and the pool grows by one per such cycle.
     */
    fun release(uuid: String) = synchronized(slots) {
        slots.forEach { if (it.owner == uuid) it.open = 0 }
    }

    /**
     * Shows a menu on an owned id. Every `Call.menu` on one goes through here, because the paging
     * menus re-show on their own id from inside their own listener without re-registering: a slot
     * that counted registrations rather than shows would be handed away with a live dialog on it.
     */
    fun show(con: NetConnection?, id: Int, title: String, message: String, options: Array<Array<String>>) {
        synchronized(slots) { slots.firstOrNull { it.id == id }?.let { it.open++ } }
        Call.menu(con, id, title, message, options)
    }

    private fun newSlot(): Slot {
        // The engine's id and this list's index are different numbers - menuListeners carries every
        // other menu in the process too - so the listener closes over the index and looks the slot up.
        val index = slots.size
        val slot = Slot(Menus.registerMenu { player, option -> dispatch(index, player, option) })
        slots.add(slot)
        return slot
    }

    private fun dispatch(index: Int, player: Player, option: Int) {
        // Owner and listener read under the same lock that writes them, so the pair cannot be torn
        // across a reallocation.
        val (slot, listener) = synchronized(slots) {
            val s = slots[index]
            // The responder is whoever called the remote, not whoever the menu was opened for. This
            // is the only gate on that, and it is what makes a recycled slot inert for everybody else.
            s to (if (player.uuid() == s.owner) s.listener else null)
        }
        listener ?: return
        // arc's Dialog.closeOnBack turns escape into menuChoose(id, -1), so a negative option means
        // the player dismissed the dialog rather than picking anything. No owned menu wants to act on
        // that, and one of them very much did: /info's duration menu tested `if (s <= 5)`, which -1
        // satisfies, so escaping out of it popped a ban confirmation whose index 0 is "ban". The slot
        // is still retired below - the dialog did close.
        if (option < 0) {
            synchronized(slots) { if (slot.open > 0) slot.open-- }
            return
        }
        try {
            listener(player, option)
        } finally {
            // After the listener, never before: a paging menu re-shows on this same id from inside
            // its own listener, and retiring the click first would free a slot that is about to
            // carry a live dialog again.
            synchronized(slots) { if (slot.open > 0) slot.open-- }
        }
    }
}

/** Share of decided games won, 0..100, rounded down so only an unbeaten record shows 100. */
internal fun pvpWinRate(win: Int, lose: Int): Int = if (win + lose > 0) win * 100 / (win + lose) else 0

class Commands {
    companion object {
        const val PLAYER_NOT_FOUND = "player.not.found"
        const val PLAYER_NOT_REGISTERED = "player.not.registered"
        val charsPlacing = ConcurrentHashMap<String, Array<String>>()

        /**
         * An admin's explicit /nextmap pick, so the popularity tally that runs after every later vote
         * (including someone else's) re-affirms it instead of silently recomputing over it. Reset
         * whenever a vote is cast into an empty mapVotes, which is how a fresh voting round is detected
         * without needing CoreEvent.kt's game-over handler (which clears mapVotes) to know about this.
         */
        private var nextMapAdminOverride: Map? = null

        /** Least time between two /ranking button presses of one menu; a var so tests can lower it. */
        internal var rankingPressGapMs = 1000L

        /** One /ranking throttle per player, shared by all their open ranking menus; cleared on leave. */
        internal class RankingGate {
            @Volatile var last = System.nanoTime() - rankingPressGapMs * 1_000_000L
            val busy = java.util.concurrent.atomic.AtomicBoolean(false)
        }

        internal val rankingGates = ConcurrentHashMap<String, RankingGate>()

        /**
         * `/info` on yourself has no actions on it, so its listener is a no-op and one id serves
         * every player forever. Registering a fresh one per call only grew `Menus.menuListeners`,
         * which the engine never prunes.
         */
        private val selfInfoMenu: Int by lazy { Menus.registerMenu { _, _ -> } }

        private const val JS_CONFIRM_MAX = 1000

        private val RANKING_KINDS = listOf("time", "exp", "attack", "place", "break", "pvp")
        private val VOTE_TYPES = listOf("kick", "map", "gg", "skip", "back", "random", "draw")
        private const val RANKING_PAGE_SIZE = 8

        /**
         * Calculate the Levenshtein distance between two strings
         */
        private fun levenshteinDistance(s1: String, s2: String): Int {
            val m = s1.length
            val n = s2.length
            val dp = Array(m + 1) { IntArray(n + 1) }

            for (i in 0..m) {
                dp[i][0] = i
            }

            for (j in 0..n) {
                dp[0][j] = j
            }

            for (i in 1..m) {
                for (j in 1..n) {
                    dp[i][j] = if (s1[i - 1] == s2[j - 1]) {
                        dp[i - 1][j - 1]
                    } else {
                        minOf(dp[i - 1][j - 1], minOf(dp[i][j - 1], dp[i - 1][j])) + 1
                    }
                }
            }

            return dp[m][n]
        }
    }

    /** The next map is picked and loads in seconds, so a map loaded now would be replaced and a vote cut off. */
    private fun refuseAfterRound(playerData: PlayerData): Boolean {
        if (isRoundOver) playerData.err("command.rtv.changing")
        return isRoundOver
    }

    @ClientCommand("changemap", "<name> [gamemode]", "Change the world or game mode immediately.")
    fun changeMap(playerData: PlayerData, arg: Array<out String>) {
        if (refuseAfterRound(playerData)) return
        val map = findMap(arg[0])
        if (map != null) {
            try {
                val mode = if (arg.size != 1) {
                    Gamemode.valueOf(arg[1])
                } else {
                    Vars.state.rules.mode()
                }
                confirmed(playerData, "changemap", "command.menu.confirm.changemap", map.plainName(), mode) {
                    if (refuseAfterRound(playerData)) return@confirmed
                    if (Vars.maps.all().contains(map)) {
                        loadMapNow(map, mode)
                        playerData.send("command.changeMap.done", map.plainName())
                    } else {
                        playerData.err("command.changeMap.map.not.found", arg[0])
                    }
                }
            } catch (_: IllegalArgumentException) {
                playerData.err("command.changeMap.mode.not.found", arg[1])
            }
        } else {
            playerData.err("command.changeMap.map.not.found", arg[0])
        }
    }

    @ClientCommand("changename", "<target> <new_name>", "Change player name")
    fun changeName(playerData: PlayerData, arg: Array<out String>) {
        scope.launch {
            val data = PlayerLookup.offline(arg[0], playerData) ?: return@launch
            val self = data.uuid == playerData.uuid
            val online = data.player.con() != null
            if (!self && !online && !arg[0].equals(data.uuid, true)) {
                playerData.err("command.changeName.offline", PlayerLookup.shortName(data.name))
                return@launch
            }

            val exists = suspendTransaction {
                PlayerTable.select(PlayerTable.name)
                    .where { PlayerTable.name eq arg[1] }
                    .firstOrNull()
            }
            if (exists != null) {
                playerData.err("command.changeName.exists", arg[1])
                return@launch
            }

            val previous = data.name
            data.name = arg[1]
            data.update()

            Core.app.post {
                Events.fire(CustomEvents.PlayerNameChanged(previous, arg[1], data.uuid))
                if (online) data.player.name(arg[1])
                if (self) {
                    playerData.send("command.changeName.apply")
                } else if (online) {
                    data.send("command.changeName.apply.other", previous, arg[1])
                }
                if (online) data.send("command.changeName.success", arg[1])
                else playerData.send("command.changeName.success", arg[1])
            }
        }
    }

    @ClientCommand("changepw", "<new_password> <password_repeat>", "Change account password.")
    fun changePassword(playerData: PlayerData, arg: Array<out String>) {
        // An unrecognised device only presents the uuid: a password it set would open the owner's account.
        if (Permission.heldBack(playerData)) {
            playerData.err("command.permission.false")
            return
        }
        scope.launch {
            if (arg[0] != arg[1]) {
                playerData.err("command.changePw.same")
                return@launch
            }
            if (playerData.id == 0u) {
                // Command dispatched without a stored account (temporary data).
                playerData.err("command.changePw.no.data")
                return@launch
            }

            // A name too long for account_id keeps the current login id instead of failing the whole write.
            val accountID =
                if (ModuleRuntime.isPasswordAuthenticationEnabled()) null
                else playerData.name.takeIf { it.length <= CommandsTuning.ACCOUNT_ID_MAX_LENGTH }
            if (accountID == null && playerData.accountID == null) {
                // A password without a login id could never be used.
                playerData.err("command.changePw.failed")
                return@launch
            }
            val password = BCrypt.hashpw(arg[0], BCrypt.gensalt())
            // Credentials are written on their own: a full-row save of a stale
            // copy of this account, on this or another server, used to put the
            // previous hash back and bring the "outdated format" error again.
            if (!updateAccountCredentials(playerData.id, accountID, password)) {
                playerData.err("command.changePw.failed")
                return@launch
            }

            if (accountID != null) playerData.accountID = accountID
            playerData.accountPW = password
            playerData.send("command.changePw.apply")
        }
    }

    @ClientCommand("chat", "<on/off>", "Mute all players without admins")
    fun chat(playerData: PlayerData, arg: Array<out String>) {
        isGlobalMute = arg[0].equals("off", true)
        if (isGlobalMute) {
            playerData.send("command.chat.off")
        } else {
            playerData.send("command.chat.on")
        }
    }

    @ServerCommand("chat", "<on/off>", "Mute all players without admins")
    fun chat(arg: Array<out String>) {
        isGlobalMute = arg[0].equals("off", true)
        val bundle = Bundle()
        if (isGlobalMute) {
            Log.info(bundle["command.chat.off"])
        } else {
            Log.info(bundle["command.chat.on"])
        }
    }

    @ClientCommand("chars", "<text...>", "Make pixel texts on ground.")
    fun chars(playerData: PlayerData, arg: Array<out String>) {
        if (Vars.world != null) {
            fun convert(text: String): Array<String>? {
                return try {
                    val art =
                        FigletFont.convertOneLine(Main::class.java.classLoader.getResourceAsStream("6x10.flf"), text)
                    art.split("\n").toTypedArray()
                } catch (_: ArrayIndexOutOfBoundsException) {
                    null
                }
            }

            val text = convert(arg[0])
            if (text != null) {
                charsPlacing[playerData.uuid] = text
                playerData.status["chars_text"] = arg[0]
                playerData.send("command.char.select.position")
            } else {
                playerData.err("command.char.unsupported")
            }
        }
    }

    @ClientCommand(name = "color", description = "Enable color nickname")
    fun color(playerData: PlayerData) {
        playerData.animatedName = !playerData.animatedName
    }

    @ClientCommand("dps", description = "Create damage per seconds meter block")
    fun dps(playerData: PlayerData) {
        val currentUnit = playerData.player.unit()

        if (dpsTile == null) {
            // Null off the map, over the void.
            val currentTile = playerData.player.tileOn() ?: return
            Call.constructFinish(
                currentTile,
                Blocks.thoriumWallLarge,
                currentUnit,
                0,
                Vars.state.rules.waveTeam,
                null
            )
            dpsTile = currentTile
            playerData.send("command.dps.created")
        } else {
            Call.deconstructFinish(dpsTile, Blocks.air, currentUnit)
            dpsTile = null
            playerData.send("command.dps.deleted")
        }
    }

    @ClientCommand(
        "effect",
        "[on/off/level] [color]",
        "Turn other players' effects on or off, or set effects and colors for each level."
    )
    fun effect(playerData: PlayerData, arg: Array<out String>) {
        if (arg.isEmpty()) {
            val bundle = playerData.bundle
            // on, off, then every level up to the player's own; levels run past a screenful, so it pages.
            PagedMenu(
                playerData, bundle["command.menu.effect.title"], listOf("on", "off") + (0..playerData.level).map { it.toString() },
                PICKER_PAGE_SIZE, closeLabel = bundle["command.menu.close"], fullNav = true,
                label = { if (it == "on" || it == "off") bundle["command.menu.effect.$it"] else bundle["command.menu.effect.level", it] }
            ) { p, choice -> runAsPlayer(p, "${CommandRegistry.registered("effect")} $choice") }
            return
        }
        scope.launch {
            when {
                arg[0].toUShortOrNull() != null -> {
                    if (arg[0].toInt() <= playerData.level) {
                        playerData.effectLevel = arg[0].toShortOrNull()
                        if (arg.size == 2) {
                            // Color.valueOf reads any length, and over 20 characters effect_color rejects every later save of the row.
                            if (Colors.get(arg[1]) != null || arg[1].matches(Regex("#?(?:[0-9a-fA-F]{6}|[0-9a-fA-F]{8})"))) {
                                playerData.effectColor = arg[1]
                            } else {
                                playerData.err("command.effect.no.color")
                            }
                        }
                        playerData.update()
                    } else {
                        playerData.err("command.effect.level")
                    }
                }

                arg[0] == "off" -> {
                    playerData.effectVisibility = false
                    playerData.update()
                    playerData.send("command.effect.off")
                }

                arg[0] == "on" -> {
                    playerData.effectVisibility = true
                    playerData.update()
                    playerData.send("command.effect.on")
                }

                else -> {
                    playerData.err("command.effect.invalid")
                }
            }
        }
    }

    @ClientCommand("exp", "<set/hide/add/remove> [values/player] [player]", "Edit account exp values")
    fun exp(playerData: PlayerData, arg: Array<out String>) {
        scope.launch {
            suspend fun set(exp: Int?, type: String) {
                suspend fun set(data: PlayerData) {
                    val previous = data.exp
                    when (type) {
                        "set" -> data.exp = arg[1].toInt()
                        "add" -> data.exp += arg[1].toInt()
                        "remove" -> data.exp -= arg[1].toInt()
                    }
                    data.update()
                    playerData.send("command.exp.result", previous, data.exp)
                }

                if (exp != null) {
                    if (arg.size == 3) {
                        set(PlayerLookup.offline(arg[2], playerData) ?: return)
                    } else {
                        set(playerData)
                    }
                } else {
                    playerData.err("command.exp.invalid")
                }
            }

            when (arg[0]) {
                "set" -> {
                    if (arg.size >= 2) {
                        set(arg[1].toIntOrNull(), "set")
                    } else {
                        playerData.err("command.exp.invalid")
                    }
                }

                "hide" -> {
                    if (arg.size == 2) {
                        val other = PlayerLookup.offline(arg[1], playerData) ?: return@launch
                        other.hideRanking = !other.hideRanking
                        // Awaited, not detached. The enclosing body is already a coroutine - which is why
                        // the self branch below can await - so scope.launch bought nothing and sent the
                        // confirmation whether or not the row was written. /ranking filters on the row, so
                        // a failed write left the admin told the opposite of what they would then see.
                        other.update()
                        val msg = if (other.hideRanking) "hide" else "unhide"
                        playerData.send("command.exp.ranking.$msg")
                        return@launch
                    }

                    playerData.hideRanking = !playerData.hideRanking
                    playerData.update()
                    val msg = if (playerData.hideRanking) "hide" else "unhide"
                    playerData.send("command.exp.ranking.$msg")
                }

                "add" -> {
                    if (arg.size >= 2) {
                        set(arg[1].toIntOrNull(), "add")
                    } else {
                        playerData.err("command.exp.invalid")
                    }
                }

                "remove" -> {
                    if (arg.size >= 2) {
                        set(arg[1].toIntOrNull(), "remove")
                    } else {
                        playerData.err("command.exp.invalid")
                    }
                }

                else -> {
                    playerData.err("command.exp.invalid.command")
                }
            }
        }
    }

    @ClientCommand("fillitems", "[team]", "Fill the core with items.")
    fun fillItems(playerData: PlayerData, arg: Array<out String>) {
        val player = playerData.player

        if (arg.isEmpty()) {
            if (Vars.state.teams.cores(player.team()).isEmpty) {
                playerData.err("command.fillItems.core.empty")
                return
            }

            Vars.content.items().forEach {
                Vars.state.teams.cores(player.team()).first().items[it] =
                    Vars.state.teams.cores(player.team()).first().storageCapacity
            }
            playerData.send("command.fillItems.core.filled", player.team().coloredName())
        } else {
            val team = selectTeam(arg[0])
            if (Vars.state.teams.cores(team).isEmpty) {
                playerData.err("command.fillItems.core.empty")
                return
            }

            Vars.content.items().forEach {
                Vars.state.teams.cores(team).forEach { core ->
                    core.items[it] = core.storageCapacity
                }
            }

            playerData.send("command.fillItems.core.filled", team.coloredName())
        }
    }

    @ClientCommand("gg", "[team]", "Make game over immediately.")
    fun gg(playerData: PlayerData, arg: Array<out String>) {
        // On PvP a bare /gg gives up the caller's own team, admins included; ending the game for everybody there
        // takes a team's name. Reached without the permission too (ksp CommandProcessor).
        if (Vars.state.rules.pvp && arg.isEmpty()) {
            // Not through /vote's entry in the command handler, though it checks the same: another plugin's gate
            // on that command (BlockIP refuses newcomers there) must not keep a team from giving up its own game.
            val voteOn = Vars.netServer.clientCommands.commandList.any { it.text == CommandRegistry.registered("vote") }
            if (voteOn && Permission.check(playerData, "vote")) {
                vote(playerData, arrayOf("gg"))
            } else {
                val admin = Permission.check(playerData, "gg")
                playerData.err(if (admin) "command.vote.unavailable" else "command.permission.false")
            }
            return
        }
        if (!Permission.check(playerData, "gg")) {
            playerData.err("command.permission.false")
            return
        }
        val team = if (arg.isEmpty()) Vars.state.rules.waveTeam else selectTeam(arg[0])
        confirmed(playerData, "gg", "command.menu.confirm.gg", team.coloredName()) { Events.fire(GameOverEvent(team)) }
    }

    @ClientCommand("god", "[player]", "Set max player health")
    fun god(playerData: PlayerData) {
        playerData.player.unit()?.health(1.0E8f)
        playerData.send("command.god")
    }

    @ClientCommand("help", "[page]", "Show command lists")
    fun help(playerData: PlayerData, arg: Array<out String>) {
        if (arg.isNotEmpty() && !Strings.canParseInt(arg[0])) {
            val key = "command.help.${arg[0]}"
            if (playerData.bundle.resource.containsKey(key)) {
                playerData.send(key)
            } else {
                playerData.err("command.help.not.exists")
            }
            return
        }

        HelpMenu.open(playerData)
    }

    @OptIn(ExperimentalTime::class)
    @ClientCommand("info", "[player...]", "Show player info")
    fun info(playerData: PlayerData, arg: Array<out String>) {
        val bundle = playerData.bundle
        val timeBundleFormat = "command.info.time"

        fun timeFormat(seconds: Int, msg: String): String {
            val days = seconds / (24 * 60 * 60)
            val hours = (seconds % (24 * 60 * 60)) / (60 * 60)
            val minutes = ((seconds % (24 * 60 * 60)) % (60 * 60)) / 60
            val remainingSeconds = ((seconds % (24 * 60 * 60)) % (60 * 60)) % 60

            return when (msg) {
                timeBundleFormat -> bundle[timeBundleFormat, days, hours, minutes, remainingSeconds]
                "$timeBundleFormat.minimal" -> bundle["$timeBundleFormat.minimal", hours, minutes, remainingSeconds]
                else -> ""
            }
        }

        // todo 코드 정리
        fun show(target: PlayerData): String {
            return """
                ${bundle["command.info.name"]}: ${target.name}[white]
                ${bundle["command.info.placeCount"]}: ${target.blockPlaceCount}
                ${bundle["command.info.breakCount"]}: ${target.blockBreakCount}
                ${bundle["command.info.level"]}: ${target.level}
                ${bundle["command.info.exp"]}: ${Exp[target]}
                ${bundle["command.info.joinDate"]}: ${
                target.firstPlayed.format(LocalDateTime.Formats.ISO)
            }
                ${bundle["command.info.playtime"]}: ${timeFormat(target.totalPlayed, timeBundleFormat)}
                ${bundle["command.info.playtime.current"]}: ${
                timeFormat(
                    target.currentPlayTime,
                    "$timeBundleFormat.minimal"
                )
            }
                ${bundle["command.info.attackClear"]}: ${target.attackClear}
                ${bundle["command.info.waveClear"]}: ${target.waveClear}
                ${bundle["command.info.pvpWinRate"]}: [green]${target.pvpWinCount}[white]/[scarlet]${target.pvpLoseCount}[white] ([sky]${pvpWinRate(target.pvpWinCount.toInt(), target.pvpLoseCount.toInt())}%[white])
                ${bundle["command.info.joinStacks"]}: ${target.attendanceDays}
                ${bundle["command.info.discord"]}: ${if (target.discordID != null) bundle["command.info.discord.verified"] else bundle["command.info.discord.none"]}
                """.trimIndent()
        }

        val lineBreak = "\n"
        val close = "info.button.close"
        val ban = "info.button.ban"
        val cancel = "info.button.cancel"

        if (arg.isEmpty()) {
            if (Permission.check(playerData, "info.other")) {
                val menu = OwnedMenus.register(playerData) { _, select -> if (select == 1) pickPlayerFor(playerData, "info") }
                OwnedMenus.show(
                    playerData.player.con(), menu, bundle["info.title"], show(playerData),
                    arrayOf(arrayOf(bundle[close]), arrayOf(bundle["command.menu.other.player"]))
                )
            } else {
                Call.menu(playerData.player.con(), selfInfoMenu, bundle["info.title"], show(playerData), arrayOf(arrayOf(bundle[close])))
            }
        } else if (Permission.check(playerData, "info.other")) {
            var isBanned = false

            fun unbanPlayer(data: PlayerData?) {
                if (data != null) {
                    val name = data.name
                    val ip = Vars.netServer.admins.getInfo(data.uuid).lastIP

                    if (!Vars.netServer.admins.unbanPlayerID(data.uuid)) {
                        if (!Vars.netServer.admins.unbanPlayerIP(ip)) {
                            playerData.err(PLAYER_NOT_FOUND)
                        } else {
                            playerData.send("command.unban.ip", ip)
                        }
                    } else {
                        playerData.send("command.unban.id", data.uuid)
                    }

                    writeLog(LogType.Player, Bundle()["log.player.unbanned", name, ip])
                }
            }

            val controlMenus = arrayOf(
                arrayOf(bundle[close]),
                arrayOf(bundle[ban], bundle["info.button.kick"])
            )

            val unbanControlMenus = arrayOf(
                arrayOf(bundle[close]),
                arrayOf(bundle["info.button.unban"], bundle["info.button.kick"])
            )

            val offlineControlMenus = arrayOf(
                arrayOf(bundle[close]),
                arrayOf(bundle[ban])
            )

            val offlineUnbanControlMenus = arrayOf(
                arrayOf(bundle[close]),
                arrayOf(bundle["info.button.unban"])
            )

            val banMenus = arrayOf(
                arrayOf(
                    bundle["info.button.tempBan.10min"],
                    bundle["info.button.tempBan.1hour"],
                    bundle["info.button.tempBan.1day"]
                ),
                arrayOf(
                    bundle["info.button.tempBan.1week"],
                    bundle["info.button.tempBan.2week"],
                    bundle["info.button.tempBan.1month"]
                ),
                arrayOf(bundle["info.button.tempBan.permanent"]),
                arrayOf(bundle[close])
            )

            // Asked again at every click: a client can answer with a button that was never drawn, and
            // ranks change while a dialog is open.
            fun mayAct(target: PlayerData) = Permission.check(playerData, "info.other") &&
                !Permission.check(target, "info.other") && Permission.outranks(playerData, target)

            fun open(other: PlayerData) {
                val info = Vars.netServer.admins.getInfo(other.uuid)
                isBanned = Vars.netServer.admins.isIDBanned(other.uuid) || Vars.netServer.admins.isIPBanned(info.lastIP)
                val banned = "\n${bundle["info.banned"]}: $isBanned"
                val menu = if (!mayAct(other)) {
                    arrayOf(arrayOf(bundle[close]))
                } else if (other.player.con() == null) {
                    if (!isBanned) offlineControlMenus else offlineUnbanControlMenus
                } else if (!isBanned) {
                    controlMenus
                } else {
                    unbanControlMenus
                }
                // Registered here rather than at the top of the command, and that placement is
                // the fix rather than a tidy-up: a menu id is free until it is shown, and this
                // is the only place that shows one. Registering above meant every /info that
                // never resolved a target - a typo, an ambiguous prefix, a temporary account -
                // left an id claimed by a menu that would never appear, and every /info on an
                // offline target left one claimed across a database round-trip that the next
                // command could take. Register and show are one main-thread turn apart now.
                val mainMenu = OwnedMenus.register(playerData) { p, select ->
                    // 0 is Close, a negative number a dismissed dialog.
                    if (select !in 1..2 || !mayAct(other)) return@register
                    when (select) {
                        1 if !isBanned -> {
                            val innerMenu = OwnedMenus.register(playerData) banChoice@{ _, s ->
                                // Dismissed (-1) or Close (7) must not reach the confirm with a zero duration.
                                if (s !in 0..6) return@banChoice
                                val time: Int = when (s) {
                                    0 -> 10
                                    1 -> 60
                                    2 -> 1440
                                    3 -> 10080
                                    4 -> 20160
                                    5 -> 43800
                                    6 -> -1
                                    else -> 0
                                }

                                try {
                                    val timeText = bundle["info.button.tempban.${
                                        when (s) {
                                            0 -> "10min"
                                            1 -> "1hour"
                                            2 -> "1day"
                                            3 -> "1week"
                                            4 -> "2week"
                                            5 -> "1month"
                                            6 -> "permanent"
                                            else -> ""
                                        }
                                    }"]

                                    if (s <= 5) {
                                        Confirm.ask(
                                            playerData, bundle["info.tempBan.title"], bundle["info.tempBan.confirm", timeText] + lineBreak
                                        ) { _ ->
                                            if (!mayAct(other)) return@ask playerData.err("command.permission.false")
                                            other.banExpireDate =
                                                Clock.System.now().plus(time.minutes).toLocalDateTime(systemTimezone)
                                            // The ban itself is applied below regardless (banPlayerID does
                                            // not depend on this row), so a failed write here is a durability
                                            // problem, not a "nothing happened" one - the admin is told rather
                                            // than the confirm silently going through.
                                            scope.launch {
                                                if (!other.update()) {
                                                    Core.app.post { playerData.err("command.tempBan.db.failed", other.name) }
                                                }
                                            }
                                            Events.fire(
                                                CustomEvents.PlayerTempBanned(
                                                    other.name,
                                                    p.plainName(),
                                                    Clock.System.now().plus(time.minutes).toString()
                                                )
                                            )
                                            val uuid = other.uuid
                                            val label = Undo.label(uuid)
                                            // As in the server /tempban path: banPlayerID returns false when the
                                            // target was already banned and did nothing, so an undo entry that
                                            // reverts via Undo.unban must not be recorded here — it would fully
                                            // lift a ban that predates this menu action.
                                            val freshBan = Vars.netServer.admins.banPlayerID(uuid)
                                            if (other.player.con() != null) {
                                                other.player.kick(bundle["command.tempBan.banned", other.name, p.plainName(), other.banExpireDate.toString()])
                                            }
                                            if (freshBan) {
                                                Undo.record(playerData, "tempban", uuid, label) { Undo.unban(it, false) }
                                            } else {
                                                playerData.send(
                                                    "command.tempBan.already.banned",
                                                    other.name,
                                                    other.banExpireDate.toString()
                                                )
                                            }
                                        }
                                    } else if (s == 6) {
                                        // 영구 차단
                                        Confirm.ask(playerData, bundle["info.ban.title"], bundle["info.ban.confirm"] + lineBreak) { _ ->
                                            if (!mayAct(other)) return@ask playerData.err("command.permission.false")
                                            val uuid = other.uuid
                                            val label = Undo.label(uuid)
                                            val ipBanned = Undo.ban(uuid)
                                            Undo.record(playerData, "ban", uuid, label) { Undo.unban(it, ipBanned) }
                                        }
                                    }
                                } catch (_: MissingResourceException) {
                                    // Dead: Bundle.get returns the key when the bundle does not
                                    // contain it (Bundle.kt:49-50) rather than throwing. Left in
                                    // place because deleting it is churn unrelated to this
                                    // change, and it costs nothing here.
                                }
                            }
                            OwnedMenus.show(
                                p.con(),
                                innerMenu,
                                bundle["info.tempBan.title"],
                                bundle["info.tempBan.confirm"] + lineBreak,
                                banMenus
                            )
                        }

                        1 -> {
                            Confirm.ask(
                                playerData, bundle["info.unban.title"], bundle["info.unban.confirm", other.name] + lineBreak
                            ) { _ ->
                                if (!mayAct(other)) return@ask playerData.err("command.permission.false")
                                other.banExpireDate = null
                                // The unban itself (below) does not depend on this write succeeding; only
                                // its durability does.
                                scope.launch {
                                    if (!other.update()) {
                                        Core.app.post { playerData.err("command.unban.db.failed", other.name) }
                                    }
                                }
                                unbanPlayer(other)
                                Events.fire(CustomEvents.PlayerUnbanned(other.name, currentTime()))
                                playerData.send("log.player.unbanned", other.name, other.uuid)
                                val uuid = other.uuid
                                Undo.record(
                                    playerData, "unban", uuid, Undo.label(uuid), "command.undo.button.banAgain"
                                ) { Undo.ban(it) }
                            }
                        }

                        2 -> {
                            if (other.player.con() != null) {
                                val uuid = other.uuid
                                val label = Undo.label(uuid)
                                other.player.kick(Packets.KickReason.kick)
                                Undo.record(
                                    playerData, "kick", uuid, label,
                                    alternativeKey = "command.undo.button.ban", alternative = { Undo.ban(it) }
                                ) { Undo.liftKick(it) }
                            }
                        }
                    }
                }
                OwnedMenus.show(
                    playerData.player.con(),
                    mainMenu,
                    bundle["info.admin.title"],
                    show(other) + banned + lineBreak,
                    menu
                )
            }

            val online = (PlayerLookup.findOnline(arg[0]) as? PlayerLookup.Result.Found)?.value
            val current = online?.let { target -> players.find { it.uuid == target.uuid() } }
            if (current != null) {
                open(current)
            } else {
                scope.launch {
                    val other = PlayerLookup.offline(arg[0], playerData) ?: return@launch
                    // The admin can leave during the lookup. Opening then would register a menu for a
                    // connection that is gone, leaving its slot outstanding with no dialog to answer
                    // it - reclaimable, since OwnedMenus.release runs on their leave and the reuse
                    // branch takes a departed owner's slots, but this is the last way to reach that
                    // state at all and it costs one line not to.
                    Core.app.post { if (players.any { it.uuid == playerData.uuid }) open(other) }
                }
            }
        } else {
            playerData.err("command.permission.false")
        }
    }

    @ClientCommand("js", "[code...]", "Execute JavaScript code")
    fun js(playerData: PlayerData, arg: Array<out String>) {
        if (arg.isEmpty()) {
            playerData.err("command.js.invalid")
        } else if (arg[0].length > JS_CONFIRM_MAX) {
            // The confirm must show everything Yes will run, so code too long to show is not asked about.
            playerData.err("command.js.tooLong", JS_CONFIRM_MAX.toString())
        } else {
            // "[[" is the engine's literal "[": the shown copy cannot hide code behind color tags; the run below stays arg[0].
            confirmed(playerData, "js", "command.menu.confirm.js", arg[0].replace("[", "[[")) {
                Vars.mods.scripts.runConsole(arg[0]).also { result ->
                    try {
                        val errorName: String = result.take(result.indexOf(' ') - 1)
                        Class.forName("org.mozilla.javascript.$errorName")
                        playerData.sendDirect("[scarlet]> $result")
                    } catch (_: Throwable) {
                        playerData.sendDirect("> $result")
                    }
                }
            }
        }
    }

    @ClientCommand("kickall", description = "Kick all players without admins.")
    fun kickAll(playerData: PlayerData, arg: Array<out String>) {
        confirmed(playerData, "kickall", "command.menu.confirm.kickall") {
            Groups.player.toList().forEach { player ->
                if (player.uuid() == playerData.uuid) return@forEach
                val target = findPlayerData(player.uuid())
                if (target == null || !Permission.check(target, "kick.admin")) {
                    player.kick(Packets.KickReason.kick)
                    player.remove()
                }
            }
            playerData.send("command.kickAll.done")
        }
    }

    @ServerCommand("kickall", description = "Kick all players.")
    fun kickAll() {
        Groups.player.toList().forEach {
            if (!it.admin) it.kick(Packets.KickReason.kick)
        }
        Log.info(Bundle()["command.kickAll.done"])
    }

    @ClientCommand("kill", "[player]", "Kill player's unit.")
    fun kill(playerData: PlayerData, arg: Array<out String>) {
        if (arg.isEmpty()) {
            playerData.player.unit()?.kill()
            playerData.send("command.kill.self")
        } else {
            if (Permission.check(playerData, "kill.other")) {
                val other = PlayerLookup.online(arg[0], playerData)
                if (other != null && (other.uuid() == playerData.uuid || outranks(playerData, other))) {
                    fun killIt() {
                        val unit = other.unit()
                        if (unit != null) {
                            unit.kill()
                            playerData.send("command.kill.done", other.plainName())
                        } else {
                            playerData.err("command.kill.no.unit", other.plainName())
                        }
                    }
                    if (other.uuid() == playerData.uuid) {
                        killIt()
                    } else {
                        val uuid = other.uuid()
                        confirmed(playerData, "kill.other", "command.menu.confirm.kill", other.plainName()) {
                            // They may have left while the menu was open.
                            if (Groups.player.contains { it.uuid() == uuid } && outranks(playerData, other)) killIt()
                            else playerData.err(PLAYER_NOT_FOUND)
                        }
                    }
                }
            } else {
                playerData.send("command.permission.false")
            }
        }
    }

    @ServerCommand("kill", "<player>", "Kill player's unit")
    fun kill(arg: Array<out String>) {
        val other = PlayerLookup.online(arg[0])
        if (other != null) {
            val unit = other.unit()
            if (unit != null) {
                unit.kill()
                Log.info(Bundle()["command.kill.done", other.plainName()])
            } else {
                Log.warn(Bundle()["command.kill.no.unit", other.plainName()])
            }
        }
    }

    @ClientCommand("killall", "[team]", "Kill all enemy units")
    fun killAll(playerData: PlayerData, arg: Array<out String>) {
        val team = arg.firstOrNull()?.let { selectTeam(it) }
        val message = if (team == null) "command.menu.confirm.killall" else "command.menu.confirm.killall.team"
        confirmed(playerData, "killall", message, team?.coloredName() ?: "") {
            val count: Int
            if (team == null) {
                count = Groups.unit.size()
                repeat(Team.all.count()) {
                    Groups.unit.each { u: Unit -> u.kill() }
                }
            } else {
                count = Groups.unit.filter { u -> u.team == team }.size
                Groups.unit.each { u -> if (u.team == team) u.kill() }
            }
            playerData.send("command.killall.count", count)
        }
    }

    @ServerCommand("killall", "[team]", "Kill all units")
    fun killAll(arg: Array<out String>) {
        val count: Int
        if (arg.isEmpty()) {
            count = Groups.unit.size()
            repeat(Team.all.count()) {
                Groups.unit.each { u: Unit -> u.kill() }
            }
        } else {
            val team = selectTeam(arg[0])
            count = Groups.unit.filter { u -> u.team == team }.size
            Groups.unit.each { u -> if (u.team == team) u.kill() }
        }
        Log.info(Bundle()["command.killall.count", count])
    }

    @ClientCommand("killunit", "<name> [amount] [team]", "Destroy specific units")
    fun killUnit(playerData: PlayerData, arg: Array<out String>) {
        val unit = Vars.content.units().find { unitType: UnitType -> unitType.name == arg[0] }

        fun destroy(team: Team) {
            if (Groups.unit.size() < arg[1].toInt() || arg[1].toInt() == 0) {
                Groups.unit.each { if (it.type() == unit && it.team == team) it.kill() }
            } else {
                var count = 0
                Groups.unit.each {
                    if (it.type() == unit && it.team == team && count != arg[1].toInt()) {
                        it.kill()
                        count++
                    }
                }
            }
        }

        fun ask(team: Team, effect: () -> kotlin.Unit) {
            val amount = arg.getOrNull(1)?.toIntOrNull() ?: 0
            if (amount > 0) {
                confirmed(playerData, "killunit", "command.menu.confirm.killunit.amount", amount, arg[0], team.coloredName(), onYes = effect)
            } else {
                confirmed(playerData, "killunit", "command.menu.confirm.killunit", arg[0], team.coloredName(), onYes = effect)
            }
        }

        if (unit != null) {
            if (arg.size > 1) {
                if (arg[1].toIntOrNull() != null) {
                    if (arg.size == 3) {
                        val team = selectTeam(arg[2])
                        ask(team) { destroy(team) }
                    } else {
                        val team = playerData.player.team()
                        ask(team) { destroy(team) }
                    }
                } else {
                    playerData.err("command.killUnit.invalid.number")
                }
            } else {
                val team = playerData.player.team()
                ask(team) { Groups.unit.each { if (it.type() == unit && it.team == team) it.kill() } }
            }
        } else {
            playerData.err("command.killUnit.not.found")
        }
    }

    @ServerCommand("killunit", "<name> [amount] [team]", "Destroy specific units")
    fun killUnit(arg: Array<out String>) {
        val unit = Vars.content.units().find { unitType: UnitType -> unitType.name == arg[0] }
        val bundle = Bundle()

        fun destroy(team: Team?) {
            if (Groups.unit.size() < arg[1].toInt() || arg[1].toInt() == 0) {
                Groups.unit.each { if (it.type() == unit && (team == null || it.team == team)) it.kill() }
            } else {
                // todo 완료시 count 출력
                var count = 0
                Groups.unit.each {
                    if (it.type() == unit && (team == null || it.team == team) && count != arg[1].toInt()) {
                        it.kill()
                        count++
                    }
                }
            }
        }

        if (unit != null) {
            if (arg.size > 1) {
                if (arg[1].toIntOrNull() != null) {
                    if (arg.size == 3) {
                        val team = selectTeam(arg[2])
                        destroy(team)
                    } else {
                        destroy(null)
                    }
                } else {
                    Log.err(bundle["command.killUnit.invalid.number"])
                }
            } else {
                Groups.unit.each { if (it.type() == unit) it.kill() }
            }
        } else {
            Log.err(bundle["command.killUnit.not.found"])
        }
    }

    @ClientCommand("lang", "[language/auto]", "Choose the language this server writes to you in.")
    fun lang(playerData: PlayerData, arg: Array<out String>) {
        val available = Bundle.translations.joinToString(", ")
        if (arg.isEmpty()) {
            val bundle = playerData.bundle
            ChoicePicker.open(
                playerData, bundle["command.menu.lang.title"], bundle["command.lang.current", playerData.localeTag(), available],
                Bundle.translations.map { it to it } + (bundle["command.menu.lang.auto"] to "auto")
            ) { p, choice -> runAsPlayer(p, "${CommandRegistry.registered("lang")} $choice") }
            return
        }

        if (arg[0].equals("auto", true)) {
            playerData.languageChoice = null
            scope.launch { playerData.update() }
            // Read after clearing the choice, so it names the language they are actually getting now.
            playerData.send("command.lang.auto", playerData.localeTag())
            return
        }

        val tag = parseLocaleOrDefault(arg[0])
        if (tag == null || !Bundle.translated(Locale.forLanguageTag(tag.replace('_', '-')))) {
            playerData.err("command.lang.unknown", arg[0], available)
            return
        }

        playerData.languageChoice = tag
        scope.launch { playerData.update() }
        // Sent after the choice is set, so the confirmation itself is in the language they picked -
        // which is the only way to tell a wrong pick apart from a broken bundle.
        playerData.send("command.lang.set", tag)
    }

    @ClientCommand("log", description = "Enable block history view mode")
    fun log(playerData: PlayerData) {
        playerData.viewHistoryMode = !playerData.viewHistoryMode
        val msg = if (playerData.viewHistoryMode) {
            "enabled"
        } else {
            "disabled"
        }
        playerData.send("command.log.$msg")
    }

    @ClientCommand("maps", "[page]", "Show server map lists")
    fun maps(playerData: PlayerData, arg: Array<out String>) {
        val list = mapsById()
        val bundle = playerData.bundle
        PagedMenu(
            playerData, bundle["command.page.server"], list, CommandsTuning.LIST_PAGE_SIZE,
            startPage = (arg.firstOrNull()?.toIntOrNull() ?: 1) - 1,
            closeLabel = bundle["command.maps.close"],
            pageLabel = { page, pages -> bundle["command.maps.page", page, pages] },
            header = { shown, offset ->
                shown.withIndex().joinToString("") { (i, map) ->
                    "${map.name()}\n[orange]${bundle["command.maps.author"]} ${map.author()}[white]\n[gray]ID: ${offset + i}[green]   ${map.width}x${map.height}[white]\n\n"
                }
            }
        )
    }

    @ClientCommand("meme", "<type>", "Enjoy mindustry meme features!")
    fun meme(playerData: PlayerData, arg: Array<out String>) {
        when (arg[0]) {
            "router" -> {
                val zero = arrayOf(
                    """
                            [stat][#404040][]
                            [stat][#404040][]
                            [stat][#404040]
                            [stat][#404040][]
                            [#404040][stat]
                            [stat][#404040][]
                            [stat][#404040][]
                            [stat][#404040][][#404040]
                            """.trimIndent(), """
                            [stat][#404040][]
                            [stat][#404040]
                            [stat][#404040][]
                            [#404040][stat]
                            [stat][#404040][]
                            [stat][#404040][]
                            [stat][#404040]
                            [stat][#404040][][#404040][]
                            """.trimIndent(), """
                            [stat][#404040][][#404040]
                            [stat][#404040][]
                            [#404040][stat]
                            [stat][#404040][]
                            [stat][#404040][]
                            [stat][#404040]
                            [stat][#404040][]
                            [#404040][stat][][stat]
                            """.trimIndent(), """
                            [stat][#404040][][#404040][]
                            [#404040][stat]
                            [stat][#404040][]
                            [stat][#404040][]
                            [stat][#404040]
                            [stat][#404040][]
                            [#404040][stat]
                            [stat][#404040][]
                            """.trimIndent(), """
                            [#404040][stat][][stat]
                            [stat][#404040][]
                            [stat][#404040][]
                            [stat][#404040]
                            [stat][#404040][]
                            [#404040][stat]
                            [stat][#404040][]
                            [stat][#404040][]
                            """.trimIndent()
                )
                val loop = arrayOf(
                    """
                            [#6B6B6B][stat][#6B6B6B]
                            [stat][#404040][]
                            [stat][#404040]
                            [stat][#404040][]
                            [#404040][]
                            [stat][#404040][]
                            [stat][#404040][]
                            [#6B6B6B][stat][#404040][][#6B6B6B]
                            """.trimIndent(), """
                            [#6B6B6B][stat][#6B6B6B]
                            [#6B6B6B][stat][#404040][][#6B6B6B]
                            [stat][#404040][]
                            [#404040][]
                            [stat][#404040][]
                            [stat][#404040][]
                            [#6B6B6B][stat][#404040][][#6B6B6B]
                            [#6B6B6B][stat][#6B6B6B]
                            """.trimIndent(), """
                            [#6B6B6B][#585858][stat][][#6B6B6B]
                            [#6B6B6B][#828282][stat][#404040][][][#6B6B6B]
                            [#585858][stat][#404040][][#585858]
                            [stat][#404040][]
                            [stat][#404040][]
                            [#585858][stat][#404040][][#585858]
                            [#6B6B6B][stat][#404040][][#828282][#6B6B6B]
                            [#6B6B6B][#585858][stat][][#6B6B6B]
                            """.trimIndent(), """
                            [#6B6B6B][#585858][#6B6B6B]
                            [#6B6B6B][#828282][stat][][#6B6B6B]
                            [#585858][#6B6B6B][stat][#404040][][#828282][#585858]
                            [#585858][stat][#404040][][#585858]
                            [#585858][stat][#404040][][#585858]
                            [#585858][#6B6B6B][stat][#404040][][#828282][#585858]
                            [#6B6B6B][stat][][#828282][#6B6B6B]
                            [#6B6B6B][#585858][#6B6B6B]
                            """.trimIndent(), """
                            [#6B6B6B][#585858][#6B6B6B]
                            [#6B6B6B][#828282][#6B6B6B]
                            [#585858][#6B6B6B][stat][][#828282][#585858]
                            [#585858][#6B6B6B][stat][#404040][][#828282][#585858]
                            [#585858][#6B6B6B][stat][#404040][][#828282][#585858]
                            [#585858][#6B6B6B][stat][][#828282][#585858]
                            [#6B6B6B][#828282][#6B6B6B]
                            [#6B6B6B][#585858][#6B6B6B]
                            """.trimIndent(), """
                            [#6B6B6B][#585858][#6B6B6B]
                            [#6B6B6B][#828282][#6B6B6B]
                            [#585858][#6B6B6B][#828282][#585858]
                            [#585858][#6B6B6B][stat][#6B6B6B][#828282][#585858]
                            [#585858][#6B6B6B][stat][#6B6B6B][#828282][#585858]
                            [#585858][#6B6B6B][#828282][#585858]
                            [#6B6B6B][#828282][#6B6B6B]
                            [#6B6B6B][#585858][#6B6B6B]
                            """.trimIndent(), """
                            [#6B6B6B][#585858][#6B6B6B]
                            [#6B6B6B][#828282][#6B6B6B]
                            [#585858][#6B6B6B][#828282][#585858]
                            [#585858][#6B6B6B][#828282][#6B6B6B][#828282][#585858]
                            [#585858][#6B6B6B][#828282][#6B6B6B][#828282][#585858]
                            [#585858][#6B6B6B][#828282][#585858]
                            [#6B6B6B][#828282][#6B6B6B]
                            [#6B6B6B][#585858][#6B6B6B]
                            """.trimIndent()
                )
                if (playerData.status.containsKey("router")) {
                    playerData.status.remove("router")
                } else {
                    scope.launch {
                        suspend fun change(name: String): Boolean {
                            if (!playerData.status.containsKey("router")) return false
                            playerData.player.name(name)
                            delay(CommandsTuning.ROUTER_FRAME_DELAY_MS.milliseconds)
                            return playerData.status.containsKey("router")
                        }

                        playerData.status["router"] = "true"
                        try {
                            while (playerData.player.unit() != null && !playerData.player.unit().dead() && playerData.status.containsKey("router")) {
                                var active = true
                                for (name in loop) {
                                    if (!change(name)) {
                                        active = false
                                        break
                                    }
                                }
                                if (!active) break

                                delay(CommandsTuning.ROUTER_PAUSE_MS.milliseconds)
                                if (!playerData.status.containsKey("router")) break

                                for (name in loop.reversed()) {
                                    if (!change(name)) {
                                        active = false
                                        break
                                    }
                                }
                                if (!active) break

                                for (name in zero) {
                                    if (!change(name)) {
                                        active = false
                                        break
                                    }
                                }
                                if (!active) break
                            }
                        } finally {
                            val permission = Permission[playerData]
                            val targetName = if (permission.name.isNotEmpty() && permission.name != playerData.player.name()) {
                                permission.name
                            } else {
                                playerData.name
                            }
                            playerData.player.name(targetName)
                        }
                    }
                }
            }
            else -> {
                playerData.err("command.meme.not.found")
            }
        }
    }

    @ClientCommand("motd", description = "Show server's message of the day")
    fun motd(playerData: PlayerData) {
        val player = playerData.player
        val motd = readMotd(player.locale()).orEmpty()
        if (motd.isNotEmpty()) {
            val count = motd.lines().size
            if (count > CoreEventTuning.MOTD_INFO_MESSAGE_LINES) Call.infoMessage(player.con(), motd) else player.sendMessage(motd)
        } else {
            playerData.send("command.motd.not-found")
        }
    }

    @ClientCommand("mute", "[player]", "Mute player")
    fun mute(playerData: PlayerData, arg: Array<out String>) {
        if (arg.isEmpty()) {
            pickPlayerFor(playerData, "mute")
            return
        }
        val senderRank = rankOf(playerData)
        scope.launch {
            val target = PlayerLookup.offline(arg[0], playerData) ?: return@launch
            if (!outranksStored(playerData, senderRank, target)) return@launch
            target.chatMuted = true
            target.update()
            playerData.send("command.mute", target.name)
            Undo.record(playerData, "mute", target.uuid, Undo.label(target.uuid)) { Undo.mute(it, false) }
        }
    }

    @ServerCommand("mute", "<player>", "Mute player")
    fun mute(arg: Array<out String>) {
        val bundle = Bundle()
        scope.launch {
            val target = PlayerLookup.offline(arg[0]) ?: return@launch
            target.chatMuted = true
            target.update()
            Log.info(bundle["command.mute", target.name])
            Undo.record(null, "mute", target.uuid, Undo.label(target.uuid)) { Undo.mute(it, false) }
        }
    }

    @ClientCommand("pause", description = "Pause or Unpause map")
    fun pause(playerData: PlayerData) {
        if (Vars.state.isPaused) {
            Vars.state.set(GameState.State.playing)
            playerData.send("command.pause.unpaused")
        } else {
            Vars.state.set(GameState.State.paused)
            playerData.send("command.pause.paused")
        }
    }

    @ClientCommand("players", "[page]", "Show current players list")
    fun players(playerData: PlayerData, arg: Array<out String>) {
        val bundle = playerData.bundle
        val showUuid = Permission.check(playerData, "info.other")
        PagedMenu(
            playerData, bundle["command.page.players"], players.toList(), CommandsTuning.LIST_PAGE_SIZE,
            startPage = (arg.firstOrNull()?.toIntOrNull() ?: 1) - 1,
            closeLabel = bundle["command.players.close"],
            pageLabel = { page, pages -> bundle["command.players.page", page, pages] },
            header = { shown, _ ->
                shown.joinToString("") { data ->
                    val uuid = if (showUuid) " [gray]${data.uuid.take(8)}[]" else ""
                    "[gray]${data.entityId}[] ${PlayerLookup.shortName(data.player.plainName())}$uuid\n"
                }
            }
        )
    }

    @ClientCommand("ranking", "[time/exp/attack/place/break/pvp] [page]", "Show player ranking")
    fun ranking(playerData: PlayerData, arg: Array<out String>) {
        val bundle = playerData.bundle
        if (arg.isEmpty()) {
            ChoicePicker.open(
                playerData, bundle["command.ranking.title"], "",
                RANKING_KINDS.map { bundle["command.ranking.kind.$it"] to it }
            ) { p, kind -> runAsPlayer(p, "ranking $kind") }
            return
        }
        if (!playerData.passesCooldown("ranking")) return

        val firstKind = arg[0].lowercase()
        if (firstKind !in RANKING_KINDS) {
            playerData.err("command.ranking.wrong")
            return
        }
        playerData.send("command.ranking.wait")

        fun timeFormat(seconds: Long): String {
            val days = seconds / (24 * 60 * 60)
            val hours = (seconds % (24 * 60 * 60)) / (60 * 60)
            val minutes = ((seconds % (24 * 60 * 60)) % (60 * 60)) / 60
            val remainingSeconds = ((seconds % (24 * 60 * 60)) % (60 * 60)) % 60

            return bundle["command.info.time", days, hours, minutes, remainingSeconds]
        }

        data class Rank(val name: String, val uuid: String, val value: Int, val lose: Int)

        // pvp: the header names the colours once, so a line is just the numbers
        fun format(kind: String, rank: Rank): String = when (kind) {
            "time" -> timeFormat(rank.value.toLong())
            "exp" -> "Lv.${Exp.calculateLevel(rank.value)} - ${rank.value}"
            "pvp" -> "[green]${rank.value}[white]/[scarlet]${rank.lose}[white] [sky]${pvpWinRate(rank.value, rank.lose)}%"
            else -> rank.value.toString()
        }

        fun line(kind: String, position: Long, rank: Rank) = "[white]$position. ${rank.name}[white] [yellow]-[white] ${format(kind, rank)}[white]"

        // Every page and kind is its own database page (LIMIT/OFFSET), so every rank stays reachable;
        // the menu is re-registered and re-shown once a page is read.
        var shownKind = firstKind
        var shownPage = 0
        // One throttle and one query in flight per player, over all their ranking menus: opening /ranking
        // again and again without answering cannot pile up sessions that each press in turn.
        val gate = rankingGates.computeIfAbsent(playerData.uuid) { RankingGate() }
        val busy = gate.busy
        var shownMessage = ""
        var shownOptions: Array<Array<String>> = emptyArray()
        // present() and load() call each other, which local functions cannot do by name.
        var loader: (String, Int) -> kotlin.Unit = { _, _ -> }

        // A fresh registration for every show, right beside it: dispatch frees this menu's slot when the
        // press that opened it returns, so another player may hold it by now. Shown on the connection the
        // player has now, not the one the query started on; nobody online, nothing registered.
        fun present(message: String, options: Array<Array<String>>) {
            val con = players.byUuid(playerData.uuid)?.player?.con() ?: return
            shownMessage = message
            shownOptions = options
            val menuId = OwnedMenus.register(playerData) { _, select ->
                // A modified client can press without end and each press is up to three queries. A press the
                // gate refuses re-shows this page: the client already closed the dialog. Close starts no
                // query, so it is never gated.
                val switchTo = RANKING_KINDS.filter { it != shownKind }
                if (select < switchTo.size + 3) {
                    val now = System.nanoTime()
                    if (busy.get() || now - gate.last < rankingPressGapMs * 1_000_000L) {
                        present(shownMessage, shownOptions)
                        return@register
                    }
                    gate.last = now
                }
                when {
                    select < switchTo.size -> loader(switchTo[select], 0)
                    // nav row: previous, refresh, next
                    select < switchTo.size + 3 -> loader(shownKind, shownPage + (select - switchTo.size - 1))
                }
            }
            OwnedMenus.show(con, menuId, bundle["command.ranking.title"], message, options)
        }

        // A button press holds the shared busy flag; the typed command (behind its own cooldown) never
        // waits on it, so it is not dropped while a press query is in flight.
        fun load(kind: String, wanted: Int, button: Boolean) {
            if (button && !busy.compareAndSet(false, true)) return
            scope.launch {
                try {
                    // The ordering column. Every ranking is "highest first" on exactly one column, so the
                    // database can do the sorting and the paging: this used to pull every row of every
                    // account on the shared database into a map, sort it in Kotlin and keep eight.
                    val sortColumn: Column<*> = when (kind) {
                        "time" -> PlayerTable.totalPlayed
                        "exp" -> PlayerTable.exp
                        "attack" -> PlayerTable.attackClear
                        "place" -> PlayerTable.blockPlaceCount
                        "break" -> PlayerTable.blockBreakCount
                        else -> PlayerTable.pvpWinCount
                    }

                    val total = suspendTransaction {
                        PlayerTable.selectAll().where { PlayerTable.hideRanking eq false }.count()
                    }
                    val pages = maxOf(1L, (total + RANKING_PAGE_SIZE - 1) / RANKING_PAGE_SIZE).toInt()
                    val page = wanted.coerceIn(0, pages - 1)

                    val rows = suspendTransaction {
                        PlayerTable.select(
                            PlayerTable.name,
                            PlayerTable.uuid,
                            sortColumn,
                            PlayerTable.pvpLoseCount
                        ).where { PlayerTable.hideRanking eq false }
                            // uuid breaks ties, or equal rows could swap between the LIMIT/OFFSET pages
                            .orderBy(sortColumn to SortOrder.DESC, PlayerTable.uuid to SortOrder.ASC)
                            .limit(RANKING_PAGE_SIZE)
                            .offset(page.toLong() * RANKING_PAGE_SIZE)
                            .map {
                                Rank(
                                    it[PlayerTable.name],
                                    it[PlayerTable.uuid],
                                    when (kind) {
                                        "time" -> it[PlayerTable.totalPlayed]
                                        "exp" -> it[PlayerTable.exp]
                                        "attack" -> it[PlayerTable.attackClear]
                                        "place" -> it[PlayerTable.blockPlaceCount]
                                        "break" -> it[PlayerTable.blockBreakCount]
                                        else -> it[PlayerTable.pvpWinCount].toInt()
                                    },
                                    it[PlayerTable.pvpLoseCount].toInt()
                                )
                            }.toList()
                    }

                    var ownLine: String? = null
                    if (!playerData.hideRanking) {
                        // The caller's own position, counted in the database rather than by walking the
                        // whole table: everyone ahead of them on this column, plus one.
                        val own = when (kind) {
                            "time" -> playerData.totalPlayed
                            "exp" -> playerData.exp
                            "attack" -> playerData.attackClear
                            "place" -> playerData.blockPlaceCount
                            "break" -> playerData.blockBreakCount
                            else -> playerData.pvpWinCount.toInt()
                        }
                        val ahead = suspendTransaction {
                            PlayerTable.selectAll()
                                .where {
                                    (PlayerTable.hideRanking eq false) and when (kind) {
                                        "time" -> PlayerTable.totalPlayed greater own
                                        "exp" -> PlayerTable.exp greater own
                                        "attack" -> PlayerTable.attackClear greater own
                                        "place" -> PlayerTable.blockPlaceCount greater own
                                        "break" -> PlayerTable.blockBreakCount greater own
                                        else -> PlayerTable.pvpWinCount greater own.toShort()
                                    }
                                }
                                .count()
                        }
                        ownLine = line(kind, ahead + 1, Rank(playerData.name, playerData.uuid, own, playerData.pvpLoseCount.toInt()))
                    }

                    Core.app.post {
                        shownKind = kind
                        shownPage = page
                        val lines = rows.withIndex().joinToString("\n") { (i, rank) -> line(kind, page.toLong() * RANKING_PAGE_SIZE + i + 1, rank) }
                        val own = ownLine?.let { "\n[purple]=======================================[]\n$it" } ?: ""
                        val message = bundle["command.ranking.$kind", page + 1, pages] + "\n$lines$own"
                        val options = RANKING_KINDS.filter { it != kind }.map { arrayOf(bundle["command.ranking.kind.$it"]) } +
                            listOf(arrayOf("<-", "${page + 1}/$pages", "->"), arrayOf(bundle["command.menu.close"]))
                        if (button) busy.set(false)
                        present(message, options.toTypedArray())
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                    if (button) busy.set(false)
                    Core.app.post { playerData.err("command.ranking.wrong") }
                }
            }
        }

        loader = { kind, wanted -> load(kind, wanted, true) }
        load(firstKind, if (arg.size == 2) pageArg(arg[1]) else 0, false)
    }

    /**
     * Rebuilds a config value from its stored string against the classes [block] itself declares
     * accepting (`Block.configurations`), instead of guessing a type from the string. Returns null when
     * the declared type cannot be round-tripped through a bare string (a Point2 link, a live Building
     * reference, or any class this does not know how to rebuild) so the caller can refuse the restore
     * rather than hand the block a value of the wrong type.
     *
     * [kind] is the runtime class name the row was written with, or null for a row written before
     * that column existed. It is a **hint**, not a lookup: a class name is coupled to Mindustry's
     * internals, so an engine release that renames or moves a config class orphans every kind
     * recorded before it. Putting the named class first and keeping the existing order-dependent
     * loop behind it means a stale, unknown or absent kind degrades to exactly the previous
     * behaviour rather than failing.
     */
    private fun reconstructConfig(block: mindustry.world.Block, raw: String, kind: String?): Any? {
        val configClasses = mutableListOf<Class<*>>()
        block.configurations.each { configClass, _ -> configClasses += configClass }

        val ordered = if (kind == null) configClasses else configClasses.sortedByDescending { it.name == kind }
        for (configClass in ordered) {
            val value = when {
                configClass == Boolean::class.javaObjectType -> raw.toBooleanStrictOrNull()
                configClass == Int::class.javaObjectType -> raw.toIntOrNull()
                configClass == String::class.java -> raw
                mindustry.ctype.MappableContent::class.java.isAssignableFrom(configClass) ->
                    Vars.content.byName(raw)?.takeIf { configClass.isInstance(it) }

                else -> null
            }
            if (value != null) return value
        }
        return null
    }

    /**
     * Whether a history row was the rollback target's own action.
     *
     * Exact, not a substring: the stored player is a player-chosen display name, and a substring match
     * reverted bystanders too - "Bobby" matched a rollback of "Bob", and renaming to contain someone
     * else's name could redirect blame. Stripped of color markup: "place"/"break" store the raw name
     * (CoreEvent.kt's TileLog construction uses target.name, not plainName()), and a colored or
     * group-recolored name would otherwise never match a plain admin-typed name at all, turning the
     * command into a silent no-op. Rows written since the uuid column arrived are matched by account,
     * which closes that: a player who renamed to a name an earlier one used cannot have the earlier
     * one's work reverted under their name any more.
     *
     * NEITHER HALF MAY BE DROPPED. `e.uuid == null` is every row written before the uuid column, and
     * losing the name fallback would make the first rollback after the upgrade silently revert nothing
     * and look like the feature broke. `targetUuid == null` is an offline or unknown player, or an
     * ambiguous name, where the name is all there is. The honest summary for an admin: sound for
     * history recorded since the upgrade, ambiguous before it.
     */
    private fun matchesRollbackTarget(e: WorldHistoryData, targetUuid: String?, name: String) =
        if (targetUuid != null && e.uuid != null) e.uuid == targetUuid
        else Strings.stripColors(e.player).equals(name, ignoreCase = true)

    @ClientCommand("rollback", "[player]", "Undo all actions taken by the player.")
    fun rollback(playerData: PlayerData, arg: Array<out String>) {
        if (arg.isEmpty()) {
            pickPlayerFor(playerData, "rollback", includeSelf = true)
            return
        }
        val senderRank = rankOf(playerData)
        scope.launch {
            try {
                // Only a resolved account is ranked; a bare name match below is history, not a group.
                val resolved = (PlayerLookup.findExact(arg[0]) as? PlayerLookup.Result.Found)?.value
                if (resolved != null && resolved.uuid != playerData.uuid && !outranksStored(playerData, senderRank, resolved)) return@launch
                Core.app.post {
                    confirmed(playerData, "rollback", "command.menu.confirm.rollback", resolved?.name ?: arg[0]) {
                        rollbackApply(playerData, arg[0], resolved, rankOf(playerData))
                    }
                }
            } catch (e: Exception) {
                Core.app.post { playerData.err("command.rollback.failed") }
                Log.err("Failed to roll back the actions of ${arg[0]}", e)
            }
        }
    }

    /** The rollback itself, after the sender said Yes; the sender must still outrank the target. */
    private fun rollbackApply(playerData: PlayerData, target: String, resolved: PlayerData?, senderRank: Int) {
        scope.launch {
            try {
                if (resolved != null && resolved.uuid != playerData.uuid && !outranksStored(playerData, senderRank, resolved)) return@launch
                WorldHistoryBuffer.flush()
                val history = getAllWorldHistory()

                // Resolved here, in the coroutine, because findExact suspends - and once, because
                // the match below runs per history entry. Found gives the uuid; Ambiguous and
                // NotFound leave it null and every row falls back to the name match, which is what
                // this command did before the column existed. Ambiguous is task-140's own condition,
                // several accounts holding one exact name, and taking it deliberately is the point:
                // the worst case after this change is exactly the behaviour before it.
                //
                // findExact also resolves a raw uuid and a #entityId ahead of any name comparison,
                // so an admin who already knows the uuid can type it and skip names entirely.
                val targetUuid = resolved?.uuid

                // Everything below that only reads the history - grouping every row by tile, keeping the
                // tiles this player touched, sorting them - happens here, off the game thread. What reaches
                // the game thread is only the world edit itself, still applied in one post, so no tick runs
                // between the first restored tile and the last.
                val touched = history.groupBy { Pair(it.x.toInt(), it.y.toInt()) }.mapNotNull { (pos, entries) ->
                    if (entries.none { matchesRollbackTarget(it, targetUuid, target) }) null
                    else pos to entries.sortedBy { it.time }
                }

                Core.app.post {
                    try {
                        var affectedCount = 0
                        val unrestoredConfigs = mutableListOf<String>()

                        touched.forEach { (pos, entries) ->
                            val firstIdx = entries.indexOfFirst { matchesRollbackTarget(it, targetUuid, target) }
                            if (firstIdx == -1) return@forEach

                            val targetTile = Vars.world.tile(pos.first, pos.second) ?: return@forEach

                            var desiredBlockName: String? = null // null -> air
                            var desiredTeam: Team = Team.derelict
                            var desiredRot = 0

                            fun applyPrevOccupancyFrom(indexExclusive: Int) {
                                for (i in indexExclusive downTo 0) {
                                    val e = entries[i]
                                    when (e.action) {
                                        "place" -> {
                                            desiredBlockName = e.tile
                                            desiredTeam = Team.all.find { t -> t.name == e.team } ?: Team.derelict
                                            desiredRot = e.rotate
                                            return
                                        }

                                        "break" -> {
                                            desiredBlockName = null // air
                                            desiredTeam = Team.derelict
                                            desiredRot = 0
                                            return
                                        }
                                    }
                                }
                            }

                            if (firstIdx > 0) {
                                applyPrevOccupancyFrom(firstIdx - 1)
                            } else {
                                val first = entries[firstIdx]
                                when (first.action) {
                                    "place" -> {
                                        desiredBlockName = null
                                    }

                                    "break" -> {
                                        desiredBlockName = first.tile
                                        desiredTeam = Team.all.find { t -> t.name == first.team } ?: Team.derelict
                                        desiredRot = first.rotate
                                    }

                                    else -> {
                                        desiredBlockName = targetTile.block().name.takeIf { it != Blocks.air.name }
                                        desiredTeam = targetTile.team()
                                        desiredRot = targetTile.build?.rotation ?: 0
                                    }
                                }
                            }

                            var desiredConfig: String? = null
                            var desiredKind: String? = null
                            for (i in (firstIdx - 1) downTo 0) {
                                val e = entries[i]
                                if (e.value != null) {
                                    desiredConfig = e.value
                                    // Off the same entry, inside the same branch: the type has to
                                    // describe the value it was stored beside, not another row's.
                                    desiredKind = e.kind
                                    break
                                }
                            }

                            if (desiredBlockName == null || desiredBlockName == Blocks.air.name) {
                                targetTile.remove()
                            } else {
                                val block = Vars.content.block(desiredBlockName)
                                if (block != null) {
                                    targetTile.setBlock(block, desiredTeam, desiredRot)
                                    if (desiredConfig != null && targetTile.build != null) {
                                        // The stored value is a flattened string (its original type is
                                        // lost before this ever reaches Commands.kt - see ask/9-1.md), so
                                        // reconstruct it against what the block itself declares it accepts
                                        // rather than guessing a type from the string alone. A block that
                                        // accepts an Item/Liquid/Block/UnitType round-trips through
                                        // Vars.content.byName, since MappableContent.toString() is exactly
                                        // that name. Anything the block declares that isn't one of the
                                        // simple types below (a Point2 link, a live Building reference)
                                        // cannot be reconstructed from a bare string; refuse rather than
                                        // hand the block a value of the wrong type.
                                        val configValue = reconstructConfig(block, desiredConfig, desiredKind)
                                        if (configValue != null) {
                                            targetTile.build.configure(configValue)
                                        } else {
                                            unrestoredConfigs += block.name
                                        }
                                    }
                                } else {
                                    targetTile.remove()
                                }
                            }
                            affectedCount++
                        }

                        for (p in Groups.player) {
                            Call.worldDataBegin(p.con)
                            Vars.netServer.sendWorldData(p)
                        }

                        playerData.send("command.rollback.success", target, affectedCount)
                        if (unrestoredConfigs.isNotEmpty()) {
                            playerData.send(
                                "command.rollback.config.unrestored",
                                unrestoredConfigs.size,
                                unrestoredConfigs.distinct().joinToString(", ")
                            )
                        }
                    } catch (e: Exception) {
                        playerData.err("command.rollback.failed")
                        Log.err("Failed to roll back the actions of ${target}", e)
                    }
                }
            } catch (e: Exception) {
                Core.app.post { playerData.err("command.rollback.failed") }
                Log.err("Failed to roll back the actions of $target", e)
            }
        }
    }

    /** Never without arguments: that is the way to the hub for everybody (ksp CommandProcessor, HubCommand). */
    @ClientCommand("hub", "[parameter] [ip] [parameters...]", "Go to the hub, where the server has /lobby. With a parameter: create a server to server point.")
    fun hub(playerData: PlayerData, arg: Array<out String>) {
        val type = arg[0]
        val x = playerData.player.tileX()
        val y = playerData.player.tileY()
        val name = Vars.state.map.name()
        var ip = ""
        var port = 6567
        if (arg.size > 1) {
            if (arg[1].contains(":")) {
                val address = arg[1].split(":").toTypedArray()
                ip = address[0]

                if (address[1].toIntOrNull() == null) {
                    playerData.err("command.hub.address.port.invalid")
                    return
                }
                port = address[1].toInt()
            } else {
                ip = arg[1]
            }
        }

        scope.launch {
            when (type) {
                "set" -> {
                    if (pluginData.hubMapName == null) {
                        pluginData.hubMapName = Vars.state.map.name()
                        playerData.send("command.hub.mode.on")
                    } else if (pluginData.hubMapName != Vars.state.map.name()) {
                        // hubMapName is one value shared by every server (task-124, unfixed - see
                        // ask/9b-1.md): naming it here at least tells the admin which map to look for,
                        // and that if it is not one of this server's own, another server set it.
                        playerData.err("command.hub.mode.exists.at", pluginData.hubMapName ?: "?")
                    } else {
                        pluginData.hubMapName = null
                        playerData.send("command.hub.mode.off")
                    }
                }

                "zone" -> {
                    if (!playerData.status.containsKey("hub_first") && !playerData.status.containsKey("hub_second")) {
                        if (ip.isEmpty()) {
                            playerData.err("command.hub.address.invalid")
                        } else {
                            playerData.status["hub_ip"] = ip
                            playerData.status["hub_port"] = port.toString()
                            playerData.status["hub_first"] = "true"
                            playerData.send("command.hub.zone.first")
                        }
                    } else {
                        playerData.send("command.hub.zone.process")
                    }
                }

                "block" -> if (arg.size != 3) {
                    playerData.err("command.hub.block.parameter")
                } else {
                    if (ip.isEmpty()) {
                        playerData.err("command.hub.address.invalid")
                    } else {
                        playerData.status["hub_block_ip"] = ip
                        playerData.status["hub_block_port"] = port.toString()
                        playerData.status["hub_block_desc"] = arg[2]
                        playerData.status["hub_block_selecting"] = "true"
                        playerData.send("command.hub.block.select")
                    }
                }

                "count" -> {
                    if (arg.size < 2) {
                        playerData.err("command.hub.count.parameter")
                    } else {
                        if (ip.isEmpty()) {
                            playerData.err("command.hub.address.invalid")
                        } else {
                            // No tile off the map.
                            val tile = Vars.world.tile(x, y)
                            if (tile == null) {
                                playerData.err("command.hub.block.invalid")
                            } else {
                                pluginData.data.warpCount.add(WarpCount(name, tile.pos(), ip, port))
                                playerData.send("command.hub.count", "$x:$y", arg[1])
                            }
                        }
                    }
                }

                "total" -> {
                    val tile = Vars.world.tile(x, y)
                    if (tile == null) {
                        playerData.err("command.hub.block.invalid")
                    } else {
                        pluginData.data.warpTotal.add(WarpTotal(name, tile.pos(), 0, 1))
                        playerData.send("command.hub.total", "$x:$y")
                    }
                }

                "remove" -> {
                    if (ip.isEmpty()) {
                        playerData.err("command.hub.address.invalid")
                    } else {
                        pluginData.data.warpBlock.removeAll { a -> a.ip == ip && a.port == port }
                        pluginData.data.warpZone.removeAll { a -> a.ip == ip && a.port == port }
                        playerData.send("command.hub.removed", arg[1])
                    }
                }

                "reset" -> {
                    pluginData.data.warpTotal.clear()
                    pluginData.data.warpCount.clear()
                    playerData.send("command.hub.reset")
                }

                else -> playerData.send("command.hub.help")
            }

            pluginData.update()
        }
    }

    @ClientCommand("setitem", "<item> <amount> [team]", "Set item to team core")
    fun setItem(playerData: PlayerData, arg: Array<out String>) {
        fun set(item: Item) {
            fun s(team: Team) {
                // Team.core() returns null when the team has no core (wiped out, or never had one) -
                // a plain Java platform type Kotlin will not stop you from dereferencing, and this was
                // dereferencing it twice with no check at all: a deterministic NPE.
                val core = team.core()
                if (core == null) {
                    playerData.err("command.setItem.no.core", team.name)
                    return
                }
                core.items[item] = arg[1].toInt().coerceIn(0, core.storageCapacity)
            }

            val amount = arg[1].toIntOrNull()
            if (amount != null) {
                if (arg.size == 3) {
                    val team = Team.all.find { a -> a.name == arg[2] }
                    if (team != null) {
                        s(team)
                    } else {
                        playerData.err("command.setItem.wrong.team")
                    }
                } else {
                    s(playerData.player.team())
                }
            } else {
                playerData.err("command.setItem.wrong.amount")
            }
        }

        val item = Vars.content.item(arg[0])
        if (item != null) {
            set(item)
        } else if (arg[0].equals("all", false)) {
            Vars.content.items().forEach {
                set(it)
            }
        } else {
            playerData.err("command.setItem.item.not.exists")
        }
    }

    /** Whether [sender] may act on [target], whose group must rank below the sender's; tells the sender when not. */
    private fun outranks(sender: PlayerData, target: PlayerData): Boolean {
        if (Permission.outranks(sender, target)) return true
        sender.err("command.permission.false")
        return false
    }

    /** [outranks] for an online player; one whose data is still loading is refused, their rank is not known yet. */
    private fun outranks(sender: PlayerData, target: Playerc): Boolean {
        val data = findPlayerData(target.uuid())
        if (data != null) return outranks(sender, data)
        sender.err("command.permission.false")
        return false
    }

    /**
     * [outranks] for a row read off the game thread (mute, unmute, rollback): by the stored group, as
     * those commands act on the account fleet-wide rather than on this session. [senderRank] is taken on
     * the game thread before the lookup.
     */
    private fun outranksStored(sender: PlayerData, senderRank: Int, target: PlayerData): Boolean {
        if (senderRank > Permission.storedRank(target)) return true
        sender.err("command.permission.false")
        return false
    }

    private fun rankOf(sender: PlayerData): Int = Permission.rank(Permission.effectiveGroup(sender))

    private fun validPermissionGroup(group: String, sender: PlayerData?): Boolean {
        if (Permission.hasGroup(group)) return true
        val list = Permission.groups.joinToString(", ")
        if (sender != null) {
            sender.err("command.setPerm.invalidGroup", group, list)
        } else {
            Log.warn(Bundle()["command.setPerm.invalidGroup", group, list])
        }
        return false
    }

    private fun applyPermissionGroup(data: PlayerData, group: String, sender: PlayerData?) {
        val previous = Permission.groupOf(data.uuid, data.permission)
        val hadUserEntry = Permission.hasUserEntry(data.uuid)
        val by = sender?.player?.plainName() ?: "console"
        // Who the confirm is about, read before it: whether the IP was trusted, and the group it had.
        val confirming = if (Permission.sessionUsid(data.player) != null && Permission.privileged(data.uuid, group)) {
            Permission.describeSession(data.uuid)
        } else {
            null
        }

        // permission_user.yaml is one file symlinked into every server and wins over the shared
        // permission column, so an entry written here would mask this group on all of them and be pushed
        // back over the shared row on every load. An entry the operator wrote by hand is kept in step;
        // setGroup never creates one. On a player online here setperm is also the confirm: their device
        // is bound and their IP trusted on every server. A plain group ends that trust.
        if (!Permission.setGroup(data.uuid, group, data, by)) {
            val problem = Permission.userFileProblem().orEmpty()
            if (sender != null) {
                sender.err("permission.user.file.invalid", problem)
            } else {
                Log.warn(Bundle()["permission.user.file.invalid", problem])
            }
            return
        }

        // The group change is live on this server the instant setGroup set data.permission - only its
        // durability is in question here. A failed write is not undone (the file half already committed,
        // and reverting the live group would desync this server from what the file now says), but the
        // admin is told, instead of a persistence failure being reported as an unqualified success.
        scope.launch {
            if (!data.update()) {
                Core.app.post {
                    if (sender != null) {
                        sender.err("command.setPerm.db.failed", data.name)
                    } else {
                        Log.warn(Bundle()["command.setPerm.db.failed", data.name])
                    }
                }
            }
        }

        if (sender != null) {
            sender.send("command.setPerm.success", data.name, group)
        } else {
            Log.info(Bundle()["command.setPerm.success", data.name, group])
        }
        if (confirming != null) {
            if (sender != null) sender.send("command.setPerm.confirmed", confirming) else Log.info(Bundle()["command.setPerm.confirmed", confirming])
        }

        // Undone by the same admin, and only while nothing has changed the group since; the session seen
        // now is confirmed again only if it is the same device.
        val usid = Permission.sessionUsid(data.player)
        Undo.record(sender, "setperm", data.uuid, Undo.label(data.uuid)) {
            Undo.permission(it, previous, hadUserEntry, group, usid, sender?.uuid)
        }
    }

    private fun withPermissionTarget(target: String, sender: PlayerData?, action: (PlayerData) -> kotlin.Unit) {
        val online = PlayerLookup.findOnline(target)
        if (online is PlayerLookup.Result.Found) {
            val data = players.find { it.uuid == online.value.uuid() }
            if (data == null || data.temporary) {
                if (sender != null) sender.err(PLAYER_NOT_REGISTERED) else Log.warn(Bundle()[PLAYER_NOT_REGISTERED])
            } else {
                action(data)
            }
            return
        }
        if (PlayerLookup.ambiguous(online, target, sender)) return

        val name = PlayerLookup.shortName(target)
        if (sender != null) sender.send("command.setPerm.queued", name) else Log.info(Bundle()["command.setPerm.queued", name])

        scope.launch {
            val data = (if (sender != null) PlayerLookup.offline(target, sender) else PlayerLookup.offline(target))
                ?: return@launch
            Core.app.post { action(data) }
        }
    }

    @ClientCommand("setperm", "[player] [group]", "Set the player's permission group.")
    fun setPerm(playerData: PlayerData, arg: Array<out String>) {
        if (arg.size < 2) {
            // Only groups below the caller's own: the check further down refuses the rest, so they would be dead buttons.
            val groups = Permission.groups.filter { Permission.rank(it) < rankOf(playerData) }
            if (groups.isEmpty()) return playerData.err("command.permission.false")
            val bundle = playerData.bundle
            val command = CommandRegistry.registered("setperm")
            fun pickGroup(who: String) = ChoicePicker.open(
                playerData, bundle["command.menu.setperm.title"], "/$command", groups.map { it to it }
            ) { p, group -> runAsPlayer(p, "$command $who $group") }
            if (arg.isEmpty()) {
                pickPlayerFor(playerData, "setperm", filter = { Permission.outranks(playerData, it) }) { pickGroup("#${it.entityId}") }
            } else {
                // Pinned to this session now: a prefix may match someone else by the time the group is picked.
                val online = PlayerLookup.findOnline(arg[0])
                if (PlayerLookup.ambiguous(online, arg[0], playerData)) return
                val sid = (online as? PlayerLookup.Result.Found)?.value?.let { PlayerLookup.sessionId(it.uuid()) }
                pickGroup(sid?.let { "#$it" } ?: arg[0])
            }
            return
        }
        if (!validPermissionGroup(arg[1], playerData)) return
        // Only the console hands out a group at or above the sender's own, or moves someone who holds one.
        if (Permission.rank(arg[1]) >= Permission.rank(Permission.effectiveGroup(playerData))) {
            playerData.err("command.permission.false")
            return
        }
        withPermissionTarget(arg[0], playerData) { data ->
            if (outranks(playerData, data)) {
                confirmed(playerData, "setperm", "command.menu.confirm.setperm", data.name, arg[1]) {
                    // The sender's group or the target's may have changed while the menu was open.
                    if (Permission.rank(arg[1]) >= rankOf(playerData)) playerData.err("command.permission.false")
                    else if (outranks(playerData, data)) applyPermissionGroup(data, arg[1], playerData)
                }
            }
        }
    }

    @ServerCommand("setperm", "<player> <group>", "Set the player's permission group.")
    fun setPerm(arg: Array<out String>) {
        if (!validPermissionGroup(arg[1], null)) return
        withPermissionTarget(arg[0], null) { data -> applyPermissionGroup(data, arg[1], null) }
    }

    private fun printPermission(data: PlayerData) {
        val bundle = Bundle()
        val source = if (Permission.hasUserEntry(data.uuid)) "command.perm.source.file" else "command.perm.source.database"
        Log.info(
            bundle[
                "command.perm.result",
                data.name,
                data.uuid,
                Permission.groupOf(data.uuid, data.permission),
                Permission.isAdmin(data.uuid, data.permission),
                bundle[source]
            ]
        )
    }

    @ServerCommand("perm", "<player>", "Show the player's effective permission group.")
    fun perm(arg: Array<out String>) {
        withPermissionTarget(arg[0], null) { data -> printPermission(data) }
    }

    @ClientCommand("skip", "<wave>", "Start n wave immediately")
    fun skip(playerData: PlayerData, arg: Array<out String>) {
        val wave = arg[0].toIntOrNull()
        if (wave != null) {
            if (wave <= 0) {
                playerData.err("command.skip.number.low")
            } else if (wave > conf.command.skip.adminLimit) {
                // Every wave is spawned before this command returns, on the main thread, so the count the
                // caller picks is how long the server stops ticking and how many units it allocates.
                playerData.err("command.skip.number.high", conf.command.skip.adminLimit)
            } else {
                val previousWave = Vars.state.wave
                repeat(wave) {
                    Vars.spawner.spawnEnemies()
                    Vars.state.wave++
                    Vars.state.wavetime = Vars.state.rules.waveSpacing
                    // task-131/task-074: this advances the wave the same way the game's own timer does,
                    // but never told anything listening for a wave to actually pass - wave-based records
                    // (achievements, stats) silently missed every skipped wave.
                    Events.fire(WaveEvent())
                }
                playerData.send("command.skip.process", previousWave, Vars.state.wave)
            }
        } else {
            playerData.err("command.skip.number.invalid")
        }
    }

    @ClientCommand(
        "spawn",
        "<unit/block> <name> [amount(rotate)/block_team] [unit_team]",
        "Spawn units or block at the player's current location."
    )
    fun spawn(playerData: PlayerData, arg: Array<out String>) {
        val player = playerData.player

        val type = arg[0]
        val name = arg[1]
        val parameter = if (arg.size == 3) {
            arg[2].toIntOrNull() ?: selectTeam(arg[2])
        } else {
            1
        }
        val team = if (arg.size == 4) selectTeam(arg[3]) else player.team()
        val spread = (Vars.tilesize * 1.5).toFloat()

        when {
            type.equals("unit", true) -> {
                val unit = Vars.content.units().find { unitType: UnitType -> unitType.name == name }
                if (unit != null) {
                    if (parameter is Int) {
                        if (parameter > CommandsTuning.SPAWN_UNIT_LIMIT) {
                            playerData.err("command.spawn.number")
                        } else if (!unit.hidden) {
                            // useUnitCap only gates Units.canCreate, which factory blocks (Reconstructor,
                            // UnitAssembler, UnitFactory, UnitCargoLoader) consult before producing a unit.
                            // UnitType.spawn/create - what this command actually calls - never reads it, so
                            // setting it false here bought nothing for this command and left the cap
                            // disabled for that unit type's factories server-wide until restart.
                            isCheated = true
                            repeat(parameter) {
                                Tmp.v1.rnd(spread)
                                unit.spawn(team, player.x + Tmp.v1.x, player.y + Tmp.v1.y)
                            }
                        } else {
                            playerData.err("command.spawn.unit.invalid")
                        }
                    } else {
                        playerData.err("command.spawn.number")
                    }
                } else {
                    playerData.err("command.spawn.invalid")
                }
            }

            type.equals("block", true) -> {
                if (Vars.content.blocks().find { a -> a.name == name } != null) {
                    isCheated = true
                    Call.constructFinish(
                        player.tileOn(),
                        Vars.content.blocks().find { a -> a.name.equals(name, true) },
                        player.unit(),
                        0,
                        team,
                        null
                    )
                } else {
                    playerData.err("command.spawn.invalid")
                }
            }

            else -> {
                return
            }
        }
    }

    @ClientCommand("status", description = "Show current server status")
    fun status(playerData: PlayerData) {
        val bundle = playerData.bundle

        fun longToTime(seconds: Long): String {
            val min = seconds / 60
            val hour = min / 60
            val days = hour / 24
            return String.format("%d:%02d:%02d:%02d", days % 365, hour % 24, min % 60, seconds % 60)
        }

        val message = StringBuilder()
        message.append(
            """
                [#2B60DE]========================================[]
                ${bundle["command.status.name"]}: ${Vars.state.map.name()}[white]
                ${bundle["command.status.creator"]}: ${Vars.state.map.author()}[white]
                TPS: ${Core.graphics.framesPerSecond}/60
                ${bundle["command.status.banned", Vars.netServer.admins.banned.size]}
                ${bundle["command.status.playtime"]}: $playTime
                ${bundle["command.status.uptime"]}: $uptime
            """.trimIndent()
        )

        if (Vars.state.rules.pvp) {
            message.appendLine()
            message.appendLine(
                """
                    [#2B60DE]========================================[]
                    [#DEA82A]${bundle["command.status.pvp"]}[]
                """.trimIndent()
            )

            // The members' average win rate: how strong the team's players are, not the team's own record.
            fun winPercentage(team: Team): Double = players.filter { it.player.team() == team }
                .map { pvpWinRate(it.pvpWinCount.toInt(), it.pvpLoseCount.toInt()) }
                .average().let { if (it.isNaN()) 0.0 else it }

            val teamRate = mutableMapOf<Team, Double>()
            var teams = arrayOf<Pair<Team, Int>>()
            for (a in Vars.state.teams.active) {
                val rate: Double = winPercentage(a.team)
                teamRate[a.team] = rate
                teams += Pair(a.team, a.players.size)
            }

            teamRate.forEach {
                message.appendLine("${it.key.coloredName()} : ${it.value.toInt()}%")
            }
        }

        ChoicePicker.open<Unit>(playerData, "[#DEA82A]${bundle["command.status.info"]}[]", message.toString().trimEnd('\n'), emptyList()) { _, _ -> }
    }

    @ClientCommand("strict", "[player]", "Set whether the target player can build or not.")
    fun strict(playerData: PlayerData, arg: Array<out String>) {
        if (arg.isEmpty()) {
            pickPlayerFor(playerData, "strict")
            return
        }
        val target = PlayerLookup.onlineData(arg[0], playerData) ?: return
        if (!outranks(playerData, target)) return
        target.strictMode = !target.strictMode
        scope.launch { target.update() }
        val undo = if (target.strictMode) ".undo" else ""
        playerData.send("command.strict$undo", target.name)
        val previous = !target.strictMode
        Undo.record(playerData, "strict", target.uuid, Undo.label(target.uuid)) { Undo.strict(it, previous) }
    }

    @ServerCommand("strict", "<player>", "Set whether the target player can build or not.")
    fun strict(arg: Array<out String>) {
        val bundle = Bundle()
        val target = PlayerLookup.onlineData(arg[0]) ?: return
        target.strictMode = !target.strictMode
        scope.launch { target.update() }
        val undo = if (target.strictMode) ".undo" else ""
        Log.info(bundle["command.strict$undo", target.name])
        val previous = !target.strictMode
        Undo.record(null, "strict", target.uuid, Undo.label(target.uuid)) { Undo.strict(it, previous) }
    }

    @ClientCommand("t", "<message...>", "Send a message only to your teammates.")
    fun t(playerData: PlayerData, arg: Array<out String>) {
        // Team chat went straight to sendMessage, so none of the five registered chat filters saw it:
        // this plugin's mute and global-mute check, the word blacklist, the keyboard-layout rewrite, a
        // running vote, and the engine's own anti-spam. filterMessage is the only thing that runs them,
        // and vanilla's own /t calls it, so this restores what replacing that command had removed.
        // The chatMuted check that used to stand here is the first of those filters and, unlike this
        // command, tells the player why they were refused. A message beginning with "/" is dropped, as
        // it is in public chat.
        val message = Vars.netServer.admins.filterMessage(playerData.player.self(), arg[0]) ?: return
        Groups.player.each({ p -> p.team() === playerData.player.team() }) { o ->
            o.sendMessage("[#" + playerData.player.team().color.toString() + "]<T>[] ${playerData.player.coloredName()} [orange]>[white] $message")
        }
    }

    @ClientCommand("votemap", "<id>", "Start a vote to change to the map with the given ID (see /maps)")
    fun voteMap(playerData: PlayerData, arg: Array<out String>) {
        vote(playerData, arrayOf("map", arg[0], playerData.bundle["command.votemap.reason"]))
    }

    @ClientCommand("rtv", "[id/name]", "Vote to move on to the next map, or to the map with this ID or name (see /maps)")
    fun rtv(playerData: PlayerData, arg: Array<out String>) {
        Rtv.vote(playerData, arg.firstOrNull())
    }

    @ClientCommand("team", "[team] [name]", "Set player team")
    fun team(playerData: PlayerData, arg: Array<out String>) {
        if (arg.isEmpty()) {
            ChoicePicker.open(
                playerData, playerData.bundle["command.menu.team.title"], "",
                listOf(Team.derelict, Team.sharded, Team.crux, Team.green, Team.malis, Team.blue).map { "[#${it.color}]${it.name}[]" to it.name }
            ) { p, name -> runAsPlayer(p, "${CommandRegistry.registered("team")} $name") }
            return
        }
        val team = selectTeam(arg[0])

        if (arg.size == 1) {
            movePlayerToTeam(playerData.player, team)
        } else if (Permission.check(playerData, "team.other")) {
            val other = PlayerLookup.online(arg[1], playerData)
            if (other != null && (other.uuid() == playerData.uuid || outranks(playerData, other))) {
                val previous = other.team()
                movePlayerToTeam(other, team)
                Undo.record(playerData, "team", other.uuid(), Undo.label(other.uuid())) { Undo.team(it, previous) }
            }
        }
    }

    @ServerCommand("team", "<team> <name>", "Set player team")
    fun team(arg: Array<out String>) {
        val team = selectTeam(arg[0])
        val other = PlayerLookup.online(arg[1])
        if (other != null) {
            val previous = other.team()
            movePlayerToTeam(other, team)
            Undo.record(null, "team", other.uuid(), Undo.label(other.uuid())) { Undo.team(it, previous) }
        }
    }

    private fun applyTempBan(uuid: String, name: String, expire: LocalDateTime, reason: String?) {
        val bundle = Bundle()
        val message = bundle["command.tempBan.banned", name, "Server", expire.toString()]
        // banPlayerID returns false when the id was already banned (permanently, or by an earlier
        // tempban) and did nothing. The caller still moves the expiry, which is the deliberate part
        // of a re-tempban; what must not happen is treating this as a fresh ban for Undo purposes,
        // because Undo.unban lifts the ban outright and would wipe out a ban that predates this call.
        val freshBan = Vars.netServer.admins.banPlayerID(uuid)
        Groups.player.find { it.uuid() == uuid }?.kick(reason ?: message)
        if (freshBan) {
            Undo.record(null, "tempban", uuid, Undo.label(uuid)) { Undo.unban(it, false) }
            Log.info(message)
        } else {
            Log.warn(bundle["command.tempBan.already.banned", name, expire.toString()])
        }
    }

    // todo tempban client -> server
    @OptIn(ExperimentalTime::class)
    @ServerCommand("tempban", "<player> <time> [reason...]", "Ban the player for a certain period of time")
    fun tempBan(arg: Array<out String>) {
        val bundle = Bundle()
        val minute = arg[1].toIntOrNull()

        // Zero or less is over before it begins: the sweep would lift the ban within half a minute
        if (minute == null || minute < 1) {
            Log.warn(bundle["command.tempBan.not.number"])
            return
        }

        val admins = Vars.netServer.admins
        val expire = Clock.System.now().plus(minute.minutes).toLocalDateTime(systemTimezone)
        val reason = if (arg.size > 2) arg[2] else null
        val online = (PlayerLookup.findOnline(arg[0]) as? PlayerLookup.Result.Found)?.value
        val uuid = online?.uuid() ?: arg[0].takeIf { admins.getInfoOptional(it) != null }

        if (uuid != null) {
            applyTempBan(uuid, online?.plainName() ?: admins.getInfo(uuid).lastName, expire, reason)
            scope.launch { TempBan.setBanExpire(uuid, expire) }
            return
        }

        scope.launch {
            val target = PlayerLookup.offline(arg[0]) ?: return@launch
            // applyTempBan mutates Vars.netServer.admins and kicks a Player; both are engine state the
            // main thread also touches, and this coroutine is not that thread. setBanExpire has no
            // ordering dependency on it (a database write, independent of the in-engine ban), so it is
            // left running here rather than also bounced through Core.app.post.
            Core.app.post { applyTempBan(target.uuid, target.name, expire, reason) }
            TempBan.setBanExpire(target.uuid, expire)
        }
    }

    @OptIn(ExperimentalTime::class)
    @ClientCommand("time", description = "Show current server time")
    fun time(playerData: PlayerData) {
        val now = Clock.System.now().toString()
        playerData.send("command.time", now)
    }

    @ClientCommand("tp", "[player]", "Teleport to other players")
    fun tp(playerData: PlayerData, arg: Array<out String>) {
        if (arg.isEmpty()) {
            pickPlayerFor(playerData, "tp", filter = { seesAcrossTeams(playerData) || it.player.team() == playerData.player.team() })
            return
        }
        val other = PlayerLookup.online(arg[0], playerData) ?: return
        if (!seesAcrossTeams(playerData) && other.team() != playerData.player.team()) {
            playerData.err("command.permission.false")
            return
        }

        playerData.player.unit()?.x(other.x)
        playerData.player.unit()?.y(other.y)
        Call.setPosition(playerData.player.con(), other.x, other.y)
        Call.setCameraPosition(playerData.player.con(), other.x, other.y)
    }

    @ClientCommand("track", description = "Display the mouse positions of players.")
    fun track(playerData: PlayerData) {
        playerData.mouseTracking = !playerData.mouseTracking
        val msg = if (!playerData.mouseTracking) ".disabled" else ""
        playerData.send("command.track.toggle$msg")
    }

    @ServerCommand("permaban", "<player>", "Make an existing ban permanent by clearing its expiry")
    fun permaban(arg: Array<out String>) {
        val bundle = Bundle()
        scope.launch {
            val found = PlayerLookup.findExact(arg[0])
            if (PlayerLookup.ambiguous(found, arg[0], null)) return@launch
            val uuid = if (found is PlayerLookup.Result.Found) found.value.uuid else arg[0]

            val data = findPlayerData(uuid)?.takeIf { !it.temporary } ?: getPlayerData(uuid)
            val orphan = pluginData.data.tempBans[uuid]
            val previous = data?.banExpireDate
                ?: orphan?.let { runCatching { LocalDateTime.parse(it) }.getOrNull() }

            if (found !is PlayerLookup.Result.Found && data == null && orphan == null) {
                Log.warn(bundle[PlayerLookup.NOT_FOUND])
                return@launch
            }

            // Only the expiry. Not unbanPlayerID, which drops every ip ban the player has and does not
            // put them back when the id is banned again. Withdrawing the scheduler's lifting token is
            // clearBanExpire's own business and is documented there.
            TempBan.clearBanExpire(uuid)

            // That call logs a database failure and carries on, so the row is read back rather than
            // telling a moderator the ban is permanent when the write never landed.
            val cleared = getPlayerData(uuid)?.banExpireDate == null && !pluginData.data.tempBans.containsKey(uuid)

            when {
                !cleared -> Log.warn(bundle["command.permaban.failed", uuid])
                previous == null -> Log.info(bundle["command.permaban.none", uuid])
                else -> {
                    Log.info(bundle["command.permaban.done", uuid])
                    Undo.record(null, "permaban", uuid, Undo.label(uuid)) {
                        scope.launch { TempBan.setBanExpire(it, previous) }
                    }
                }
            }

            // The ban list is game state, and this server may not be the one holding the ban: the expiry
            // is shared through the database, the ban is not.
            Core.app.post {
                if (cleared && !Vars.netServer.admins.isIDBanned(uuid)) {
                    Log.warn(bundle["command.permaban.not.banned", uuid])
                }
            }
        }
    }

    @ServerCommand("unban", "<player>", "Unban player")
    fun unban(arg: Array<out String>) {
        val bundle = Bundle()
        Log.info(bundle["command.unban.queued", arg[0]])
        scope.launch {
            val found = PlayerLookup.findExact(arg[0])
            if (PlayerLookup.ambiguous(found, arg[0], null)) return@launch
            val uuid = if (found is PlayerLookup.Result.Found) found.value.uuid else arg[0]
            TempBan.clearBanExpire(uuid)

            // unbanPlayerID/unbanPlayerIP mutate Vars.netServer.admins, engine state the main thread
            // also reads and writes; this coroutine is not that thread.
            Core.app.post {
                if (!Vars.netServer.admins.unbanPlayerID(uuid)) {
                    if (!Vars.netServer.admins.unbanPlayerIP(arg[0])) {
                        Log.warn(bundle[PlayerLookup.NOT_FOUND])
                    } else {
                        Log.info(bundle["command.unban.ip", arg[0]])
                    }
                } else {
                    Log.info(bundle["command.unban.id", uuid])
                    Undo.record(
                        null, "unban", uuid, Undo.label(uuid), "command.undo.button.banAgain"
                    ) { Undo.ban(it) }
                }
            }
        }
    }

    @ClientCommand("unban", "<player>", "Unban player")
    fun unban(playerData: PlayerData, arg: Array<out String>) {
        scope.launch {
            val found = PlayerLookup.findExact(arg[0])
            if (PlayerLookup.ambiguous(found, arg[0], playerData)) return@launch
            val uuid = if (found is PlayerLookup.Result.Found) found.value.uuid else arg[0]
            TempBan.clearBanExpire(uuid)

            // unbanPlayerID/unbanPlayerIP mutate Vars.netServer.admins, engine state the main thread
            // also reads and writes; this coroutine is not that thread.
            Core.app.post {
                if (!Vars.netServer.admins.unbanPlayerID(uuid)) {
                    if (!Vars.netServer.admins.unbanPlayerIP(arg[0])) {
                        playerData.err(PLAYER_NOT_FOUND)
                    } else {
                        playerData.send("command.unban.ip", arg[0])
                    }
                } else {
                    playerData.send("command.unban.id", uuid)
                    Undo.record(
                        playerData, "unban", uuid, Undo.label(uuid), "command.undo.button.banAgain"
                    ) { Undo.ban(it) }
                }
            }
        }
    }

    @ClientCommand("undo", "[id/list]", "Undo the last administrative action.")
    fun undo(playerData: PlayerData, arg: Array<out String>) {
        val bundle = playerData.bundle
        val stack = Undo.stack(playerData.uuid)

        if (arg.isNotEmpty() && arg[0].equals("list", true)) {
            if (stack.isEmpty()) {
                playerData.send("command.undo.empty")
            } else {
                PagedMenu(
                    playerData, bundle["command.undo.list.title"], stack, CommandsTuning.LIST_PAGE_SIZE,
                    closeLabel = bundle["command.menu.close"],
                    label = { bundle["command.undo.list", it.id.toString(), it.description] }
                ) { p, entry ->
                    showCard(
                        p, bundle["command.undo.menu.title"], entry.description,
                        arrayOf(arrayOf(bundle["command.undo.button.undo"], bundle["command.menu.back"]))
                    ) { player, select ->
                        if (select == 0) runAsPlayer(player, "undo ${entry.id}") else show(player)
                    }
                }
            }
            return
        }

        val entry = Undo.take(playerData.uuid, if (arg.isEmpty()) null else (arg[0].toIntOrNull() ?: -1))
        if (entry == null) {
            if (stack.isEmpty()) playerData.send("command.undo.empty") else playerData.err("command.undo.invalid")
            return
        }
        entry.revert(entry.targetUuid)
        // Undo.take removed the entry before revert ran, so a refused revert cannot be retried and
        // saying "done" would leave the admin believing an action was undone that was not. Only the
        // setperm revert can fail this way, and only through the permission file: Permission.kt's
        // userFileProblem is persistent state, so checking it for every action would report a
        // permission error after a mute undo that worked. Same key and same shape as the forward
        // /setperm path above, so both halves say the same thing in the same words about the same file.
        val undoProblem = if (entry.action == "setperm") Permission.userFileProblem() else null
        if (undoProblem != null) {
            playerData.err("permission.user.file.invalid", undoProblem)
        } else {
            playerData.send("command.undo.done", entry.description)
        }
    }

    @ServerCommand("undo", "[id/list]", "Undo the last administrative action.")
    fun undo(arg: Array<out String>) {
        val bundle = Bundle()
        val stack = Undo.stack(Undo.CONSOLE)

        if (arg.isNotEmpty() && arg[0].equals("list", true)) {
            if (stack.isEmpty()) {
                Log.info(bundle["command.undo.empty"])
            } else {
                stack.forEach { entry ->
                    Log.info(bundle["command.undo.list", entry.id.toString(), entry.description])
                }
            }
            return
        }

        val entry = Undo.take(Undo.CONSOLE, if (arg.isEmpty()) null else (arg[0].toIntOrNull() ?: -1))
        if (entry == null) {
            Log.info(bundle[if (stack.isEmpty()) "command.undo.empty" else "command.undo.invalid"])
            return
        }
        entry.revert(entry.targetUuid)
        // Same reasoning as the client /undo above.
        val undoProblem = if (entry.action == "setperm") Permission.userFileProblem() else null
        if (undoProblem != null) {
            Log.warn(bundle["permission.user.file.invalid", undoProblem])
        } else {
            Log.info(bundle["command.undo.done", entry.description])
        }
    }

    @ClientCommand("unmute", "[player]", "Unmute player")
    fun unmute(playerData: PlayerData, arg: Array<out String>) {
        if (arg.isEmpty()) {
            pickPlayerFor(playerData, "unmute")
            return
        }
        val senderRank = rankOf(playerData)
        scope.launch {
            val target = PlayerLookup.offline(arg[0], playerData) ?: return@launch
            if (!outranksStored(playerData, senderRank, target)) return@launch
            target.chatMuted = false
            target.update()
            playerData.send("command.unmute", target.name)
            Undo.record(playerData, "unmute", target.uuid, Undo.label(target.uuid)) { Undo.mute(it, true) }
        }
    }

    @ServerCommand("unmute", "<player>", "Unmute player")
    fun unmute(arg: Array<out String>) {
        val bundle = Bundle()
        scope.launch {
            val target = PlayerLookup.offline(arg[0]) ?: return@launch
            target.chatMuted = false
            target.update()
            Log.info(bundle["command.unmute", target.name])
            Undo.record(null, "unmute", target.uuid, Undo.label(target.uuid)) { Undo.mute(it, true) }
        }
    }

    @ClientCommand("url", "<command>", "Opens a URL contained in a specific command.")
    fun url(playerData: PlayerData, arg: Array<out String>) {
        // todo url 목록을 읽고 추가하는 기능 만들기
        when (arg[0]) {
            "effect" -> {
                Call.openURI(
                    playerData.player.con(),
                    "https://github.com/Anuken/Mindustry/blob/master/core/src/mindustry/content/Fx.java"
                )
            }

            else -> {}
        }
    }

    @ClientCommand("weather", "[weather] [seconds]", "Adds a weather effect to the map.")
    fun weather(playerData: PlayerData, arg: Array<out String>) {
        val bundle = playerData.bundle
        val command = CommandRegistry.registered("weather")
        fun askSeconds(type: String) = TextInput.ask(
            playerData.player.self(), bundle["command.menu.weather.title"], bundle["command.menu.weather.seconds"], 6, numeric = true
        ) { p, seconds -> runAsPlayer(p, "$command $type $seconds") }
        if (arg.isEmpty()) {
            ChoicePicker.open(
                playerData, bundle["command.menu.weather.title"], "",
                listOf("snow", "sandstorm", "sporestorm", "fog", "suspendParticles", "rain").map { it to it }
            ) { _, type -> askSeconds(type) }
            return
        }
        if (arg.size == 1) {
            askSeconds(arg[0])
            return
        }
        val weather = when (arg[0]) {
            "snow" -> Weathers.snow
            "sandstorm" -> Weathers.sandstorm
            "sporestorm" -> Weathers.sporestorm
            "fog" -> Weathers.fog
            "suspendParticles" -> Weathers.suspendParticles
            else -> Weathers.rain
        }
        try {
            val duration = arg[1].toInt()
            Call.createWeather(
                weather,
                (Random.nextDouble() * 100).toFloat(),
                (duration * 8).toFloat(),
                10f,
                10f
            )
        } catch (_: NumberFormatException) {
            playerData.err("command.weather.not.number")
        }
    }

    /** `/vote` typed bare: the vote types this player may start as buttons; each pick asks for what its typed form needs, then runs it. */
    private fun voteMenu(playerData: PlayerData) {
        val bundle = playerData.bundle
        val command = CommandRegistry.registered("vote")
        val types = VOTE_TYPES.filter { Permission.check(playerData, "vote.$it") }
        if (types.isEmpty()) return playerData.err("command.vote.arg.empty")
        fun ask(title: String, line: String, numeric: Boolean = false, default: String = "") = TextInput.ask(
            playerData.player.self(), bundle["command.menu.vote.title"], title, 120, default, numeric
        ) { p, text -> runAsPlayer(p, "$command $line $text") }
        ChoicePicker.open(
            playerData, bundle["command.menu.vote.title"], "", types.map { bundle["command.menu.vote.$it"] to it }
        ) { p, type ->
            when (type) {
                "kick" -> pickPlayerFor(playerData, "vote", filter = { !Vars.state.rules.pvp || it.player.team() == playerData.player.team() }) {
                    ask(bundle["command.menu.vote.reason"], "kick #${it.entityId}")
                }

                "map" -> PagedMenu(
                    playerData, bundle["command.menu.vote.map"], mapsById(), PICKER_PAGE_SIZE,
                    closeLabel = bundle["command.menu.close"], fullNav = true, label = { it.plainName() }
                ) { _, map ->
                    // The list may reload before the reason comes back, so the index is resolved then, from the picked file.
                    TextInput.ask(
                        playerData.player.self(), bundle["command.menu.vote.title"], bundle["command.menu.vote.reason"], 120, default = bundle["command.votemap.reason"]
                    ) { p, text ->
                        val id = mapsById().indexOfFirst { it.file == map.file }
                        if (id >= 0) runAsPlayer(p, "$command map $id $text") else playerData.err("command.vote.map.not.exists")
                    }
                }

                "skip" -> ask(bundle["command.menu.vote.skip"], "skip", numeric = true)
                "back" -> ask(bundle["command.menu.vote.reason"], "back")
                else -> runAsPlayer(p, "$command $type")
            }
        }
    }

    @ClientCommand("vote", "[kick/map/gg/skip/back/random/draw] [player/amount/world/\"map-name\"] [reason...]", "Start voting")
    fun vote(playerData: PlayerData, arg: Array<out String>) {
        vote(playerData, arg, confirmedAlone = false)
    }

    /** [confirmedAlone]: this is the Yes of the menu a PvP player alone in their team gets before giving up. */
    private fun vote(playerData: PlayerData, arg: Array<out String>, confirmedAlone: Boolean) {
        val coolTime = "command.vote.coolTime"
        val noReason = "command.vote.no.reason"
        val mapNotFound = "command.vote.map.not.exists"

        fun start(voteData: VoteData) {
            // A kick takes a running surrender vote's place (VoteSystem): a griefer's /gg must not shield them.
            if (!isVoting || isSurrenderVoting && voteData.type == VoteType.Kick) {
                isVoting = true
                if (!ModuleRuntime.startVote(voteData)) {
                    isVoting = false
                    playerData.err("command.vote.unavailable")
                }
            } else {
                playerData.err("command.vote.process")
            }
        }

        if (arg.isEmpty()) {
            voteMenu(playerData)
            return
        }

        if (arg[0] == "reset") {
            if (!Permission.check(playerData, "vote.reset")) return
            isVoting = false
            nextVoteAvailable = timeSource.markNow()
            voterCooldown.clear()
            teamSurrenderCooldown.clear()
            playerSurrenderCooldown.clear()
            playerData.send("command.vote.reset")
            return
        }

        if (refuseAfterRound(playerData)) return

        // A PvP team giving up decides only for itself: it needs no trust and no minimum size, and has cooldowns of
        // its own, so that it holds back no other vote (VoteSystem.missing).
        val surrender = arg[0] == "gg" && Vars.state.rules.pvp

        val cooldown = if (surrender) null else voterCooldown[playerData.uuid]
        if (cooldown != null) {
            if (!cooldown.hasPassedNow()) {
                playerData.err(coolTime)
                return
            } else {
                voterCooldown.remove(playerData.uuid)
            }
        }

        val solo = players.size == 1 && arg[0] == "map"
        // Mirrors VoteSystem.check()'s own electorate: Electorate's rule, team-scoped on a PvP map,
        // server-wide otherwise. The gate and the pass threshold have to count the same electorate, or a
        // team that is mostly eliminated (marked afk once unable to respawn - Team.derelict, a core wipe)
        // can be blocked from starting any vote by players elsewhere on the map who were never going to
        // vote in it anyway. The starter is seeded as the first yes, so they have to be able to vote too.
        // A lone player's `vote map` is no vote at all (the solo hatch below loads the map directly).
        val team = playerData.player.team()
        val electorate = if (surrender) Electorate.forSurrender(team) else Electorate.forVote(team)
        if (!solo && !electorate.castBy(playerData, starts = arg[0] == "kick")) {
            playerData.err("command.vote.ineligible")
            return
        }
        val eligibleVoters = electorate.count()
        if (!solo && !surrender && eligibleVoters <= VoteStartTuning.SMALL_SERVER_VOTERS && !Permission.check(playerData, "vote.admin")) {
            playerData.err("command.vote.enough")
            return
        }

        when (arg[0]) {
            "kick" -> {
                if (!Permission.check(playerData, "vote.kick")) return
                if (arg.size != 3) {
                    playerData.err(noReason)
                    return
                }
                val target = PlayerLookup.online(arg[1], playerData)
                if (target != null) {
                    val targetData = players.find { it.uuid == target.uuid() }
                    if (Vars.state.rules.pvp && target.team() != playerData.player.team()) {
                        // The poll below is scoped to the starter's team, so a target on another team
                        // would be kicked by a vote that team never saw - and a player alone on a team
                        // would decide it unopposed. Vanilla refuses a cross-team votekick outright.
                        playerData.err("command.vote.kick.target.admin", target.plainName())
                    } else if (targetData == null || target.admin()) {
                        // Still loading (no data, so no kick.admin check below can run) or an admin.
                        playerData.err("command.vote.kick.target.admin", target.plainName())
                    } else if (Permission.check(targetData, "kick.admin")) {
                        // A dedicated key: the reused admin key takes {0} and this call never supplied
                        // one, so the refusal rendered a literal "{0}" placeholder.
                        playerData.err("command.vote.kick.target.kickAdmin")
                    } else if (!nextVoteAvailable.hasPassedNow()) {
                        // gg/skip/random/draw all obey this cooldown; kick did not, exempting it from the
                        // same anti-spam limit every other vote type is held to.
                        playerData.err(coolTime)
                    } else {
                        val voteData = VoteData(
                            target = target,
                            targetUUID = target.uuid(),
                            reason = arg[2],
                            type = VoteType.Kick,
                            starter = playerData
                        )
                        if (Vars.state.rules.pvp) {
                            voteData.team = playerData.player.team()
                        }
                        nextVoteAvailable = timeSource.markNow().plus(VoteStartTuning.COOLDOWN_MINUTES.minutes)
                        start(voteData)
                    }
                }
            }

            // vote map <map name> <reason>
            "map" -> {
                if (!Permission.check(playerData, "vote.map")) return
                if (arg.size == 1) {
                    playerData.err("command.vote.no.map")
                    return
                }
                // A quoted name may hold spaces (`vote map "Desert Fortress" reason`); the reason is what follows it.
                // Arc splits on every single space, so `map  name` would leave an empty arg[1]: parse the rejoined rest.
                val rest = arg.drop(1).joinToString(" ").trimStart()
                val close = if (rest.startsWith('"')) rest.indexOf('"', 1) else -1
                val query = if (close > 0) rest.substring(1, close) else rest.substringBefore(' ')
                val reason = (if (close > 0) rest.substring(close + 1) else rest.substringAfter(' ', "")).trim()
                if (reason.isEmpty()) {
                    playerData.err(noReason)
                    return
                }
                // findMap("") would match the first map by "contains"
                val target = if (query.isBlank()) null else findMap(query, nameOnly = close > 0)
                if (target == null) {
                    playerData.err(mapNotFound)
                } else if (players.size != 1) {
                    // gg/skip/random/draw all obey this cooldown; map did not. The solo path below
                    // is a direct change with no vote and is rightly exempt, same as the gate above.
                    if (isCurrentMap(target)) {
                        // A vote to move on to the map being played; alone, the direct load below is a restart
                        playerData.err("command.vote.map.current", target.plainName())
                    } else if (!nextVoteAvailable.hasPassedNow()) {
                        playerData.err(coolTime)
                    } else {
                        val voteData = VoteData(
                            type = VoteType.Map,
                            map = target,
                            reason = reason,
                            starter = playerData
                        )
                        nextVoteAvailable = timeSource.markNow().plus(VoteStartTuning.COOLDOWN_MINUTES.minutes)
                        start(voteData)
                    }
                } else {
                    isSurrender = true
                    loadMapNow(target, Vars.state.rules.mode())
                }
            }

            // vote gg
            "gg" -> {
                if (!Permission.check(playerData, "vote.gg")) return
                val alone = surrender && eligibleVoters == 1
                val ready = if (surrender) {
                    listOfNotNull(teamSurrenderCooldown[team], playerSurrenderCooldown[playerData.uuid]).all { it.hasPassedNow() }
                } else {
                    nextVoteAvailable.hasPassedNow()
                }
                if (!ready) {
                    playerData.err(coolTime)
                } else if (alone && !confirmedAlone) {
                    // Nobody to vote with, so one Yes stands in for the vote: a mistyped /gg ends no game.
                    val round = Vars.state.rules
                    confirmed(playerData, "vote.gg", "command.menu.confirm.surrender") {
                        // A menu left open into the next round, or past a team change, gives up nothing.
                        if (Vars.state.rules === round && playerData.player.team() == team) {
                            vote(playerData, arg, confirmedAlone = true)
                        }
                    }
                } else {
                    val voteData = VoteData(
                        type = VoteType.GameOver,
                        starter = playerData,
                    )
                    if (Vars.state.rules.pvp) {
                        voteData.team = playerData.player.team()
                    }
                    if (alone) voteData.confirmedBy = playerData.uuid
                    val next = timeSource.markNow().plus(VoteStartTuning.COOLDOWN_MINUTES.minutes)
                    // Refused below while another vote runs, and then it costs the team nothing.
                    if (!surrender) nextVoteAvailable = next else if (!isVoting) teamSurrenderCooldown[team] = next
                    start(voteData)
                }
            }

            // vote skip <count>
            "skip" -> {
                if (!Permission.check(playerData, "vote.skip")) return
                if (arg.size == 1) {
                    playerData.send("command.vote.skip.wrong")
                } else if (arg[1].toIntOrNull() != null) {
                    val count = arg[1].toInt()
                    if (count <= 0) {
                        playerData.send("command.vote.skip.tooLow")
                    } else if (count > conf.command.skip.limit) {
                        playerData.send("command.vote.skip.tooMany")
                    } else {
                        if (nextVoteAvailable.hasPassedNow()) {
                            val voteData = VoteData(
                                type = VoteType.Skip,
                                wave = count,
                                starter = playerData
                            )
                            nextVoteAvailable = timeSource.markNow().plus(VoteStartTuning.COOLDOWN_MINUTES.minutes)
                            start(voteData)
                        } else {
                            playerData.send(coolTime)
                        }
                    }
                }
            }

            // vote back <reason>
            "back" -> {
                if (!Permission.check(playerData, "vote.back")) return
                val rollbackFiles = Vars.saveDirectory.findAll { f -> f.name().startsWith("rollback_") && f.name().endsWith(".msav") }
                if (rollbackFiles.isEmpty) {
                    playerData.err("command.vote.back.no.file")
                    return
                }
                if (arg.size == 1) {
                    playerData.send(noReason)
                    return
                }
                // gg/skip/random/draw all obey this cooldown; back did not.
                if (!nextVoteAvailable.hasPassedNow()) {
                    playerData.err(coolTime)
                    return
                }
                val voteData = VoteData(
                    type = VoteType.Back,
                    reason = arg.drop(1).joinToString(" "),
                    starter = playerData
                )
                nextVoteAvailable = timeSource.markNow().plus(VoteStartTuning.COOLDOWN_MINUTES.minutes)
                start(voteData)
            }

            // vote random
            "random" -> {
                if (!Permission.check(playerData, "vote.random")) return
                if (nextVoteAvailable.hasPassedNow() || Permission.check(playerData, "vote.random.bypass")) {
                    val voteData = VoteData(
                        type = VoteType.Random,
                        starter = playerData
                    )
                    nextVoteAvailable = timeSource.markNow().plus(VoteStartTuning.RANDOM_COOLDOWN_MINUTES.minutes)
                    start(voteData)
                } else {
                    playerData.err(coolTime)
                }
            }

            // vote draw
            "draw" -> {
                if (!Permission.check(playerData, "vote.draw")) return
                if (nextVoteAvailable.hasPassedNow()) {
                    val voteData = VoteData(
                        type = VoteType.Draw,
                        starter = playerData
                    )
                    nextVoteAvailable = timeSource.markNow().plus(VoteStartTuning.COOLDOWN_MINUTES.minutes)
                    start(voteData)
                } else {
                    playerData.err(coolTime)
                }
            }

            else -> {
                playerData.send("command.help.vote")
            }
        }
    }

    @ClientCommand("votekick", "[player]", "Start kick voting")
    fun votekick(playerData: PlayerData, arg: Array<out String>) {
        if (arg.isEmpty()) {
            pickPlayerFor(playerData, "votekick", filter = { !Vars.state.rules.pvp || it.player.team() == playerData.player.team() })
            return
        }
        val target = PlayerLookup.onlineData(arg[0], playerData) ?: return
        if (Permission.check(target, "kick.admin")) {
            playerData.err("command.vote.kick.target.admin")
        } else {
            vote(playerData, arrayOf("kick", "#${target.entityId}", "Kick"))
        }
    }

    @ClientCommand("nextmap", "[map]", "Set the next map to move to after game over")
    fun nextMap(playerData: PlayerData, arg: Array<out String>) {
        if (!Permission.check(playerData, "nextmap")) return

        if (arg.isEmpty()) {
            if (mapVotes.isEmpty()) {
                playerData.send("command.nextmap.vote.none")
            } else {
                val bundle = playerData.bundle
                val playerVote = mapVotes[playerData.uuid]
                val yours = if (playerVote != null) bundle["command.nextmap.vote.your", playerVote.plainName()] else bundle["command.nextmap.vote.none.yours"]
                PagedMenu(
                    playerData, bundle["command.nextmap.vote.current"], nextMapTally(), CommandsTuning.LIST_PAGE_SIZE,
                    closeLabel = bundle["command.menu.close"],
                    header = { _, _ -> yours },
                    label = { (map, count) -> bundle["command.nextmap.vote.count", map.plainName(), count] }
                ) { p, (map, _) ->
                    // By ID, as /maps shows it: a name with a space would be two arguments.
                    val id = mapsById().indexOfFirst { it.file == map.file }
                    if (id >= 0) runAsPlayer(p, "nextmap $id")
                }
            }
            return
        }

        val target = findMap(arg[0])
        if (target != null) {
            val playerUuid = playerData.uuid
            // mapVotes only empties between rounds (the game-over handler clears it), so seeing it
            // empty right before this vote lands means a fresh round is starting and any earlier
            // admin override no longer applies to it.
            if (mapVotes.isEmpty()) {
                nextMapAdminOverride = null
            }

            // Check if player already voted for this map
            if (mapVotes[playerUuid] == target) {
                // Cancel the vote
                mapVotes.remove(playerUuid)
                playerData.send("command.nextmap.vote.canceled", target.plainName())
                if (nextMapAdminOverride == target) {
                    nextMapAdminOverride = null
                }
            } else {
                // Record the vote
                val previousVote = mapVotes.put(playerUuid, target)

                if (previousVote != null) {
                    playerData.send("command.nextmap.vote.changed", previousVote.plainName(), target.plainName())
                } else {
                    playerData.send("command.nextmap.vote.cast", target.plainName())
                }

                // If admin, they can still override the next map. That choice is remembered so the
                // tally below - which runs after every vote from here on, including someone else's -
                // re-affirms it instead of silently recomputing over it.
                if (Permission.check(playerData, "nextmap.admin")) {
                    nextMapAdminOverride = target
                    Vars.maps.setNextMapOverride(target)
                    playerData.send("command.nextmap.set", target.plainName())
                    return
                }
            }

            if (mapVotes.isNotEmpty()) {
                val winner = nextMapAdminOverride ?: nextMapWinner()
                if (winner != null) {
                    Vars.maps.setNextMapOverride(winner)
                }
            }
        } else {
            playerData.err("command.nextmap.not.found")
        }
    }

    @ClientCommand("fuck", "[command]", "Corrects and executes a command with typos")
    fun fuck(playerData: PlayerData, arg: Array<out String>) {
        if (arg.isEmpty()) {
            playerData.err("command.fuck.no.command")
            return
        }

        val inputCommand = arg.joinToString(" ")

        val commandParts = inputCommand.split(" ", limit = 2)
        val commandName = commandParts[0]

        val availableCommands = Vars.netServer.clientCommands.commandList.map { it.text }

        val closestCommand = availableCommands.minByOrNull { levenshteinDistance(commandName, it) }
        if (closestCommand != null) {
            val args = if (commandParts.size > 1) " ${commandParts[1]}" else ""
            val fullCommand = "/$closestCommand$args"
            Vars.netServer.clientCommands.handleMessage(fullCommand, playerData.player)
        }
    }

    @ClientCommand("ws", "[args...]", "WorldEdit selection and block manipulation")
    fun ws(playerData: PlayerData, arg: Array<out String>) {
        val uuid = playerData.uuid

        // Parse arguments - always split by whitespace for all args
        val allArgs = arg.joinToString(" ").trim()
        val parsedArgs = if (allArgs.isEmpty()) {
            emptyList()
        } else {
            allArgs.split("\\s+".toRegex()).filter { it.isNotEmpty() }
        }

        // If no args, toggle selection mode
        if (parsedArgs.isEmpty()) {
            val selection = worldEditSelection[uuid] ?: WorldEditSelection()
            if (selection.selecting) {
                // Cancel selection
                selection.selecting = false
                selection.selectionComplete = false
                selection.startX = -1
                selection.startY = -1
                selection.endX = -1
                selection.endY = -1
                worldEditSelection[uuid] = selection
                playerData.send("command.ws.cancel")
            } else {
                // Start selection mode
                selection.selecting = true
                selection.selectionComplete = false
                selection.startX = -1
                selection.startY = -1
                selection.endX = -1
                selection.endY = -1
                worldEditSelection[uuid] = selection
                playerData.send("command.ws.selecting")
            }
            return
        }

        // Get selection for operations
        val selection = worldEditSelection[uuid]

        when (parsedArgs[0]) {
            "f" -> {
                // Fill: /ws f <block>
                if (parsedArgs.size < 2) {
                    playerData.err("command.ws.invalid.fill")
                    return
                }
                if (selection == null || !selection.selectionComplete) {
                    playerData.err("command.ws.no.selection")
                    return
                }
                if (getRegionSize(selection) > conf.command.worldEdit.maxRegionSize) {
                    playerData.err("command.ws.region.too.large", getRegionSize(selection), conf.command.worldEdit.maxRegionSize)
                    return
                }
                val blockName = parsedArgs[1]
                val block = findBlockByName(blockName)
                if (block == null) {
                    playerData.err("command.ws.block.not.found", blockName)
                    return
                }
                fillRegion(playerData, selection, block)
                playerData.send("command.ws.fill.success", blockName, getRegionSize(selection))
            }
            "r" -> {
                // Replace: /ws r <fromBlock> <toBlock>
                if (parsedArgs.size < 3) {
                    playerData.err("command.ws.invalid.replace")
                    return
                }
                if (selection == null || !selection.selectionComplete) {
                    playerData.err("command.ws.no.selection")
                    return
                }
                if (getRegionSize(selection) > conf.command.worldEdit.maxRegionSize) {
                    playerData.err("command.ws.region.too.large", getRegionSize(selection), conf.command.worldEdit.maxRegionSize)
                    return
                }
                val fromName = parsedArgs[1]
                val toName = parsedArgs[2]
                val fromBlock = findBlockByName(fromName)
                val toBlock = findBlockByName(toName)
                if (fromBlock == null) {
                    playerData.err("command.ws.block.not.found", fromName)
                    return
                }
                if (toBlock == null) {
                    playerData.err("command.ws.block.not.found", toName)
                    return
                }
                replaceRegion(playerData, selection, fromBlock, toBlock)
                playerData.send("command.ws.replace.success", fromName, toName)
            }
            "d" -> {
                // Delete: /ws d
                if (selection == null || !selection.selectionComplete) {
                    playerData.err("command.ws.no.selection")
                    return
                }
                if (getRegionSize(selection) > conf.command.worldEdit.maxRegionSize) {
                    playerData.err("command.ws.region.too.large", getRegionSize(selection), conf.command.worldEdit.maxRegionSize)
                    return
                }
                deleteRegion(playerData, selection)
                playerData.send("command.ws.delete.success", getRegionSize(selection))
            }
            else -> {
                playerData.err("command.ws.invalid")
            }
        }

        // Reset selected zone
        worldEditSelection.remove(uuid)
    }

    private fun getRegionSize(selection: WorldEditSelection): Int {
        val minX = minOf(selection.startX, selection.endX)
        val maxX = maxOf(selection.startX, selection.endX)
        val minY = minOf(selection.startY, selection.endY)
        val maxY = maxOf(selection.startY, selection.endY)
        return (maxX - minX + 1) * (maxY - minY + 1)
    }

    private fun findBlockByName(name: String): mindustry.world.Block? {
        // Try content blocks by name first (e.g., "copper-wall")
        Vars.content.blocks().find { it.name == name }?.let { return it }
        // Try Blocks class field directly (e.g., "copperWall")
        val blockClass = Blocks::class.java
        for (f in blockClass.fields) {
            if (f.name.equals(name, ignoreCase = true)) {
                try { return f.get(null) as? mindustry.world.Block } catch (_: Exception) {}
            }
        }
        // Try hyphenated form (e.g., "copper-wall" -> "copperWall")
        val parts = name.split('-', '_')
        val camelCase = parts.joinToString("") { if (it == parts[0]) it.lowercase() else it.replaceFirstChar { c -> c.uppercaseChar() } }
        for (f in blockClass.fields) {
            if (f.name.equals(camelCase, ignoreCase = true)) {
                try { return f.get(null) as? mindustry.world.Block } catch (_: Exception) {}
            }
        }
        // Fallback: case-insensitive content blocks
        return Vars.content.blocks().find { it.name.equals(name, ignoreCase = true) }
    }

    private fun fillRegion(playerData: PlayerData, selection: WorldEditSelection, block: mindustry.world.Block) {
        val minX = minOf(selection.startX, selection.endX)
        val maxX = maxOf(selection.startX, selection.endX)
        val minY = minOf(selection.startY, selection.endY)
        val maxY = maxOf(selection.startY, selection.endY)

        for (x in minX..maxX) {
            for (y in minY..maxY) {
                Call.setTile(Vars.world.tile(x, y), block, playerData.player.team(), 0)
            }
        }
    }

    private fun replaceRegion(playerData: PlayerData, selection: WorldEditSelection, fromBlock: mindustry.world.Block, toBlock: mindustry.world.Block) {
        val minX = minOf(selection.startX, selection.endX)
        val maxX = maxOf(selection.startX, selection.endX)
        val minY = minOf(selection.startY, selection.endY)
        val maxY = maxOf(selection.startY, selection.endY)

        val fromId = fromBlock.id
        for (x in minX..maxX) {
            for (y in minY..maxY) {
                val tile = Vars.world.tile(x, y)
                if (tile.block().id == fromId) {
                    Call.setTile(tile, toBlock, playerData.player.team(), 0)
                }
            }
        }
    }

    private fun deleteRegion(playerData: PlayerData, selection: WorldEditSelection) {
        val minX = minOf(selection.startX, selection.endX)
        val maxX = maxOf(selection.startX, selection.endX)
        val minY = minOf(selection.startY, selection.endY)
        val maxY = maxOf(selection.startY, selection.endY)
        for (x in minX..maxX) {
            for (y in minY..maxY) {
                Call.setTile(Vars.world.tile(x, y), Blocks.air, playerData.player.team(), 0)
            }
        }
    }

    @OptIn(ExperimentalTime::class)
    @ServerCommand("gen", description = "Generate wiki docs")
    fun genDocs() {
        if (System.getenv("DEBUG_KEY") != null) {
            class StringUtils {
                // Source from https://howtodoinjava.com/java/string/escape-html-encode-string/
                private val htmlEncodeChars = HashMap<Char, String>()
                fun encodeHtml(source: String?): String? {
                    return encode(source)
                }

                private fun encode(source: String?): String? {
                    if (null == source) return null
                    var encode: StringBuilder? = null
                    val encodeArray = source.toCharArray()
                    var match = -1
                    var difference: Int
                    for (i in encodeArray.indices) {
                        val charEncode = encodeArray[i]
                        if (htmlEncodeChars.containsKey(charEncode)) {
                            if (null == encode) encode = StringBuilder(source.length)
                            difference = i - (match + 1)
                            if (difference > 0) encode.appendRange(encodeArray, match + 1, match + 1 + difference)
                            encode.append(htmlEncodeChars[charEncode])
                            match = i
                        }
                    }
                    return if (null == encode) {
                        source
                    } else {
                        difference = encodeArray.size - (match + 1)
                        if (difference > 0) encode.appendRange(encodeArray, match + 1, match + 1 + difference)
                        encode.toString()
                    }
                }

                init {
                    htmlEncodeChars['\u0026'] = "&amp;"
                    htmlEncodeChars['\u003C'] = "&lt;"
                    htmlEncodeChars['\u003E'] = "&gt;"
                    htmlEncodeChars['\u0022'] = "&quot;"
                    htmlEncodeChars['\u00A0'] = "&nbsp;"
                }
            }


            val server = "## Server commands\n| Command | Parameter | Description |\n|:---|:---|:--- |\n"
            val client = "## Client commands\n| Command | Parameter | Description |\n|:---|:---|:--- |\n"
            val time = "README.md Generated time: ${
                Clock.System.now().toLocalDateTime(systemTimezone)
                    .format(LocalDateTime.Formats.ISO)
            }"

            val result = StringBuilder()

            for (functions in this::class.declaredFunctions) {
                val annotation = functions.findAnnotation<ClientCommand>()
                if (annotation != null) {
                    val temp =
                        "| ${annotation.name} | ${StringUtils().encodeHtml(annotation.parameter)} | ${annotation.description} |\n"
                    result.append(temp)
                }
            }

            val tmp = "$client$result\n\n"

            result.clear()
            for (functions in this::class.declaredFunctions) {
                val annotation = functions.findAnnotation<ServerCommand>()
                if (annotation != null) {
                    val temp =
                        "| ${annotation.name} | ${StringUtils().encodeHtml(annotation.parameter)} | ${annotation.description} |\n"
                    result.append(temp)
                }
            }

            println("$tmp$server$result\n\n\n$time")
        }
    }

    @ServerCommand("reload", description = "Reload essential plugin configs.")
    fun reload() {
        scope.launch {
            try {
                Permission.load()
            } catch (e: Exception) {
                Log.err("Failed to reload the permission configuration.", e)
                return@launch
            }
            Core.app.post {
                try {
                    Log.info(Bundle()["config.permission.updated"])
                    Main.conf = Main.reloadConf()
                    val modules = ModuleRuntime.reloadEnabledConfigurations()
                    // feature.vote.enabled, enableVotekick and bannedCommands are read once at boot, so
                    // reloading conf alone leaves the handler holding what it was given then. Idempotent:
                    // CommandHandler.register replaces by name and removeCommand is a no-op on an absent
                    // name, so this lands on the same end state whatever the handler started from.
                    Main.syncClientCommands(Vars.netServer.clientCommands)
                    if (modules) Log.info(Bundle()["config.reloaded"])
                } catch (e: Exception) {
                    Log.err("Failed to reload the plugin configuration, keeping the previous one.", e)
                }
            }
        }
    }

    @ServerCommand("reloadplayer", "<uuid/name>", "Reload the player data of an online player.")
    fun reloadPlayer(arg: Array<out String>) {
        val target = PlayerLookup.online(arg[0]) ?: return

        scope.launch {
            cancelPlayerDataRetry(target.uuid())
            val result = loadJoinedPlayerData(target, target.name())
            val data = result.data
            if (data == null) {
                Log.err("Player data for ${target.plainName()} (${target.uuid()}) could not be loaded.")
                return@launch
            }

            val current = findPlayerData(target.uuid())
            if (current != null && current.temporary) {
                swapTemporaryPlayerData(data, current)
            } else {
                data.player = target
                firePlayerDataLoad(data)
            }
            Log.info("Player data for ${target.plainName()} (${target.uuid()}) has been reloaded.")
        }
    }

    @ServerCommand("debug", "[parameter...]", "Debug any commands")
    fun debug(arg: Array<out String>) {
        if (arg.isNotEmpty()) {
            if (arg[0] == "discord") {
                scope.launch {
                    for (a in players) {
                        a.discordID = "1"
                        a.update()
                    }
                }
            }
        }
        println(pluginData.toString())
        for (a in players) {
            println(a.toString())
        }
    }

    @ServerCommand("mergeplayer", "<from_uuid> <to_uuid>", "Merge two player accounts (from -> to).")
    fun mergePlayer(arg: Array<out String>) {
        if (arg.size < 2) {
            Log.warn("Usage: mergeplayer <from_uuid> <to_uuid>")
            return
        }
        val from = arg[0]
        val to = arg[1]
        scope.launch {
            try {
                val result = mergePlayerAccounts(from, to)
                Log.info(result)
            } catch (e: Exception) {
                Log.err("Merge failed: ${e.message}")
                e.printStackTrace()
            }
        }
    }

    @ServerCommand("delete", "<uuid/name/id>", "Delete player data and achievements from database")
    fun delete(arg: Array<out String>) {
        val bundle = Bundle()
        if (arg.isEmpty()) {
            Log.warn(bundle["command.delete.usage"])
            return
        }
        val target = arg[0]
        val idVal = target.toUIntOrNull()

        scope.launch {
            try {
                val matches = suspendTransaction {
                    PlayerTable.selectAll().where {
                        val nameCond = PlayerTable.name.lowerCase() eq target.lowercase()
                        if (idVal != null) {
                            (PlayerTable.id eq idVal) or (PlayerTable.uuid eq target) or nameCond
                        } else {
                            (PlayerTable.uuid eq target) or nameCond
                        }
                    }.mapToPlayerDataList()
                }

                if (matches.isEmpty()) {
                    Log.warn(bundle["command.delete.not.found", target])
                    return@launch
                }

                if (matches.size > 1) {
                    Log.info(bundle["command.delete.multiple"])
                    matches.forEach { player ->
                        Log.info(bundle["command.delete.multiple.format", player.id, player.name, player.uuid, player.exp, player.level, player.discordID ?: "null"])
                    }
                    return@launch
                }

                val playerToDelete = matches.first()
                suspendTransaction {
                    AchievementTable.deleteWhere { AchievementTable.playerId eq playerToDelete.id }
                    PlayerTable.deleteWhere { PlayerTable.id eq playerToDelete.id }
                }
                Log.info(bundle["command.delete.success", playerToDelete.name, playerToDelete.id, playerToDelete.uuid])
            } catch (e: Exception) {
                Log.err(bundle["command.delete.failed", e.message ?: "Unknown error"])
                e.printStackTrace()
            }
        }
    }

    /**
     * Yes / Cancel in front of a destructive client command's effect: [key] says what will happen, and
     * [onYes] runs once, only if the sender still holds [node]. [onYes] re-checks its own target.
     */
    private fun confirmed(playerData: PlayerData, node: String, key: String, vararg args: Any, onYes: () -> kotlin.Unit) {
        // Gone while an async lookup ran: nobody to ask.
        if (playerData.player.con() == null) return
        val bundle = playerData.bundle
        Confirm.ask(playerData, bundle["command.menu.confirm.title"], bundle.get(key, *args)) {
            if (Permission.check(playerData, node)) onYes() else playerData.err("command.permission.false")
        }
    }

    private fun selectTeam(arg: String): Team {
        return when {
            // A double space leaves an empty argument.
            arg.isEmpty() -> Vars.state.rules.defaultTeam
            "derelict".first() == arg.first() -> Team.derelict
            "sharded".first() == arg.first() -> Team.sharded
            "crux".first() == arg.first() -> Team.crux
            "green".first() == arg.first() -> Team.green
            "malis".first() == arg.first() -> Team.malis
            "blue".first() == arg.first() -> Team.blue
            "derelict".contains(arg[0], true) -> Team.derelict
            "sharded".contains(arg[0], true) -> Team.sharded
            "crux".contains(arg[0], true) -> Team.crux
            "green".contains(arg[0], true) -> Team.green
            "malis".contains(arg[0], true) -> Team.malis
            "blue".contains(arg[0], true) -> Team.blue
            else -> Vars.state.rules.defaultTeam
        }
    }

    object Exp {
        private fun calcXpForLevel(level: Int): Double {
            return ExpTuning.BASE_XP + ExpTuning.BASE_XP * level.toDouble().pow(ExpTuning.EXPONENT)
        }

        /**
         * Total XP needed to reach each level, summed once.
         *
         * [Exp.get] runs once a second for every online player, and both functions below used to
         * replay the whole `pow()` series from level zero on every call - so a level 500 player cost
         * a few hundred `Math.pow` calls a second, for ever, and [calculateLevel] squared that.
         */
        private val cumulativeXp = DoubleArray(ExpTuning.TABLE_LEVELS + 1).also { table ->
            var sum = 0.0
            for (i in 0..ExpTuning.TABLE_LEVELS) {
                sum += calcXpForLevel(i)
                table[i] = sum
            }
        }

        fun calculateFullTargetXp(level: Int): Double {
            // The summation this replaces walked 0..level, so a negative level summed nothing.
            if (level < 0) return 0.0
            if (level <= ExpTuning.TABLE_LEVELS) return cumulativeXp[level]
            var requiredXP = cumulativeXp[ExpTuning.TABLE_LEVELS]
            for (i in ExpTuning.TABLE_LEVELS + 1..level) requiredXP += calcXpForLevel(i)
            return requiredXP
        }

        fun calculateLevel(xp: Int): Int {
            // From one, as the do/while this replaces did: a player below the first threshold is
            // level 1, not level 0.
            var level = 1
            while (calculateFullTargetXp(level) < xp) level++
            return level
        }

        operator fun get(target: PlayerData): String {
            val currentlevel = target.level
            val max = calculateFullTargetXp(currentlevel).toInt()
            val xp = target.exp
            val levelXp = max - xp
            val level = calculateLevel(xp)
            target.level = level
            return "$xp (${floor(levelXp.toDouble()).toInt()}) / ${floor(max.toDouble()).toInt()}"
        }
    }

    data class WorldEditSelection(
        var startX: Int = -1,
        var startY: Int = -1,
        var endX: Int = -1,
        var endY: Int = -1,
        var selecting: Boolean = false,
        var selectionComplete: Boolean = false
    )
}
