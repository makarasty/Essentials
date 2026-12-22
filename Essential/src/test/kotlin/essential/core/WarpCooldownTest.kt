package essential.core

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WarpCooldownTest {
    @AfterTest
    fun cleanup() {
        warpStartedAt.clear()
    }

    @Test
    fun aPlayerStartsOneWarpPerCooldown() {
        warpStartedAt.clear()
        assertTrue(tryStartWarp("warp-a"))
        assertFalse(tryStartWarp("warp-a"), "a second warp inside the cooldown")
        assertTrue(tryStartWarp("warp-b"), "one player's cooldown must not hold another")
    }
}
