package com.mi.onextbox.lsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class AicyClipboardRulesTest {
    private val now = LocalDateTime.of(2026, 12, 10, 21, 0)

    @Test fun bareLinksAreClassified() {
        assertEquals("https://example.com/a?b=1",
            AicyClipboardRules.classify("https://example.com/a?b=1", now)?.value)
        assertEquals(AicyClipboardRules.Kind.WebLink,
            AicyClipboardRules.classify("http://example.com", now)?.kind)
    }

    @Test fun sentencesAndUnsupportedSchemesAreIgnored() {
        assertNull(AicyClipboardRules.classify("看看这个 https://example.com", now))
        assertNull(AicyClipboardRules.classify("ftp://example.com/file", now))
        assertNull(AicyClipboardRules.classify("example.com", now))
    }

    @Test fun phoneNumbersAreClassified() {
        assertEquals(AicyClipboardRules.Kind.Phone,
            AicyClipboardRules.classify("13800138000", now)?.kind)
        assertEquals(AicyClipboardRules.Kind.Phone,
            AicyClipboardRules.classify("+86 138 0013 8000", now)?.kind)
    }

    @Test fun datesAndShortNumbersAreNotPhones() {
        assertNull(AicyClipboardRules.classify("2026-12-10", now))
        assertNull(AicyClipboardRules.classify("1234", now))
        assertNull(AicyClipboardRules.classify("1380013800012345678", now))
    }

    @Test fun futureAppointmentsAreClassified() {
        assertEquals(AicyClipboardRules.Kind.Calendar,
            AicyClipboardRules.classify("2026-12-12 09:30", now)?.kind)
        assertEquals(AicyClipboardRules.Kind.Calendar,
            AicyClipboardRules.classify("2026年12月12日 09:30", now)?.kind)
    }

    @Test fun pastAppointmentsAndLongTextAreIgnored() {
        assertNull(AicyClipboardRules.classify("2026-12-01 09:30", now))
        assertNull(AicyClipboardRules.classify("2026-12-12 09:30 开会讨论需求与排期", now))
        assertNull(AicyClipboardRules.classify("9:30", now))
    }

    @Test fun oversizedClipboardIsRejected() {
        val long = "a".repeat(AicyClipboardRules.MAX_LENGTH + 1)
        assertNull(AicyClipboardRules.classify(long, now))
        assertFalse(AicyClipboardRules.isAppointment("2026-12-12 09:30\n备注", now))
        assertTrue(AicyClipboardRules.webLink("https://a.cn") != null)
    }
}
