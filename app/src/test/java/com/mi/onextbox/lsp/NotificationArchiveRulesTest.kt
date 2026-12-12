package com.mi.onextbox.lsp

import com.mi.onextbox.lsp.NotificationArchiveRules.Rule
import com.mi.onextbox.lsp.NotificationArchiveRules.Target
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationArchiveRulesTest {
    private val appRule = Rule(10123, "com.example.chat", null, true)
    private val channelRule = Rule(10123, "com.example.chat", "messages", false)

    @Test fun targetsRejectUnknownUidsAndBlankPackages() {
        assertNull(NotificationArchiveRules.target(-1, "com.example", "id"))
        assertNull(NotificationArchiveRules.target(10, "   ", "id"))
        assertEquals(Target(10, "com.example", null), NotificationArchiveRules.target(10, "com.example", ""))
    }

    @Test fun channelRuleOverridesTheAppRuleOfTheSamePackage() {
        val rules = setOf(appRule, channelRule)
        assertTrue(NotificationArchiveRules.archived(rules, Target(10123, "com.example.chat", null)))
        assertFalse(NotificationArchiveRules.archived(rules, Target(10123, "com.example.chat", "messages")))
        assertTrue(NotificationArchiveRules.archived(rules, Target(10123, "com.example.chat", "calls")))
    }

    @Test fun otherUidsAndPackagesNeverMatch() {
        val rules = setOf(appRule)
        assertFalse(NotificationArchiveRules.archived(rules, Target(10124, "com.example.chat", null)))
        assertFalse(NotificationArchiveRules.archived(rules, Target(10123, "com.example.mail", null)))
        assertFalse(NotificationArchiveRules.archived(emptySet(), Target(10123, "com.example.chat", null)))
    }

    @Test fun jsonWireFormatMatchesFreeShift() {
        // FreeShift `vd1.java:205-214` writes `[uid, package, channel|null, archived]`.
        assertEquals("[10123,\"com.example.chat\",null,true]", NotificationArchiveRules.encodeJson(appRule))
        assertEquals(appRule, NotificationArchiveRules.decodeJson(NotificationArchiveRules.encodeJson(appRule)))
        assertEquals(
            "[10123,\"com.example.chat\",\"messages\",false]",
            NotificationArchiveRules.encodeJson(channelRule),
        )
        assertEquals(channelRule, NotificationArchiveRules.decodeJson(NotificationArchiveRules.encodeJson(channelRule)))

        assertNull(NotificationArchiveRules.decodeJson("not json"))
        assertNull(NotificationArchiveRules.decodeJson("[1,\"pkg\",null]"))
        assertNull(NotificationArchiveRules.decodeJson("[-1,\"pkg\",null,true]"))
    }

    @Test fun jsonRoundTripEscapesQuotesAndBackslashes() {
        val tricky = Rule(7, "com.example.odd", "chan\"nel", true)
        assertEquals(tricky, NotificationArchiveRules.decodeJson(NotificationArchiveRules.encodeJson(tricky)))
    }

    @Test fun replacingARuleKeepsOneEntryPerIdentity() {
        val updated = NotificationArchiveRules.withRule(setOf(appRule), appRule.copy(archived = false))
        assertEquals(1, updated.size)
        assertFalse(updated.single().archived)
        val added = NotificationArchiveRules.withRule(updated, channelRule)
        assertEquals(2, added.size)
        assertEquals(1, NotificationArchiveRules.countChannelOverrides(added, 10123, "com.example.chat"))
    }

    @Test fun removingARuleOnlyDropsTheRequestedIdentity() {
        val rules = setOf(appRule, channelRule)
        val remaining = NotificationArchiveRules.withoutRule(rules, Target(10123, "com.example.chat", "messages"))
        assertEquals(setOf(appRule), remaining)
        assertEquals(2, NotificationArchiveRules.withoutRule(rules, Target(1, "other", null)).size)
    }

    @Test fun encodedRulesSurviveAStorageRoundTrip() {
        val rules = setOf(appRule, channelRule, Rule(10124, "com.example.mail", "inbox", true))
        assertEquals(rules, NotificationArchiveRules.decode(NotificationArchiveRules.encode(rules)))
    }

    @Test fun malformedLinesAreDroppedInsteadOfThrowing() {
        val decoded = NotificationArchiveRules.decode(
            setOf(
                "garbage",
                "1\u001F\u001F\u001F1",
                "x\u001Fa\u001Fb\u001F1",
                "-5\u001Fcom.example\u001F\u001F1",
                "7\u001Fcom.example\u001Fid\u001F1",
            ),
        )
        assertEquals(setOf(Rule(7, "com.example", "id", true)), decoded)
    }

    @Test fun separatorsInsideNamesCannotForgeAnotherField() {
        val forged = Rule(1, "com.example\u001F1", "channel", true)
        val decoded = NotificationArchiveRules.decode(NotificationArchiveRules.encode(setOf(forged)))
        assertEquals(setOf(Rule(1, "com.example 1", "channel", true)), decoded)
    }

    @Test fun forPackageReturnsOnlyThatPackage() {
        val other = Rule(10124, "com.example.mail", null, true)
        val result = NotificationArchiveRules.forPackage(setOf(appRule, channelRule, other), 10123, "com.example.chat")
        assertEquals(setOf(appRule, channelRule), result.toSet())
    }

    @Test fun eachViewHidesExactlyOneSideOfTheRule() {
        // Ordinary shade: archived entries are hidden, the rest keep the stock decision.
        assertTrue(NotificationArchiveRules.hidden(archived = true, archiveView = false))
        assertFalse(NotificationArchiveRules.hidden(archived = false, archiveView = false))
        // Archive view: archived entries are shown, everything else is hidden.
        assertFalse(NotificationArchiveRules.hidden(archived = true, archiveView = true))
        assertTrue(NotificationArchiveRules.hidden(archived = false, archiveView = true))
    }
}
