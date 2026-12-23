package com.elscamera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.elscamera.engine.ElsPhoneCheck;

import org.junit.Test;

/** Stabilizing while filming or after, by phone and size. */
public class ElsPhoneCheckTest {
    private static final long HD = 1920L * 1080, TALLER = 1920L * 1440, QHD = 2560L * 1440, NEVER = Long.MAX_VALUE;
    private static final long REDMI_12C = 2900000000L, GB4 = 3700000000L, GB8 = 8000000000L;

    @Test
    public void weakPhones() {
        assertTrue(ElsPhoneCheck.isWeak(REDMI_12C, 0, 0)); // even if the test was skipped
        assertTrue(ElsPhoneCheck.isWeak(GB4, 36.5f, 5));
        assertTrue(ElsPhoneCheck.isWeak(GB4, 10, 30));
        assertFalse(ElsPhoneCheck.isWeak(GB4, 12, 6));
        assertFalse(ElsPhoneCheck.isWeak(GB8, 0, 0));
    }

    @Test
    public void autoIsAfterOnlyAbove1080pOnWeakPhones() {
        assertFalse(ElsPhoneCheck.after("auto", HD, true, NEVER));
        assertFalse(ElsPhoneCheck.after("auto", 1920L * 1088, true, NEVER));
        assertTrue(ElsPhoneCheck.after("auto", TALLER, true, NEVER));
        assertTrue(ElsPhoneCheck.after("auto", QHD, true, NEVER));
        assertFalse(ElsPhoneCheck.after("auto", TALLER, false, NEVER));
        assertFalse(ElsPhoneCheck.after("auto", QHD, false, NEVER));
        // learned from a real recording: that size and bigger
        assertTrue(ElsPhoneCheck.after("auto", QHD, false, QHD));
        assertFalse(ElsPhoneCheck.after("auto", TALLER, false, QHD));
        assertFalse(ElsPhoneCheck.after("auto", HD, false, HD));
    }

    @Test
    public void theUsersChoiceWins() {
        for(long pixels : new long[]{HD, TALLER, QHD}) {
            assertFalse(ElsPhoneCheck.after("live", pixels, true, HD));
            assertTrue(ElsPhoneCheck.after("after", pixels, false, NEVER));
        }
    }

    @Test
    public void suggestedSize() {
        int [] hd = {1920, 1080}, qhd = {2560, 1440};
        assertArrayEquals(hd, ElsPhoneCheck.bestSize(REDMI_12C, true, NEVER));
        assertArrayEquals(hd, ElsPhoneCheck.bestSize(GB4, false, NEVER)); // no memory for the full lookahead
        assertArrayEquals(qhd, ElsPhoneCheck.bestSize(GB8, false, NEVER));
        assertArrayEquals(hd, ElsPhoneCheck.bestSize(GB8, true, NEVER));
        assertArrayEquals(hd, ElsPhoneCheck.bestSize(GB8, false, QHD));
        assertArrayEquals(hd, ElsPhoneCheck.bestSize(0, false, NEVER));
    }

    @Test
    public void testCanBeStopped() {
        final int [] calls = {0};
        assertEquals(null, ElsPhoneCheck.run(new ElsPhoneCheck.Progress() {
            @Override
            public boolean progress(float fraction) {
                assertTrue(fraction >= 0 && fraction <= 1);
                return ++calls[0] < 3;
            }
        }));
        assertEquals(3, calls[0]);
    }
}
