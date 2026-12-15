package com.skyport.logic;

/**
 * Has an aircraft on the ground stopped getting anywhere?
 *
 * Taxiing is the one phase where an aircraft holds chunks open without any
 * guarantee it will ever stop doing so. In the air a leg ends; at a gate the
 * aircraft releases its chunks and sleeps. But an aircraft that cannot reach
 * its next taxi node - a node drawn inside a wall, a craft wedged on a
 * corner, a hold line it never gets cleared past - sits there taxiing
 * forever, and every one of those hours its bubble keeps the machinery
 * around it ticking. One did exactly that for most of a day on a live
 * server before anybody noticed.
 *
 * So progress is measured rather than assumed. The aircraft is "stalled"
 * once it has gone a set length of time without moving a few blocks from
 * where it last made progress, with nobody nearby. Someone turning up
 * clears it straight away: an attended aircraft is somebody's to sort out,
 * and the chunks are loaded by them anyway.
 *
 * Plain arithmetic on purpose, so it can be tested without a world.
 */
public final class GroundStall {

    /** Moving further than this from the last point of progress counts as
     *  getting somewhere. Small enough that a slow taxi still registers,
     *  large enough that rocking on the spot does not. */
    public static final double PROGRESS_BLOCKS = 4.0;

    private double anchorX;
    private double anchorZ;
    /** When progress was last made, in game ticks; negative until the first
     *  update gives it somewhere to start from. */
    private long anchorTime = -1;
    private boolean stalled;

    /**
     * Feed in where the aircraft is now.
     *
     * @param attended   a player is near enough to count as looking after it
     * @param limitTicks how long without progress counts as stalled; zero or
     *                   less turns the check off entirely
     * @return whether the aircraft is stalled after this update
     */
    public boolean update(double x, double z, long now, boolean attended, long limitTicks) {
        if (limitTicks <= 0 || attended) {
            restartFrom(x, z, now);
            return false;
        }
        if (anchorTime < 0) {
            restartFrom(x, z, now);
            return false;
        }
        double dx = x - anchorX;
        double dz = z - anchorZ;
        if (dx * dx + dz * dz > PROGRESS_BLOCKS * PROGRESS_BLOCKS) {
            restartFrom(x, z, now);
            return false;
        }
        if (now - anchorTime >= limitTicks) stalled = true;
        return stalled;
    }

    /** Forget everything - a new phase of flight, or the aircraft left the
     *  ground. The next update starts the clock again. */
    public void reset() {
        anchorTime = -1;
        stalled = false;
    }

    public boolean stalled() {
        return stalled;
    }

    private void restartFrom(double x, double z, long now) {
        anchorX = x;
        anchorZ = z;
        anchorTime = now;
        stalled = false;
    }
}
