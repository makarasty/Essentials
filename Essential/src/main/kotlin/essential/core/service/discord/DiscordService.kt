package essential.core.service.discord

import arc.util.CommandHandler
import arc.util.Log
import essential.common.bundle.Bundle
import essential.common.config.Config
import essential.core.service.discord.generated.registerGeneratedClientCommands
import kotlinx.coroutines.runBlocking
import mindustry.mod.Plugin

class DiscordService : Plugin() {
    companion object {
        var bundle: Bundle = Bundle()
        @Volatile
        var conf: DiscordConfig = reloadConf()

        /** Everything here reads [conf] when it needs it, so a reload is a swap. Throws, and keeps the old one, on a bad file. */
        fun applyConf(): Boolean {
            conf = reloadConf()
            return true
        }

        fun reloadConf() : DiscordConfig {
            return runBlocking {
                val config = Config.load("config_discord", DiscordConfig.serializer(), DiscordConfig())
                require(config != null) {
                    Log.err(bundle["event.plugin.load.failed"])
                }
                config
            }
        }
    }

    override fun init() {
        bundle.prefix = "[EssentialDiscord]"

        val url = conf.url
        if (!url.matches("https://(discord\\.gg|discord\\.com/invite)/[a-zA-Z0-9-]+".toRegex())) {
            Log.warn(bundle["config.invalid.url"])
        }
    }

    override fun registerClientCommands(handler: CommandHandler) {
        registerGeneratedClientCommands(handler)
    }
}
