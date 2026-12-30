package essential.core

import PluginTest.Companion.expectingErrors
import PluginTest.Companion.loadGame
import PluginTest.Companion.serverCommand
import PluginTest.Companion.waitUntil
import arc.util.Log
import essential.common.bundle.Bundle
import essential.common.config.Config
import essential.common.rootPath
import essential.core.service.chat.ChatService
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `reload` re-read every module's config, threw the result away and said the configuration was updated. */
class ModuleReloadTest {
    private val file = rootPath.child("config/config_chat.yaml")
    private val coreFile = rootPath.child("config/config.yaml")
    private lateinit var original: String
    private lateinit var originalConf: CoreConfig
    private var originalCore: String? = null
    private val lines = CopyOnWriteArrayList<String>()
    private lateinit var logger: Log.LogHandler

    @BeforeTest
    fun setup() {
        loadGame(true)
        original = file.readString()
        logger = Log.logger
        val inner = logger
        Log.logger = Log.LogHandler { level, text -> lines.add(text); inner.log(level, text) }
        // The harness switches every module on in memory only, and `reload` reads the file. Saving it wakes
        // the file watcher, whose own reload has to be over before a test makes one.
        originalConf = Main.conf
        originalCore = if (coreFile.exists()) coreFile.readString() else null
        Config.save("config.yaml", CoreConfig.serializer(), originalConf)
        waitUntil(5000) { lines.any { "need a server restart" in it } }
    }

    @AfterTest
    fun cleanup() {
        Log.logger = logger
        file.writeString(original, false)
        originalCore?.let { coreFile.writeString(it, false) } ?: coreFile.delete()
        Main.conf = originalConf
        ChatService.conf = ChatService.reloadConf()
    }

    private fun reload() {
        lines.clear()
        serverCommand.handleMessage("reload")
        assertTrue(waitUntil(10000) { lines.any { "need a server restart" in it } }, "reload did not finish: $lines")
    }

    @Test
    fun reloadAppliesTheChatConfigAndNamesTheFilesThatNeedARestart() {
        file.writeString(original.replaceFirst("chatFormat: \"\"", "chatFormat: \"reloaded {message}\""), false)

        reload()

        assertEquals("reloaded {message}", ChatService.conf.chatFormat)
        val restart = lines.first { "need a server restart" in it }
        assertTrue("config_protect.yaml" in restart && "config_web.yaml" in restart, restart)
        assertFalse("config_chat.yaml" in restart, restart)
        assertTrue(waitUntil(2000) { lines.any { Bundle()["config.reloaded"] in it } }, "$lines")
    }

    @Test
    fun aBrokenModuleConfigIsKeptOutAndNotCalledReloaded() {
        val before = ChatService.conf
        file.writeString("blacklist:\n  - broken: [\n", false)

        // All of it: the file watcher may reload once more, and meets the same broken file
        expectingErrors("config_chat.yaml", "Plugin", "plugin", "reloadConf", "applyConf", "ChatService") {
            reload()

            assertEquals(before, ChatService.conf, "a broken file must leave the loaded settings in place")
            assertFalse(waitUntil(500) { lines.any { Bundle()["config.reloaded"] in it } }, "$lines")
        }
    }
}
