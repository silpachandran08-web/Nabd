package com.nabd.comms.inbox;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** CLN-016: the routing matrix. Word lists and a button only; the rule that fired is the whole answer. */
class ClinicalRoutingRuleTest {

    final List<String> kw = List.of("rash", "pain after");
    final List<String> urgent = List.of("bleeding");

    @Test
    void urgentWordWinsOverKeywordAndButton() {
        assertEquals("urgent_keyword", ClinicalText.routingRule(kw, urgent, "the area is BLEEDING and a rash", ClinicalText.NURSE_BUTTON));
    }

    @Test
    void buttonRoutesWithoutAnyText() {
        assertEquals("bot_button", ClinicalText.routingRule(kw, urgent, null, ClinicalText.NURSE_BUTTON));
    }

    @Test
    void keywordRoutesRoutine() {
        assertEquals("keyword", ClinicalText.routingRule(kw, urgent, "is this rash normal?", null));
        assertEquals("keyword", ClinicalText.routingRule(kw, urgent, "Pain after the peel", null));
    }

    @Test
    void wholeWordsOnlyAndNoListMeansNoRoute() {
        assertNull(ClinicalText.routingRule(kw, urgent, "my crashing laptop, rashly", null));
        assertNull(ClinicalText.routingRule(List.of(), List.of(), "bleeding rash", null));
        assertNull(ClinicalText.routingRule(kw, urgent, "what are your opening hours", "OTHER"));
    }
}
