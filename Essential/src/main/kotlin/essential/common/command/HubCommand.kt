package essential.common.command

import arc.util.CommandHandler
import arc.util.CommandHandler.CommandResponse
import arc.util.CommandHandler.ResponseType
import mindustry.Vars
import mindustry.gen.Player

/**
 * A bare `/hub`. The move itself is the `/lobby` of the plugin that knows the servers; that plugin cannot take
 * the name `hub`, because a reload registers ours again.
 */
object HubCommand {
    private const val LOBBY = "lobby"

    /** The parameters `/hub` needs where a bare one leads nowhere. */
    private const val USAGE = "<parameter> [ip] [parameters...]"

    fun hasLobby(handler: CommandHandler): Boolean = handler.commandList.any { it.text == LOBBY }

    fun go(handler: CommandHandler, player: Player) {
        if (hasLobby(handler)) {
            handler.handleMessage(handler.prefix + LOBBY, player)
            return
        }
        // The engine's own refusal: the parameter is optional to the engine only for the sake of /lobby.
        val name = CommandRegistry.registered("hub")
        val usage = CommandHandler.Command(name, USAGE, "", null)
        Vars.netServer.invalidHandler.handle(player, CommandResponse(ResponseType.fewArguments, usage, name))
            ?.let { player.sendMessage(it) }
    }
}
