package essential.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MotdLocaleTest {
    @Test
    fun normalizesSupportedLocaleTags() {
        assertEquals("ko-KR", normalizedMotdLocale("ko_KR"))
    }

    @Test
    fun rejectsLocaleTraversalInput() {
        assertNull(normalizedMotdLocale("../../config"))
    }

    @Test
    fun aLocaleLongEnoughToOverflowTheRegexIsRefused() {
        val long = "de-x" + "-a".repeat(8000)
        assertNull(normalizedMotdLocale(long))
        assertEquals("en", safeLocale(long))
    }

    @Test
    fun safeLocaleKeepsRealLocalesAndDropsPaths() {
        for (locale in listOf("zh_CN_#Hans", "pt_BR", "uk")) assertEquals(locale, safeLocale(locale))
        assertEquals("en", safeLocale("../../x"))
        assertEquals("en", safeLocale(""))
        assertEquals("en", safeLocale(null))
    }
}
