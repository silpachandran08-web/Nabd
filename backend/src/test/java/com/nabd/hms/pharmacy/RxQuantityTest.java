package com.nabd.hms.pharmacy;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** PHL-014 AC3: "1 tab BD x 5 days" is 10 tablets (one 10-tablet strip). */
class RxQuantityTest {

    @Test
    void oneTabTwiceADayForFiveDaysIsTen() {
        assertEquals(10, RxQuantity.propose("1 tab", "BD", "5 days", null));
    }

    @Test
    void patternWeeksAndHalfTabletsRoundUp() {
        assertEquals(14, RxQuantity.propose("1 tab", "free text", "1 week", "1-0-1"));
        assertEquals(8, RxQuantity.propose("1/2 tab", "TDS", "5 days", null)); // 7.5 up to 8
    }

    @Test
    void unreadableSigGivesNoProposal() {
        assertNull(RxQuantity.propose("1 tab", "SOS", "5 days", null));
        assertNull(RxQuantity.propose("1 tab", "BD", null, null));
    }
}
