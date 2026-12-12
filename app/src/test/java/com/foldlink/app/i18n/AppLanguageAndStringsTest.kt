package com.foldlink.app.i18n

import com.foldlink.app.device.DisplayMode
import com.foldlink.app.device.FoldPosture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class AppLanguageAndStringsTest {

    @Test
    fun `auto mode detects all 11 supported system locales accurately`() {
        assertEquals(AppLanguage.EN, AppLanguage.resolve("auto", Locale.US))
        assertEquals(AppLanguage.ES, AppLanguage.resolve("auto", Locale("es", "ES")))
        assertEquals(AppLanguage.ES, AppLanguage.resolve("auto", Locale("es", "MX")))
        assertEquals(AppLanguage.PT, AppLanguage.resolve("auto", Locale("pt", "BR")))
        assertEquals(AppLanguage.FR, AppLanguage.resolve("auto", Locale.FRANCE))
        assertEquals(AppLanguage.DE, AppLanguage.resolve("auto", Locale.GERMANY))
        assertEquals(AppLanguage.IT, AppLanguage.resolve("auto", Locale.ITALY))
        assertEquals(AppLanguage.ZH, AppLanguage.resolve("auto", Locale.SIMPLIFIED_CHINESE))
        assertEquals(AppLanguage.ZH, AppLanguage.resolve("auto", Locale.TRADITIONAL_CHINESE))
        assertEquals(AppLanguage.JA, AppLanguage.resolve("auto", Locale.JAPAN))
        assertEquals(AppLanguage.KO, AppLanguage.resolve("auto", Locale.KOREA))
        assertEquals(AppLanguage.AR, AppLanguage.resolve("auto", Locale("ar", "SA")))
        assertEquals(AppLanguage.HI, AppLanguage.resolve("auto", Locale("hi", "IN")))
    }

    @Test
    fun `auto mode falls back to English for unsupported locales`() {
        assertEquals(AppLanguage.EN, AppLanguage.resolve("auto", Locale("sv", "SE")))
        assertEquals(AppLanguage.EN, AppLanguage.resolve("auto", Locale("pl", "PL")))
        assertEquals(AppLanguage.EN, AppLanguage.resolve(null, Locale("nl", "NL")))
        assertEquals(AppLanguage.EN, AppLanguage.resolve("unknown_code", Locale("tr", "TR")))
    }

    @Test
    fun `manual language override ignores system locale`() {
        assertEquals(AppLanguage.ES, AppLanguage.resolve("es", Locale.US))
        assertEquals(AppLanguage.JA, AppLanguage.resolve("ja", Locale("es", "ES")))
        assertEquals(AppLanguage.AR, AppLanguage.resolve("ar", Locale.FRANCE))
        assertEquals(AppLanguage.EN, AppLanguage.resolve("en", Locale("es", "ES")))
    }

    @Test
    fun `arabic is marked RTL and other languages are LTR`() {
        assertTrue(AppLanguage.AR.isRtl)
        AppLanguage.entries.filter { it != AppLanguage.AR }.forEach { lang ->
            assertFalse("${lang.code} should be LTR", lang.isRtl)
        }
    }

    @Test
    fun `all 11 languages provide non-blank localized labels and clean template substitution`() {
        val concreteLanguages = AppLanguage.entries.filter { it != AppLanguage.AUTO }
        assertEquals(11, concreteLanguages.size)

        concreteLanguages.forEach { lang ->
            val s = stringsFor(lang)
            assertTrue("${lang.code} tabApps blank", s.tabApps.isNotBlank())
            assertTrue("${lang.code} tabMirror blank", s.tabMirror.isNotBlank())
            assertTrue("${lang.code} tabNotifications blank", s.tabNotifications.isNotBlank())
            assertTrue("${lang.code} connectYourPhone blank", s.connectYourPhone.isNotBlank())
            assertTrue("${lang.code} setupDescription blank", s.setupDescription.isNotBlank())
            assertFalse("${lang.code} setupDescription should not mention DeX", s.setupDescription.contains("DeX", ignoreCase = true))
            assertFalse("${lang.code} usbSamsungSubtitle should not mention DeX", s.usbSamsungSubtitle.contains("DeX", ignoreCase = true))

            // Templates must substitute cleanly without leftover {placeholders}
            val maxWin = s.maxWindowsReached(4)
            assertTrue("${lang.code} maxWindowsReached missing 4: $maxWin", maxWin.contains("4"))
            assertFalse("${lang.code} maxWindowsReached leftover placeholder: $maxWin", maxWin.contains("{n}"))

            val handoff = s.handoffClosed("WhatsApp")
            assertTrue("${lang.code} handoff missing app: $handoff", handoff.contains("WhatsApp"))
            assertFalse("${lang.code} handoff leftover placeholder: $handoff", handoff.contains("{app}"))

            val reconnecting = s.reconnectingTo("192.168.1.50", 38123, 2)
            assertTrue(reconnecting.contains("192.168.1.50"))
            assertTrue(reconnecting.contains("38123"))
            assertTrue(reconnecting.contains("2"))
            assertFalse(reconnecting.contains("{host}"))

            FoldPosture.entries.forEach { posture ->
                assertTrue(s.postureLabel(posture).isNotBlank())
            }
            DisplayMode.entries.forEach { mode ->
                assertTrue(s.shortModeLabel(mode).isNotBlank())
            }
        }
    }
}
