package essential.core.service.vote

import arc.Core
import arc.Events
import arc.files.Fi
import arc.func.Cons
import arc.graphics.Color
import arc.util.Log
import arc.util.Timer
import essential.common.*
import essential.common.database.data.PlayerData
import essential.common.event.CustomEvents
import essential.common.permission.Permission
import essential.common.util.findPlayerData
import essential.core.BlockIpHook
import essential.core.Electorate
import essential.core.endMap
import essential.core.ModuleRuntime
import essential.core.VoteData
import essential.core.VoteType
import essential.core.ui.Confirm
import mindustry.Vars
import mindustry.content.Blocks
import mindustry.content.Fx
import mindustry.content.UnitTypes
import mindustry.content.Weathers
import mindustry.game.EventType.GameOverEvent
import mindustry.game.EventType.WorldLoadEvent
import mindustry.game.Team
import mindustry.gen.Call
import mindustry.gen.Groups
import mindustry.gen.Player
import mindustry.io.SaveIO
import mindustry.net.Administration
import mindustry.net.Packets
import mindustry.net.WorldReloader
import mindustry.ui.Menus
import kotlin.math.ceil
import kotlin.math.sqrt
import kotlin.time.Duration.Companion.minutes


private val yesWords = setOf("y", "yes", "так", "+")
private val noWords = setOf("n", "no", "ні", "-")

private fun isYes(message: String) = message.trim().lowercase() in yesWords
private fun isNo(message: String) = message.trim().lowercase() in noWords

/** The vote that is running, for the Yes / No buttons: the engine never unregisters a menu listener, so one lazy listener routes to it. */
@Volatile
private var currentVote: VoteSystem? = null

private val voteMenuId: Int by lazy {
    Menus.registerMenu { player, option -> currentVote?.press(player, option) }
}

/**
 * The save a passed `vote back` restores: the newest `rollback_*.msav` on disk.
 *
 * Only the plugin's own backups are eligible. They are written by the map backup task, capped by
 * `command.rollback.limit` and deleted on every world load, so the newest one always belongs to the map
 * being played. The engine's `auto_*` autosaves survive a map change, the first one on a new map is not
 * written for `autosaveSpacing` seconds, and `SaveIO.load` performs no map check - so for that window
 * the newest autosave on disk is the previous map, and restoring it would swap the server onto it.
 *
 * The timestamps are compared as longs. Arc's `Seq.min` and `Seq.max` read them through a float, which
 * at the current epoch cannot separate two saves written within about two minutes of each other.
 */
internal fun findVoteBackSave(): Fi? =
    Vars.saveDirectory
        .findAll { f: Fi -> f.name().startsWith("rollback_") && f.name().endsWith(".msav") }
        .maxByOrNull { it.lastModified() }

/**
 * The repeating decay the `vote random` fire outcome leaves behind. It stops when the world is
 * replaced, and when the countdown runs out.
 *
 * The returned task is the one that was scheduled, so cancelling it stops the decay. Written as a
 * `java.util.TimerTask` this still compiled - that class is a [Runnable], so `Timer.schedule` bound its
 * `Runnable` overload, wrapped the object in an arc task of its own and returned that instead - but the
 * wrapper was discarded and the object's own `cancel()` then cancelled a `java.util.Timer` scheduling
 * that had never happened. Nothing could stop the decay, on this map or any map loaded after it.
 */
internal fun scheduleFireDecay(ticks: Int = VoteTuning.FIRE_DECAY_TICKS, onSupply: () -> Unit): Timer.Task {
    val task = object : Timer.Task() {
        var tick = ticks
        val listener: Cons<WorldLoadEvent>

        init {
            listener = Cons<WorldLoadEvent> {
                this.cancel()
            }

            Events.on(WorldLoadEvent::class.java, listener)
        }

        override fun cancel() {
            Events.remove(WorldLoadEvent::class.java, listener)
            super.cancel()
        }

        override fun run() {
            tick--
            Groups.unit.each {
                it.health(it.health() / 10)
            }
            Groups.build.each {
                it.health(it.health() / 30)
            }
            if (tick == ticks / 2) {
                onSupply()
            }
            if (tick <= 0) {
                cancel()
            }
        }
    }

    Timer.schedule(task, 0f, VoteTuning.FIRE_DECAY_INTERVAL_SECONDS)
    return task
}

/**
 * The delayed roll the `vote random` outcome runs three seconds after the vote passes: [outcome] once,
 * and not at all if the world is replaced first.
 *
 * The returned task is the one that was scheduled. `Time.runTask` cannot be used here even though it
 * takes the delay in ticks: it binds `Timer.schedule(Runnable, float)`, which wraps its argument in an
 * arc task of its own, so a [Timer.Task] handed to it is never itself scheduled and its own `cancel()`
 * reaches nothing - the same trap as the fire decay above.
 *
 * [stopped] is not redundant with `cancel()`. Arc drops a one shot task from the timer's list before it
 * posts it to the app thread, so a world load landing in that gap has nothing left to unschedule and the
 * body would run on the new map anyway.
 */
internal fun scheduleRandomOutcome(delaySeconds: Float = VoteTuning.RANDOM_OUTCOME_DELAY_SECONDS, outcome: () -> Unit): Timer.Task {
    val task = object : Timer.Task() {
        var stopped = false
        val listener: Cons<WorldLoadEvent>

        init {
            listener = Cons<WorldLoadEvent> {
                this.cancel()
            }

            Events.on(WorldLoadEvent::class.java, listener)
        }

        override fun cancel() {
            stopped = true
            Events.remove(WorldLoadEvent::class.java, listener)
            super.cancel()
        }

        override fun run() {
            if (stopped) return
            cancel()
            outcome()
        }
    }

    Timer.schedule(task, delaySeconds)
    return task
}

/**
 * Replaces the world with the backup in [save] and deletes it. One that does not load leaves a half-read world behind,
 * so the map being played starts over instead; false says that.
 */
private fun restore(save: Fi): Boolean {
    val mode = Vars.state.rules.mode()
    val map = Vars.state.map
    // One reloader for both tries: begin() takes the players out of the world, and only its end() puts them back
    val reloader = WorldReloader()
    reloader.begin()
    val restored = try {
        SaveIO.load(save)
        true
    } catch (e: Exception) {
        Log.err("Could not load the backup ${save.name()}, restarting the map", e)
        Vars.world.loadMap(map, map.applyRules(mode))
        false
    }
    Vars.state.rules = Vars.state.map.applyRules(mode)
    Vars.logic.play()
    reloader.end()
    save.delete()
    return restored
}

class VoteSystem(val voteData: VoteData) : Timer.Task() {
    private var count = VoteTuning.COUNTDOWN_SECONDS
    private var voted = ArrayList<String>()
    private var isAdminVote = false
    private var isCanceled = false
    private var isPvP = Vars.state.rules.pvp

    /** A PvP team giving up: it decides for itself, whatever its size and whatever trust its players have. */
    private val surrender = isPvP && voteData.type == VoteType.GameOver

    /** Uuids already asked whether to give up alone. */
    private val asked = HashSet<String>()

    /** Uuids of those holding the vote's menu. */
    private val shown = HashSet<String>()

    /**
     * Who may vote: [Electorate]'s rule, among the players on the server (on a PvP map, on the vote's team) when
     * the vote started. Without the members fixed, a raid could start a kick and then join bots to answer it,
     * each new connection one more yes, and nothing about a vote that is already running would stop them.
     */
    private val electorate =
        if (surrender) Electorate.forSurrender(voteData.team) else Electorate.forVote(voteData.team, fixMembers = true)

    /** Uuids of the team as the vote started, for [missing]. */
    private val atStart = players.filter { it.player.team() == voteData.team }.mapTo(HashSet()) { it.uuid }

    /** Uuids that were offered the vote's menu, answered or not. */
    private val offered = HashSet<String>()

    /** Cancelled. The timer may still run a tick it had posted before. */
    private var over = false

    private var chatFilter: Administration.ChatFilter
    private var gameoverEvent: Cons<GameOverEvent>
    private var worldLoadEvent: Cons<WorldLoadEvent>

    init {
        fun sendMessage(playerData: PlayerData?) {
            if (playerData != null) {
                playerData.send("command.vote.starter", voteData.starter.player.plainName())
                playerData.player.sendMessage(startText(playerData))
                playerData.send("command.vote.how")
            }
        }

        // Its team reads that it is dropped before the kick is announced.
        if (voteData.type == VoteType.Kick) currentVote?.takeIf { it.surrender && !it.over }?.replacedBy(voteData)

        voted.add(voteData.starter.player.uuid())

        // A lone player's confirmed surrender passes at the first tick: there is nobody to announce it to.
        val decided = surrender && voteData.confirmedBy != null
        if (!decided) players.forEach {
            if (isPvP) {
                if (voteData.team == it.player.team()) {
                    sendMessage(findPlayerData(it.uuid))
                }
            } else {
                sendMessage(findPlayerData(it.uuid))
            }
        }

        // The menu goes to exactly the announcement's set (the starter's team on a PvP map), minus a kick's target; whether
        // an answer counts is cast()'s call, so an afk-flagged player who can type "y" has the buttons too.
        // A vote reset and started again within a second leaves the old one to cancel later: its menus go now, not then.
        currentVote?.hideMenus()
        currentVote = this
        isSurrenderVoting = surrender
        if (!decided) players.filter { it.uuid != voteData.targetUUID && (!isPvP || it.player.team() == voteData.team) }
            .forEach { offerMenu(it) }

        chatFilter = Administration.ChatFilter { player, message ->
            val data = findPlayerData(player.uuid())
            if (!message.startsWith("/") && isVoting && data != null && (isYes(message) || isNo(message))) {
                cast(data, isYes(message))
                null
            } else {
                message
            }
        }

        gameoverEvent = Cons<GameOverEvent> {
            this.cancel()
        }

        worldLoadEvent = Cons<WorldLoadEvent> {
            this.cancel()
        }

        Vars.netServer.admins.addChatFilter(chatFilter)
        Events.on(GameOverEvent::class.java, gameoverEvent)
        Events.on(WorldLoadEvent::class.java, worldLoadEvent)
    }

    private fun offerMenu(data: PlayerData) {
        offered.add(data.uuid)
        shown.add(data.uuid)
        val bundle = data.bundle
        Call.followUpMenu(
            data.player.con(), voteMenuId, bundle["command.vote.menu.title"], startText(data),
            arrayOf(arrayOf(bundle["command.menu.yes"], bundle["command.menu.no"]))
        )
    }

    private fun startText(playerData: PlayerData): String {
        val bundle = playerData.bundle
        return when (voteData.type) {
            VoteType.Kick -> bundle["command.vote.kick.start", voteData.target!!.plainName(), voteData.reason!!]
            VoteType.Map -> bundle["command.vote.map.start", voteData.map!!.name(), voteData.reason!!]
            VoteType.GameOver -> {
                if (!isPvP) {
                    bundle["command.vote.gg.start"]
                } else {
                    bundle["command.vote.gg.pvp.team"]
                }
            }
            VoteType.Skip -> bundle["command.vote.skip.start", voteData.wave!!]
            VoteType.Back -> bundle["command.vote.back.start", voteData.reason!!]
            VoteType.Random -> bundle["command.vote.random.start"]
            VoteType.Draw -> bundle["command.vote.draw.start"]
        }
    }

    /** One answer, [yes] or no, from [data]: the single path of the chat words and the menu buttons. */
    private fun cast(data: PlayerData, yes: Boolean) {
        hideMenu(data.uuid)
        val isAdmin = Permission.check(data, "vote.pass")
        // Every vote word is input, whichever branch below takes it - a re-affirming "y" from a voter
        // back at the keyboard too. The chat filter swallows the word, so the chat formatter never marks it:
        // castBy is the one place that does, and its answer is the cast's eligibility.
        val mayVote = electorate.castBy(data)
        // The starter is pre-seeded into `voted` at construction (so their own vote
        // counts without them having to speak), which also means the ordinary yes-branch
        // below - guarded on `!voted.contains` - can never see them. A starter holding
        // vote.pass needs its own branch to reach the instant pass at all.
        if (yes && voteData.starter == data && isAdmin && !isAdminVote) {
            isAdminVote = true
            data.send("command.vote.voted")
        } else if (yes && !voted.contains(data.uuid)) {
            if (mayVote) {
                voted.add(data.uuid)
                data.send("command.vote.voted")
            } else {
                data.err("command.vote.ineligible")
            }
        } else if (!yes && isAdmin && mayVote) { // a cancel from a team the vote does not count (PvP) is not a cancel
            isCanceled = true
        }
    }

    /** A Yes (0) or No (1) button. A press from someone the vote does not count, or after it ended, is dropped: a client can send any menu id. */
    internal fun press(player: Player, option: Int) {
        if (!isVoting || option !in 0..1 || currentVote !== this) return
        val data = findPlayerData(player.uuid()) ?: return
        if (data.uuid !in shown) return
        cast(data, option == 0)
    }

    private fun hideMenus() = shown.toList().forEach { hideMenu(it) }

    private fun hideMenu(uuid: String) {
        if (shown.remove(uuid)) players.byUuid(uuid)?.let { Call.hideFollowUpMenu(it.player.con(), voteMenuId) }
    }

    fun send(message: String, vararg parameter: Any) {
        players.forEach {
            if (voteData.targetUUID != it.uuid) {
                it.send(message, *parameter)
            }
        }
    }

    /**
     * The yes votes that still count: from voters who may vote right now. [check] leaves everyone else out
     * of the threshold, so a vote cast by one has to leave the tally too, or idle bots could carry a vote
     * that the active players on the server never reached.
     */
    internal fun votes() = electorate.tally(voted)

    fun check(): Int {
        // Sized from the electorate only: anyone who joined later cannot vote, so counting them would let a
        // raid block a running vote just by joining bots, and would fail ordinary votes too; the same goes
        // for afk players and those BlockIP refuses.
        val threshold = threshold(electorate.count())
        // Ruled in answers/9-2.md: a bare `1 -> 2` above would also block a case that works today.
        // Not the solo `map` vote (Commands.kt's `solo` hatch there bypasses VoteSystem entirely
        // when players.size == 1, straight to a direct Vars.world.loadMap with no threshold involved)
        // - it is a lone vote.admin holder (Commands.kt's eligibleVoters <= 3 gate is skipped for
        // that permission) starting any other vote type with nobody else on the server. Their own
        // seeded vote already passes at the table's `1 -> 1`; a bare floor of 2 would make that
        // permanently unreachable, since there is no second player who could ever supply it. The
        // floor exists to stop one person deciding for others, so where `players` (server-wide)
        // holds nobody else, it has nothing to do.
        return if (players.size == 1) threshold else maxOf(2, threshold)
    }

    private fun threshold(voters: Int): Int = when (voters) {
        1 -> 1
        in 2..4 -> 2
        in 5..6 -> 3
        7 -> 4
        in 8..9 -> 5
        in 10..11 -> 6
        12 -> 7
        else -> 8
    }

    /** Who of a surrender's team plays now, those who joined after the vote started included. */
    private fun playing(): List<PlayerData> = players.filter { electorate.mayVote(it) }

    /** Those who joined the team since the start may vote too: they get the announcement and the menu. */
    private fun inviteLateJoiners() = playing().filter { it.uuid !in offered && it.uuid !in voted }.forEach {
        it.send("command.vote.starter", voteData.starter.player.plainName())
        it.player.sendMessage(startText(it))
        it.send("command.vote.how")
        offerMenu(it)
    }

    private fun needed(voters: Int): Int = if (voters <= 3) voters else threshold(voters)

    /** A surrender that did not pass: its caller waits before calling the next one, whatever team they are in. */
    private fun failed() {
        if (!surrender) return
        playerSurrenderCooldown[voteData.starter.uuid] =
            timeSource.markNow().plus(VoteTuning.STARTER_COOLDOWN_MINUTES.minutes)
    }

    /** A kick vote takes this surrender's place. The team may call another once it ends; its caller too, unless kicked. */
    private fun replacedBy(kick: VoteData) {
        players.filter { it.player.team() == voteData.team }.forEach { it.send("command.vote.gg.replaced") }
        teamSurrenderCooldown.remove(voteData.team)
        if (kick.targetUUID == voteData.starter.uuid) failed()
        cancel()
        isVoting = true // the kick vote that takes the place is running
    }

    /**
     * Yes votes still wanted. A surrender counts everybody of the team who plays: one alone says yes to a confirm
     * menu, two or three must all agree, four or more take the usual number. Those BlockIP lets vote must reach
     * their own such number too, and so must those who were in the team when the vote started: whoever joins later
     * may say yes, but neither newcomers nor bots can give away a game the others did not agree to.
     */
    internal fun missing(): Int {
        if (!surrender) return check() - votes()
        val playing = playing()
        if (playing.size <= 1) {
            val one = playing.firstOrNull()
            return if (one != null && one.uuid == voteData.confirmedBy) 0 else 1
        }
        var missing = needed(playing.size) - votes()
        for (group in listOf(playing.filter { BlockIpHook.allows(it, false) }, playing.filter { it.uuid in atStart })) {
            if (group.isNotEmpty()) missing = maxOf(missing, needed(group.size) - group.count { it.uuid in voted })
        }
        return missing
    }

    /** Once the others of the team are gone, afk or spectating, the one left is asked as a lone player is. */
    private fun askTheOneLeft() {
        val left = playing().singleOrNull() ?: return
        if (left.uuid == voteData.confirmedBy || !asked.add(left.uuid)) return
        val bundle = left.bundle
        Confirm.ask(left, bundle["command.menu.confirm.title"], bundle["command.menu.confirm.surrender"]) {
            // Pressed later: it counts only while they are still the one of that team who plays.
            if (playing().singleOrNull()?.uuid == left.uuid) voteData.confirmedBy = left.uuid
        }
    }

    override fun cancel() {
        over = true
        isVoting = false
        if (currentVote === this) {
            isSurrenderVoting = false
            currentVote = null
            hideMenus()
        }
        Vars.netServer.admins.chatFilters.remove(chatFilter)
        Events.remove(GameOverEvent::class.java, gameoverEvent)
        Events.remove(WorldLoadEvent::class.java, worldLoadEvent)
        super.cancel()
    }

    override fun run() {
        if (over) return
        if (isVoting) {
            if (Groups.player.find { a -> a.uuid() == voteData.starter.uuid } == null) {
                send("command.vote.canceled.leave")
                failed()
                this.cancel()
            } else {
                // Once a tick: each check() asks every voter's eligibility (BlockIP's score included), and
                // the PvP reminder used to ask it again for every team member.
                if (surrender) askTheOneLeft()
                val missing = missing()
                if (surrender && missing > 0) inviteLateJoiners()
                if (count % VoteTuning.REMINDER_INTERVAL_SECONDS == 0 && missing > 0) {
                    if (isPvP) {
                        Groups.player.forEach {
                            if (it.team() == voteData.team) {
                                val data = findPlayerData(it.uuid())
                                if (data != null && voteData.targetUUID != data.uuid) {
                                    data.send("command.vote.count", count.toString(), missing)
                                }
                            }
                        }
                    } else {
                        send("command.vote.count", count.toString(), missing)
                        if (voteData.type == VoteType.Kick && Groups.player.find { a -> a.uuid() == voteData.targetUUID } == null) {
                            send("command.vote.kick.target.leave")
                        }
                    }
                }
                count--
                if (missing <= 0 || isAdminVote) {
                    send("command.vote.success")

                    val onlinePlayers = players.joinToString(", ") { it.name }

                    when (voteData.type) {
                        VoteType.Kick -> {
                            val targetUUID = voteData.targetUUID!!
                            val name = Vars.netServer.admins.getInfo(targetUUID).lastName
                            val targetPlayer = Groups.player.find { a -> a.uuid() == targetUUID }
                            if (targetPlayer == null) {
                                // The same three hours an online target is kicked for, recorded against the
                                // uuid and last address the way the engine records a kick. This used to be
                                // banPlayerID, a permanent ban that the ban listener copies to every server
                                // sharing the database - so leaving mid-vote turned a raid's kick into a
                                // fleet-wide ban.
                                Vars.netServer.admins.handleKicked(targetUUID, Vars.netServer.admins.getInfo(targetUUID).lastIP, VoteTuning.KICK_DURATION_MS)
                                send("command.vote.kick.target.kicked", name)
                                Events.fire(
                                    CustomEvents.PlayerVoteBanned(
                                        voteData.starter.name,
                                        name,
                                        voteData.reason!!,
                                        onlinePlayers
                                    )
                                )
                            } else {
                                val data = findPlayerData(targetUUID)
                                if (data != null) {
                                    data.isBanned = true
                                    if (voteData.starter.uuid == targetUUID) {
                                        voteData.starter.status["record.voting.ban"] = "1"
                                        ModuleRuntime.awardVotingBan(voteData.starter)
                                    }
                                }
                                targetPlayer.kick(Packets.KickReason.kick, VoteTuning.KICK_DURATION_MS)
                                send("command.vote.kick.target.kicked", name)
                                Events.fire(
                                    CustomEvents.PlayerVoteKicked(
                                        voteData.starter.name,
                                        name,
                                        voteData.reason!!,
                                        onlinePlayers
                                    )
                                )
                            }
                        }

                        VoteType.Map -> endMap(voteData.map)

                        VoteType.GameOver -> {
                            // A surrender's own cooldown ends with the map; this one would outlast it.
                            if (!surrender && !Permission.check(voteData.starter, "vote.pass")) {
                                voterCooldown[voteData.starter.uuid] = timeSource.markNow().plus(VoteTuning.STARTER_COOLDOWN_MINUTES.minutes)
                            }
                            if (isPvP) {
                                Vars.world.tiles.forEach {
                                    if (it.build != null && it.build.team != null && it.build.team == voteData.team) {
                                        Call.setTile(it, Blocks.air, voteData.team, 0)
                                    }
                                }
                            } else {
                                endMap()
                            }
                        }

                        VoteType.Draw -> {
                            if (!Permission.check(voteData.starter, "vote.pass")) {
                                voterCooldown[voteData.starter.uuid] = timeSource.markNow().plus(VoteTuning.STARTER_COOLDOWN_MINUTES.minutes)
                            }
                            val event = CustomEvents.VoteDrawEvent(voteData.starter)
                            Events.fire(event)
                            if (!event.handled) {
                                isSurrender = true
                                Events.fire(GameOverEvent(Team.derelict))
                            }
                        }

                        VoteType.Skip -> {
                            voterCooldown[voteData.starter.uuid] = timeSource.markNow().plus(VoteTuning.STARTER_COOLDOWN_MINUTES.minutes)
                            repeat(voteData.wave!!) {
                                Vars.spawner.spawnEnemies()
                                Vars.state.wave++
                                Vars.state.wavetime = Vars.state.rules.waveSpacing
                            }
                            send("command.vote.skip.done", voteData.wave!!.toString())
                        }

                        VoteType.Back -> {
                            isSurrender = true
                            val savePath: Fi? = findVoteBackSave()

                            if (savePath != null && savePath.exists()) {
                                send(if (restore(savePath)) "command.vote.back.done" else "command.vote.back.failed")
                            } else {
                                send("command.vote.back.no.file")
                            }
                        }

                        VoteType.Random -> {
                            voterCooldown[voteData.starter.uuid] = timeSource.markNow().plus(VoteTuning.RANDOM_STARTER_COOLDOWN_MINUTES.minutes)
                            nextVoteAvailable = timeSource.markNow().plus(VoteTuning.RANDOM_NEXT_VOTE_MINUTES.minutes)
                            send("command.vote.random.done")
                            send("command.vote.random.is")
                            scheduleRandomOutcome {
                                when (kotlin.random.Random.nextInt(7)) {
                                    0 -> {
                                        send("command.vote.random.unit")
                                        Groups.unit.each {
                                            if (it.team == voteData.starter.player.team()) it.kill()
                                        }
                                        send("command.vote.random.unit.wave")
                                        Vars.logic.runWave()
                                    }

                                    1 -> {
                                        send("command.vote.random.wave")
                                        for (a in 0..5) Vars.logic.runWave()
                                    }

                                    2 -> {
                                        send("command.vote.random.health")
                                        Groups.build.each {
                                            it.health(it.health / 2)
                                        }
                                    }

                                    3 -> {
                                        send("command.vote.random.fill.core")
                                        // The starter's team can lose its last core while the vote runs.
                                        val core = Vars.state.teams.cores(voteData.starter.player.team()).firstOpt()
                                        if (core != null) Vars.content.items().forEach {
                                            if (!it.isHidden) core.items.add(it, kotlin.random.Random.nextInt(2000))
                                        }
                                    }

                                    4 -> {
                                        send("command.vote.random.storm")
                                        Call.createWeather(
                                            Weathers.rain,
                                            10f,
                                            60 * 60f,
                                            50f,
                                            10f
                                        )
                                    }

                                    5 -> {
                                        send("command.vote.random.fire")
                                        // One broadcast per tile was 40,000 packets to every player in a
                                        // single frame on a 200x200 map; a stride keeps it near a thousand
                                        val step = ceil(sqrt(Vars.world.width() * Vars.world.height() / VoteTuning.FIRE_EFFECT_TARGET_COUNT)).toInt().coerceAtLeast(1)
                                        for (x in 0 until Vars.world.width() step step) {
                                            for (y in 0 until Vars.world.height() step step) {
                                                Call.effect(
                                                    Fx.fire,
                                                    (x * 8).toFloat(),
                                                    (y * 8).toFloat(),
                                                    0f,
                                                    Color.red
                                                )
                                            }
                                        }

                                        scheduleFireDecay {
                                            send("command.vote.random.supply")
                                            repeat(2) {
                                                UnitTypes.oct.spawn(
                                                    voteData.starter.player.team(),
                                                    voteData.starter.player.x,
                                                    voteData.starter.player.y
                                                )
                                            }
                                        }

                                    }

                                    else -> {
                                        send("command.vote.random.nothing")
                                    }
                                }
                            }
                        }
                    }

                    this.cancel()
                } else if (count == 0 || isCanceled) {
                    if (isPvP) {
                        players.forEach {
                            if (it.player.team() == voteData.team) {
                                Core.app.post { it.send("command.vote.failed") }
                            }
                        }
                    } else {
                        send("command.vote.failed")
                    }
                    failed()
                    this.cancel()
                }
            }
        } else {
            this.cancel()
        }
    }
}
