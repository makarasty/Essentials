package essential.core

import arc.util.Log
import kotlin.test.Test
import kotlin.test.assertEquals

class PasswordMaskTest {
    @Test
    fun passwordCommandsLoseTheirArguments() {
        for (command in listOf("login", "elogin", "reg", "ereg", "changepw", "eCHANGEPW", "дщпшт", "куп", "срфтпузц")) {
            assertEquals("<Bob: /$command ***>", maskPasswords("<Bob: /$command bob hunter2>"), command)
        }
        assertEquals("<Bob: .дщпшт ***>", maskPasswords("<Bob: .дщпшт bob hunter2>"))
        // The colored form the server console gets: the reset and the bracket stay.
        assertEquals(
            "<\u001B[90mBob: \u001B[37m/login ***\u001B[0m>",
            maskPasswords("<\u001B[90mBob: \u001B[37m/login bob hunter2>x\u001B[0m>")
        )
    }

    @Test
    fun otherLinesAreLeftAlone() {
        for (line in listOf("<Bob: /help login>", "<Bob: /login>", "GET http://example.com/register 200", "user.login failed", "plain line")) {
            assertEquals(line, maskPasswords(line))
        }
    }

    @Test
    fun installingTwiceWrapsOnceAndKeepsTheHandler() {
        val previous = Log.logger
        val seen = mutableListOf<String>()
        try {
            Log.logger = Log.LogHandler { _, text -> seen.add(text) }
            maskPasswordsInLog()
            val installed = Log.logger
            maskPasswordsInLog()
            assertEquals(installed, Log.logger)
            Log.logger.log(Log.LogLevel.info, "<Bob: /login bob hunter2>")
            assertEquals(listOf("<Bob: /login ***>"), seen)
        } finally {
            Log.logger = previous
        }
    }
}
