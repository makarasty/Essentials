package essential.core

import com.charleskorn.kaml.YamlComment
import kotlinx.serialization.Serializable

@Serializable
data class CoreConfig(
    @YamlComment("Plugin configuration")
    val plugin: Plugin = Plugin(),
    @YamlComment("Feature settings")
    val feature: Feature = Feature(),
    @YamlComment("Module enable/disable settings")
    val module: Module = Module(),
    @YamlComment("Command settings")
    val command: Command = Command(),
    val ban: Ban = Ban()
)

/** Plugin configuration */
@Serializable
data class Plugin(
    @YamlComment("Default language code (en: English, ko: Korean, etc.)")
    val lang: String = "en",
    @YamlComment("Unique server identifier for hub routing; configure the destination's identifier on every non-hub server")
    val serverId: String = "",
    @YamlComment("On start, check the fork's GitHub releases (makarasty/Essentials) and log when a newer version exists")
    val autoUpdate: Boolean = true,
    @YamlComment("Database configuration")
    val database: DatabaseConfig = DatabaseConfig(),
)

/** Database configuration */
@Serializable
data class DatabaseConfig(
    @YamlComment("Database connection URL (h2: embedded database, mysql: MySQL, etc.)")
    var url: String = "h2:./config/mods/Essentials/data/database",
    @YamlComment("Database username")
    val username: String = "sa",
    @YamlComment("Database password")
    val password: String = "",
)

/** Plugin feature configuration */
@Serializable
data class Feature(
    @YamlComment("AFK (Away From Keyboard) detection")
    val afk: Afk = Afk(),
    @YamlComment("Vote system")
    val vote: Vote = Vote(),
    @YamlComment("Unit (block) usage limits")
    val unit: UnitFeature = UnitFeature(),
    @YamlComment("Message of the Day (MOTD)")
    val motd: MessageOfTheDay = MessageOfTheDay(),
    @YamlComment("PvP-related features")
    val pvp: PvP = PvP(),
    @YamlComment("Leveling system")
    val level: LevelConfig = LevelConfig(),
    @YamlComment(
        "Count what happens on this server in the players' shared statistics: PvP wins, losses and core kills,",
        "wave and attack clears, blocks built and broken, play time and all experience.",
        "Set false on a server whose games must not show in /ranking of the servers sharing its database.",
        "Achievements and contribution are separate: module.achievement and module.contribution.",
    )
    val recordStats: Boolean = true,
    @YamlComment("Game mode settings (wave survival, etc.)")
    val game: Game = Game(),
    @YamlComment("Player name blacklist settings")
    val blacklist: Blacklist = Blacklist(),
    @YamlComment("Show total player count on server list")
    val count: Boolean = false,
    @YamlComment("Show map vote menu on GameOver")
    val mapVote: Boolean = false,
    @YamlComment("Server description with live values (server list)")
    val description: Description = Description(),
    @YamlComment("Behaviour when player data cannot be loaded")
    val playerData: PlayerDataConfig = PlayerDataConfig(),
    @YamlComment("Which events are written to the log files")
    val log: LogFeature = LogFeature(),
    @YamlComment("Permission group settings")
    val permission: PermissionFeature = PermissionFeature(),
    @YamlComment("Player name handling")
    val name: PlayerName = PlayerName(),
)

/** Feature - player name handling */
@Serializable
data class PlayerName(
    @YamlComment(
        "Force the name stored in the database back onto the player, once a second.",
        "Off by default: whoever joins keeps the nickname they joined with, and the stored",
        "one follows it. A name written into permission_user.yaml is applied either way.",
    )
    val restoreStored: Boolean = false,
)

/** Feature - permission group settings */
@Serializable
data class PermissionFeature(
    @YamlComment("Unused: a vanilla admin is no longer moved into a group on join; grant with setperm")
    val vanillaAdminGroup: String = "admin",
)

/** Feature - log file settings */
@Serializable
data class LogFeature(
    @YamlComment(
        "Join, leave, kick and ban records, written to log/Player.log",
        "Needed by the bot commands that read the player log",
    )
    val player: Boolean = true,
    @YamlComment(
        "Chat messages, written to log/Chat.log",
        "Needed by the bot commands that read the chat log",
    )
    val chat: Boolean = false,
    @YamlComment(
        "Player reports, written to log/report",
        "Needed by the bot commands that read reports",
    )
    val report: Boolean = true,
    @YamlComment(
        "Block place and break records, written to log/Block.log",
        "Needed by the bot commands that read the block log",
    )
    val block: Boolean = false,
    @YamlComment(
        "Block tap records, written to log/Tap.log",
        "Needed by the bot commands that read the tap log",
    )
    val tap: Boolean = false,
    @YamlComment(
        "Item deposit and withdraw records, written to log/Deposit.log and log/WithDraw.log",
        "Needed by the bot commands that read the item log",
    )
    val item: Boolean = false,
    @YamlComment(
        "Everything else, such as web panel actions, written to log/Web.log",
        "Needed by the bot commands that read the web log",
    )
    val other: Boolean = true,
)

/** Feature - player data loading */
@Serializable
data class PlayerDataConfig(
    @YamlComment(
        "When the player data could not be loaded, let the player build and use commands with the default group.",
        "Set false on servers where only registered players may build.",
    )
    val allowWithoutData: Boolean = true,
    @YamlComment("Seconds to wait for the player data to load")
    val loadTimeout: Int = 5,
    @YamlComment("How many times the background reload retries before giving up")
    val retryAttempts: Int = 30,
)

/** Feature - server description placeholders */
@Serializable
data class Description(
    @YamlComment("When true the plugin owns the server description and fills placeholders in it")
    val enabled: Boolean = false,
    @YamlComment(
        "Placeholders: {players} {playerLimit} {wave} {map} {mode} {playTime} {matchTime} {uptime} {peace}",
        "{playTime} counts from the map load, {matchTime} from the moment the map is actually",
        "being played - on PvP that means two teams with a core and a player on them",
        "Any `config desc` an operator sets becomes the template, placeholders or not; this field overrides it when set",
        "Vanilla Mindustry cuts the description at 100 characters in the server list, long templates need a build without that limit",
    )
    val template: String = "",
    @YamlComment("Re-render as soon as players join or leave, the wave changes, a map loads or the peace timer ticks")
    val updateOnChange: Boolean = true,
    @YamlComment("Also re-render every N seconds; 0 = only on changes (a new `config desc` is then picked up on the next change)")
    val interval: Int = 30,
)

/** Feature - AFK settings */
@Serializable
data class Afk(
    val enabled: Boolean = false,
    @YamlComment("Time in seconds before player is marked as AFK")
    val time: Int = 300,
    @YamlComment("Server to teleport AFK players to (empty = disable teleport)")
    val server: String? = "",
)

/** Feature - Vote settings */
@Serializable
data class Vote(
    val enabled: Boolean = true,
    @YamlComment("Enable vote kick feature")
    val enableVotekick: Boolean = false,
    @YamlComment("/rtv: players vote to move on to the next map")
    val rtv: RockTheVote = RockTheVote(),
)

/** Feature - /rtv settings */
@Serializable
data class RockTheVote(
    @YamlComment("Share of the players who may vote that must vote (0.6 = 60%)")
    val ratio: Double = 0.6,
    @YamlComment("Seconds a player has to wait between /rtv uses")
    val cooldown: Int = 12,
    @YamlComment("Seconds until an unfinished vote expires")
    val timeout: Int = 60,
)

/** Feature - Unit limit settings */
@Serializable
data class UnitFeature(
    @YamlComment("Enable the unit cap")
    val enabled: Boolean = false,
    @YamlComment("Server-wide cap on live units; a unit spawned above it is killed at once (waves included)")
    val limit: Int = 3000,
)

/** Feature - Message of the Day settings */
@Serializable
data class MessageOfTheDay(
    val enabled: Boolean = false,
    @YamlComment("Update interval in seconds")
    val time: Int = 600,
)

/** Feature - PvP settings */
@Serializable
data class PvP(
    @YamlComment("Automatically assign teams in PvP")
    val autoTeam: Boolean = false,
    @YamlComment("Spectator mode for defeated players")
    val spector: Boolean = false,
    @YamlComment("Put a rejoining player back into the team they had before; off = they pick again")
    val rememberTeam: Boolean = false,
    @YamlComment("Manage PvP teams and spectators; disable when another plugin controls player teams")
    val manageTeams: Boolean = true,
)

/** Feature - Player level feature settings */
@Serializable
data class LevelConfig(
    @YamlComment("Visual effects for leveling up")
    val effect: Effects = Effects(),
    @YamlComment("Show level-up notification")
    val levelNotify: Boolean = false,
    @YamlComment("Display level information")
    val display: Boolean = false,
    @YamlComment("Gain experience on block placement and lose experience on block deconstruction")
    val blockExp: Boolean = true,
    @YamlComment("Gain experience from play time, wave clears and match results")
    val playExp: Boolean = true,
)

/** Feature - Movement effects per level */
@Serializable
data class Effects(
    val enabled: Boolean = false,
    @YamlComment("Trigger effect only when moving")
    val moving: Boolean = false,
    @YamlComment(
        "Ceiling on the effect packets one pass may send, twenty passes per second.",
        "Nothing is dropped when the ceiling is hit: the effects that do not fit are sent by the",
        "following passes instead. Below the ceiling nothing is changed at all."
    )
    val maxPacketsPerRun: Int = 2000,
)

@Serializable
data class Module(
    val achievement: Boolean = false,
    val bridge: Boolean = false,
    val chat: Boolean = true,
    @YamlComment(
        "Per-game contribution score from mining, factory builds, item and power output, damage dealt and lost units.",
        "Every second the scorer walks all buildings on the map, so the cost grows with the base, not with the player count.",
        "The score is written to the database once per game and is read by /contribution. Weights live in config_contribution.yaml.",
    )
    val contribution: Boolean = true,
    val discord: Boolean = false,
    val protect: Boolean = false,
    val web: Boolean = false,
)

/** Feature - Command settings */
@Serializable
data class Command(
    @YamlComment("Wave skip configuration, for both the vote and the command")
    val skip: Skip = Skip(),
    @YamlComment("Rollback command configuration")
    val rollback: Rollback = Rollback(),
    @YamlComment("Run commands typed in a Cyrillic keyboard layout without switching (/rtv typed as .kem) or with capital letters (/GG)")
    val layoutFix: Boolean = true,
    @YamlComment("/ws (WorldEdit) settings")
    val worldEdit: WorldEdit = WorldEdit(),
)

/** Command - WorldEdit settings */
@Serializable
data class WorldEdit(
    @YamlComment("Maximum tiles /ws f, /ws r and /ws d may touch in one selection. Each tile is a synchronous Call.setTile on the main thread, so an unbounded selection stalls the server for however long the loop takes.")
    val maxRegionSize: Int = 10000,
)

/** Command - Wave skip settings */
@Serializable
data class Skip(
    val enabled: Boolean = true,
    @YamlComment("Maximum number of waves a vote may skip")
    val limit: Int = 10,
    @YamlComment("Maximum number of waves the /skip command may spawn at once. Not the vote limit above: this one bounds the admin command, which spawns every wave in one go on the main thread.")
    val adminLimit: Int = 100,
)

/** Feature - Game settings */
@Serializable
data class Game(
    val wave: Wave = Wave(),
)

/** Game settings - Wave settings */
@Serializable
data class Wave(
    @YamlComment("Process 1 + n waves (default is 1)")
    val autoSkip: Int = 1,
)

/** Feature - Nickname filtering settings */
@Serializable
data class Blacklist(
    val enabled: Boolean = true,
    @YamlComment("Use regex patterns for blacklist matching")
    val regex: Boolean = false,
)

/** Command - Rollback settings */
@Serializable
data class Rollback(
    val enabled: Boolean = true,
    @YamlComment("Periodically save a map backup file used by /vote back")
    val mapBackup: Boolean = true,
    @YamlComment("Maximum rollback time in seconds")
    val time: Int = 300,
    val limit: Int = 10,
)

@Serializable
data class Ban(
    @YamlComment(
        "If true, the database value is used in the banned list.",
        "If false, use mindustry server built-in banned list.",
        "If true and multiple servers are connected to the same DB, the banned list is shared.",
    )
    val useDatabase: Boolean = false,
)
