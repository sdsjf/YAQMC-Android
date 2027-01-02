package org.yaqmc.android.nativeui

import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

class MvPlayerModelsTest {
    @Test
    fun `compactCount formats with explicit locale regardless of jvm default`() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.US)
            assertEquals("999", compactCount(999L, Locale.SIMPLIFIED_CHINESE))
            assertEquals("1.2万", compactCount(12_000L, Locale.SIMPLIFIED_CHINESE))
            assertEquals("1.3万", compactCount(12_500L, Locale.SIMPLIFIED_CHINESE))
            assertEquals("1.5亿", compactCount(150_000_000L, Locale.SIMPLIFIED_CHINESE))

            Locale.setDefault(Locale.SIMPLIFIED_CHINESE)
            assertEquals("999", compactCount(999L, Locale.US))
            assertEquals("1.5K", compactCount(1_500L, Locale.US))
            assertEquals("2.5M", compactCount(2_500_000L, Locale.US))
            assertEquals("3.2B", compactCount(3_200_000_000L, Locale.US))
        } finally {
            Locale.setDefault(original)
        }
    }
}
