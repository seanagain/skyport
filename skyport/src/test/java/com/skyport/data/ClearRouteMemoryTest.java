package com.skyport.data;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The memory of routes a terrain scan has recently passed.
 *
 * It exists for performance - a looping aircraft was loading the same
 * terrain from disk at every gate - but what makes it worth testing is the
 * way it can go wrong: a memory that never forgets approves a route forever,
 * however much has been built across it since. So the thing pinned down here
 * is that answers expire, and that a full memory makes room rather than
 * growing without bound.
 */
class ClearRouteMemoryTest {

    private static final long TEN_MINUTES = 10 * 60 * 20;

    private record Route(String name) { }

    @Test
    void aRouteNobodyScannedIsNotKnownClear() {
        AirportRegistry registry = new AirportRegistry();
        assertFalse(registry.routeKnownClear(new Route("a"), 0));
    }

    @Test
    void aRememberedRouteIsKnownClearUntilItExpires() {
        AirportRegistry registry = new AirportRegistry();
        registry.rememberClearRoute(new Route("a"), 1000);

        assertTrue(registry.routeKnownClear(new Route("a"), 1000));
        assertTrue(registry.routeKnownClear(new Route("a"), 1000 + TEN_MINUTES - 1));
        assertFalse(registry.routeKnownClear(new Route("a"), 1000 + TEN_MINUTES),
                "a clear answer has to run out, or a route stays approved forever");
        // And having expired, it stays forgotten rather than coming back.
        assertFalse(registry.routeKnownClear(new Route("a"), 1000));
    }

    @Test
    void routesAreRememberedByValueNotByIdentity() {
        // The real key is built fresh for every departure, so an equal key -
        // not the same object - has to find the earlier answer.
        AirportRegistry registry = new AirportRegistry();
        registry.rememberClearRoute(List.of(new Route("a"), new Route("b")), 0);
        assertTrue(registry.routeKnownClear(List.of(new Route("a"), new Route("b")), 1));
        assertFalse(registry.routeKnownClear(List.of(new Route("b"), new Route("a")), 1));
    }

    @Test
    void aFullMemoryMakesRoomInsteadOfGrowing() {
        AirportRegistry registry = new AirportRegistry();
        // Fill it well past its limit with routes that are all still live.
        for (int i = 0; i < 5000; i++) registry.rememberClearRoute(new Route("r" + i), 0);

        // The newest is always kept - it is the one somebody just flew.
        assertTrue(registry.routeKnownClear(new Route("r4999"), 1));
        int kept = 0;
        for (int i = 0; i < 5000; i++) if (registry.routeKnownClear(new Route("r" + i), 1)) kept++;
        assertTrue(kept <= 1024, "kept " + kept + " routes - the memory is meant to be bounded");
    }
}
