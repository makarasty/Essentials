package essential.core

import arc.util.CommandHandler
import arc.util.Log
import arc.util.Timer
import essential.common.database.data.PlayerData
import mindustry.mod.Plugin

/**
 * Loads optional services without linking the core plugin to their classes.
 *
 * A modular artifact omits service classes at build time. Keeping the optional
 * boundary here means that an omitted service is treated as unavailable rather
 * than causing [NoClassDefFoundError] while Essentials is starting.
 */
object ModuleRuntime {
    /** [RESTART]: the service reads its file while it starts, into ports, filters and commands a swap would not reach. */
    private enum class ConfigReload { LIVE, RESTART, NONE }

    private data class ServiceDescriptor(
        val id: String,
        val implementationClass: String,
        /**
         * What a reload does with the service's own config file, config_<id>.yaml: [ConfigReload.LIVE] through its
         * companion's applyConf. Achievements have no file.
         */
        val config: ConfigReload,
        val enabled: () -> Boolean,
    )

    private val serviceDescriptors = listOf(
        ServiceDescriptor("bridge", "essential.core.service.bridge.BridgeService", ConfigReload.RESTART) { Main.conf.module.bridge },
        ServiceDescriptor("chat", "essential.core.service.chat.ChatService", ConfigReload.LIVE) { Main.conf.module.chat },
        ServiceDescriptor("protect", "essential.core.service.protect.ProtectService", ConfigReload.RESTART) { Main.conf.module.protect },
        ServiceDescriptor("achievements", "essential.core.service.achievements.AchievementService", ConfigReload.NONE) { Main.conf.module.achievement },
        ServiceDescriptor("contribution", "essential.core.service.contribution.ContributionService", ConfigReload.LIVE) { Main.conf.module.contribution },
        ServiceDescriptor("discord", "essential.core.service.discord.DiscordService", ConfigReload.LIVE) { Main.conf.module.discord },
        ServiceDescriptor("web", "essential.core.service.web.WebService", ConfigReload.RESTART) { Main.conf.module.web },
    )

    private val loadedServices = mutableMapOf<String, Plugin>()

    /** Whether the service was actually loaded, which a config switched on after boot does not do. */
    fun isLoaded(id: String): Boolean = id in loadedServices

    fun initEnabledServices() {
        serviceDescriptors
            .filter { it.enabled() }
            .forEach { descriptor -> service(descriptor)?.init() }
    }

    fun registerServerCommands(handler: CommandHandler) {
        serviceDescriptors
            .filter { it.enabled() }
            .forEach { descriptor -> service(descriptor)?.registerServerCommands(handler) }
    }

    fun registerClientCommands(handler: CommandHandler) {
        serviceDescriptors
            .filter { it.enabled() }
            .forEach { descriptor -> service(descriptor)?.registerClientCommands(handler) }
    }

    /**
     * Applies the config files of the running modules that can take them live, and names the others in the log.
     * False when a file could not be read: its module keeps the settings it had, and the log says why.
     */
    fun reloadEnabledConfigurations(): Boolean {
        val running = serviceDescriptors.filter { it.enabled() && isLoaded(it.id) }
        val applied = running.filter { it.config == ConfigReload.LIVE }
            .map { invokeCompanion(it.implementationClass, "applyConf") == true }
            .all { it }
        val waiting = running.filter { it.config == ConfigReload.RESTART }
        if (waiting.isNotEmpty()) {
            Log.info("[Config] ${waiting.joinToString { "config_${it.id}.yaml" }}: changes there need a server restart.")
        }
        // ServerLoadEvent used to be the only caller of scheduleLevelEffects, so an operator who
        // turned the feature on - or turned it off, letting the task cancel itself, and then on
        // again - got nothing at all until the next restart.
        if (Main.conf.feature.level.effect.enabled) scheduleLevelEffects()
        return applied
    }

    fun processPlayerDataLoad(playerData: PlayerData) {
        invokeObject("essential.core.service.achievements.AchievementHooks", "processPlayerDataLoad", playerData)
    }

    internal var levelEffects: Timer.Task? = null
        private set

    /** Idempotent, so a config reload can call it without stacking a second task on the timer. */
    fun scheduleLevelEffects() {
        if (levelEffects?.isScheduled == true) return
        val task = instantiate("essential.core.service.effect.EffectSystem") as? Timer.Task ?: return
        levelEffects = task
        Timer.schedule(task, 0f, LevelEffectTuning.INTERVAL_SECONDS)
    }

    fun startVote(voteData: VoteData): Boolean {
        val task = try {
            Class.forName("essential.core.service.vote.VoteSystem")
                .getConstructor(VoteData::class.java)
                .newInstance(voteData) as? Timer.Task
        } catch (_: ClassNotFoundException) {
            null
        } catch (e: ReflectiveOperationException) {
            Log.err("Failed to start the optional vote service", e)
            null
        }

        if (task == null) return false
        Timer.schedule(task, 0f, 1f, VoteStartTuning.VOTE_TIMER_REPEATS)
        return true
    }

    fun isPasswordAuthenticationEnabled(): Boolean =
        (invokeCompanion("essential.core.service.protect.ProtectService", "isPasswordAuthenticationEnabled") as? Boolean)
            ?: false

    fun awardVotingBan(playerData: PlayerData) {
        invokeObject("essential.core.service.achievements.AchievementHooks", "awardVotingBan", playerData)
    }

    private fun service(descriptor: ServiceDescriptor): Plugin? = loadedServices[descriptor.id] ?: try {
        Class.forName(descriptor.implementationClass)
            .getDeclaredConstructor()
            .newInstance() as Plugin
    } catch (_: ClassNotFoundException) {
        null
    } catch (e: ReflectiveOperationException) {
        Log.err("Failed to load optional ${descriptor.id} service", e)
        null
    }?.also { loadedServices[descriptor.id] = it }

    private fun instantiate(className: String): Any? = try {
        Class.forName(className).getDeclaredConstructor().newInstance()
    } catch (_: ClassNotFoundException) {
        null
    } catch (e: ReflectiveOperationException) {
        Log.err("Failed to load optional class $className", e)
        null
    }

    private fun invokeCompanion(className: String, methodName: String): Any? = try {
        val implementationClass = Class.forName(className)
        val companion = implementationClass.getField("Companion").get(null)
        companion.javaClass.getMethod(methodName).invoke(companion)
    } catch (_: ClassNotFoundException) {
        null
    } catch (e: ReflectiveOperationException) {
        Log.err("Failed to invoke optional service method $className.$methodName", e)
        null
    }

    private fun invokeObject(className: String, methodName: String, argument: Any): Any? = try {
        val objectClass = Class.forName(className)
        val instance = objectClass.getField("INSTANCE").get(null)
        objectClass.methods
            .firstOrNull { method -> method.name == methodName && method.parameterCount == 1 }
            ?.invoke(instance, argument)
    } catch (_: ClassNotFoundException) {
        null
    } catch (e: ReflectiveOperationException) {
        Log.err("Failed to invoke optional service method $className.$methodName", e)
        null
    }
}
