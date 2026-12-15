package com.skyport.logic;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * When a taxiing aircraft counts as stuck.
 *
 * The case this exists for: an aircraft on a live server sat in TAXI_IN for
 * most of a day, holding a bubble of ticking chunks open around itself with
 * nobody anywhere near it.
 */
class GroundStallTest {

    private static final long LIMIT = 10 * 60 * 20; // ten minutes

    @Test
    void anAircraftThatNeverMovesStallsOnceTheLimitPasses() {
        GroundStall stall = new GroundStall();
        assertFalse(stall.update(0, 0, 0, false, LIMIT));
        assertFalse(stall.update(1, 1, LIMIT - 1, false, LIMIT));
        assertTrue(stall.update(1, 1, LIMIT, false, LIMIT));
        assertTrue(stall.stalled());
    }

    @Test
    void makingProgressRestartsTheClock() {
        GroundStall stall = new GroundStall();
        stall.update(0, 0, 0, false, LIMIT);
        // Most of the way to the limit, then it moves on properly.
        assertFalse(stall.update(10, 0, LIMIT - 20, false, LIMIT));
        // The limit counts from that progress, not from the start.
        assertFalse(stall.update(10, 0, LIMIT + 20, false, LIMIT));
        assertTrue(stall.update(10, 0, 2 * LIMIT - 20, false, LIMIT));
    }

    /** Rocking against an obstacle is not getting anywhere. */
    @Test
    void jitterSmallerThanTheProgressDistanceDoesNotCount() {
        GroundStall stall = new GroundStall();
        stall.update(0, 0, 0, false, LIMIT);
        for (long t = 20; t < LIMIT; t += 20) {
            double wobble = (t / 20 % 2 == 0) ? 3.0 : -3.0;
            stall.update(wobble, 0, t, false, LIMIT);
        }
        assertTrue(stall.update(0, 0, LIMIT, false, LIMIT));
    }

    /** A player nearby is looking after it - and loading its chunks anyway. */
    @Test
    void aPlayerNearbyClearsAStall() {
        GroundStall stall = new GroundStall();
        stall.update(0, 0, 0, false, LIMIT);
        assertTrue(stall.update(0, 0, LIMIT, false, LIMIT));
        assertFalse(stall.update(0, 0, LIMIT + 20, true, LIMIT));
        // And once they leave it gets the full limit again, not an instant stall.
        assertFalse(stall.update(0, 0, LIMIT + 40, false, LIMIT));
        assertFalse(stall.update(0, 0, 2 * LIMIT, false, LIMIT));
        assertTrue(stall.update(0, 0, 2 * LIMIT + 20, false, LIMIT));
    }

    @Test
    void aLimitOfZeroTurnsTheCheckOff() {
        GroundStall stall = new GroundStall();
        stall.update(0, 0, 0, false, 0);
        assertFalse(stall.update(0, 0, 1_000_000, false, 0));
    }

    @Test
    void resetStartsAgain() {
        GroundStall stall = new GroundStall();
        stall.update(0, 0, 0, false, LIMIT);
        assertTrue(stall.update(0, 0, LIMIT, false, LIMIT));
        stall.reset();
        assertFalse(stall.stalled());
        assertFalse(stall.update(0, 0, LIMIT + 1, false, LIMIT));
        assertFalse(stall.update(0, 0, 2 * LIMIT, false, LIMIT));
    }
}
