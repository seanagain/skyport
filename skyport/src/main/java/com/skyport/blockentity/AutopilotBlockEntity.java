package com.skyport.blockentity;

import com.skyport.Skyport;
import com.skyport.SkyportConfig;
import com.skyport.data.AirportLayout;
import com.skyport.data.CraftType;
import com.skyport.data.AirportRegistry;
import com.skyport.data.AirportSummary;
import com.skyport.data.FlightSchedule;
import com.skyport.data.ScheduleEntry;
import com.skyport.data.TrafficReport;
import com.skyport.data.VorBeacon;
import com.skyport.data.Waypoint;
import com.skyport.network.OpenAutopilotPayload;
import com.skyport.registry.ModBlockEntities;
import com.skyport.logic.FuelBurn;
import com.skyport.logic.GroundNetwork;
import com.skyport.logic.GroundStall;
import com.skyport.logic.UnattendedPolicy;
import com.skyport.world.FleetWake;
import com.skyport.world.FlightChunkLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.neoforged.neoforge.network.PacketDistributor;
import net.minecraft.world.phys.Vec3;

import com.skyport.block.AutopilotBlock;
import dev.ryanhcode.sable.api.block.BlockEntitySubLevelActor;
import dev.ryanhcode.sable.api.physics.PhysicsPipeline;
import dev.ryanhcode.sable.api.physics.handle.RigidBodyHandle;
import dev.ryanhcode.sable.api.physics.mass.MassData;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import dev.ryanhcode.sable.sublevel.system.SubLevelPhysicsSystem;
import net.minecraft.core.Direction;
import org.joml.Quaterniondc;
import org.joml.Vector3d;
import org.joml.Vector3dc;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Backs one Autopilot block: the flight state machine, and the thing that
 * actually flies the aircraft.
 *
 * It runs from two places, which is worth knowing before changing anything
 * in here. While mounted on an assembled craft, Sable calls
 * {@link #sable$physicsTick} and hands over the craft's rigid body, and that
 * drives everything - at the physics rate, which is NOT the 20/s game tick,
 * so anything time-based must use game time rather than counting calls.
 * While the block is sitting loose in the world with no craft,
 * {@link #serverTick} drives the same logic against a simulated position
 * instead, which stays useful for testing a layout without building a plane.
 *
 * Steering is by velocity and angular-velocity correction rather than by
 * setting the transform: Sable is running a real rigid-body simulation, and
 * overwriting its state each tick would fight it and discard collisions.
 *
 * Routes differ by craft type. A plane taxis, rolls, climbs out on the
 * runway heading, joins a pattern and flies an approach; a helicopter or
 * airship goes up, across and down onto a pad. Engaging checks where the
 * aircraft is: on the ground away from any drawn infrastructure it refuses
 * and says where to tow it, and mid-air it picks up from the climb.
 */
public class AutopilotBlockEntity extends BlockEntity implements BlockEntitySubLevelActor, com.skyport.data.Lockable {

    private final com.skyport.data.BlockLock lock = new com.skyport.data.BlockLock();

    @Override
    public com.skyport.data.BlockLock skyportLock() {
        return lock;
    }

    public enum FlightState {
        IDLE, PUSHBACK, TAXI_OUT, TAKEOFF_ROLL, CLIMB, CRUISE, HOLDING, APPROACH, TAXI_IN, WAITING,
        /** Rotorcraft and airships: straight up from the pad, and straight
         *  down onto the one at the far end. */
        VERTICAL_CLIMB, VERTICAL_DESCENT,
        /** Rotorcraft equivalent of the holding pattern: stop and wait for
         *  the pad to clear. */
        HOVERING;

        /**
         * Is the aircraft off the ground?
         *
         * Taxiing counts as on the ground even though the autopilot is very
         * much running: what this distinguishes is whether a change of
         * destination means turning around in the air or simply departing
         * somewhere else when it gets to the runway.
         */
        public boolean airborne() {
            return this == CLIMB || this == CRUISE || this == HOLDING || this == APPROACH
                    || this == VERTICAL_CLIMB || this == VERTICAL_DESCENT || this == HOVERING;
        }

        /**
         * Has this aircraft booked something at the airport it is flying to?
         *
         * Holding, approaching, hovering over a pad and descending onto one
         * all mean a slot or a pad is reserved in that airport's name. Give a
         * schedule like that a new destination and the booking is never used
         * and never given back, and everything behind it queues for an
         * aircraft that left - which is the bug this answers.
         *
         * Cruising and climbing have booked nothing yet: clearance is asked
         * for on arrival, so a reroute before then costs nobody anything.
         */
        public boolean holdsDestinationBooking() {
            return this == HOLDING || this == APPROACH || this == HOVERING
                    || this == VERTICAL_DESCENT;
        }
    }

    /** How near a player counts as "boarded" for WaitCondition.PLAYER. */
    private static final double BOARDING_RADIUS = 8.0;

    private static final double SIMULATED_SPEED_BLOCKS_PER_TICK = 0.5; // ~10 blocks/sec
    private static final double ARRIVAL_RADIUS = 1.0;
    private static final int TELEMETRY_INTERVAL_TICKS = 20; // once a second

    // Cruise altitude is per-schedule (FlightSchedule#cruiseAltitude); CLIMB
    // flies a locked heading at a fixed angle until it gets there.
    /**
     * How far to either side of a gate/runway/taxiway line still counts as
     * "parked there" - a buffer along the line, not a radius around its
     * drawn nodes, since the plane joins the nearest point ON the line (see
     * {@link #nearestPointOnGroundPath}) rather than needing to sit on a node.
     */
    private static final double GROUND_PATH_RADIUS = 8.0;

    /** Steepest climb/descent the autopilot will command, in degrees. Applied
     *  as a cap on the vertical component of each move, so a plane pitches up
     *  to leave the runway and noses down on final rather than teleporting
     *  vertically. */
    private static final double MAX_PITCH_DEGREES = 30.0;
    private static final double MAX_PITCH_TANGENT = Math.tan(Math.toRadians(MAX_PITCH_DEGREES));

    // --- real-craft steering (see steerCraftTowards) ---
    // Airborne speed is per-schedule (FlightSchedule#cruiseSpeed) rather than
    // a constant - how fast is worth flying depends on the route.
    /** Taxi speed - slower, so the craft actually settles on tightly spaced
     *  ground waypoints instead of sailing past them and turning back. */
    private static final double CRAFT_TAXI_SPEED = 4.0;
    /** Pushback, as a fraction of the airport's taxi speed. Reversing should
     *  read as deliberate rather than brisk whatever the field is set to. */
    private static final double PUSHBACK_SPEED_FRACTION = 0.75;
    /** Rotation speed, reached by half the runway's length. */
    private static final double CRAFT_TAKEOFF_SPEED = 14.0;

    /**
     * How much of the runway the takeoff roll uses to build speed.
     *
     * Was half. Accelerating to cruise rather than to the old minimum
     * flying speed needs more room, and using three quarters of the strip
     * is also what makes a departure read as a takeoff roll rather than a
     * short dash and a hop.
     */
    private static final double TAKEOFF_ROLL_FRACTION = 0.75;

    /**
     * The point on the runway where the aircraft rotates regardless.
     *
     * Rotation is normally decided by actual speed, which is the honest
     * test. This is the backstop for a craft that cannot reach it: the far
     * end of the runway is coming either way, and a sluggish climb beats
     * running off the end still accelerating.
     */
    private static final double TAKEOFF_ROTATE_LATEST = 0.9;
    /** Climb-out angle. Shallower than the 30-degree structural cap because
     *  a departure that steep looks like a rocket, not a plane. */
    private static final double CLIMB_PITCH_DEGREES = 20.0;
    /** Start turning into the holding pattern this far out, so the plane
     *  banks into it rather than reaching the entry point and pivoting. */
    private static final double HOLDING_ENTRY_LEAD_BLOCKS = 20.0;
    /** Fraction of the velocity error corrected per physics tick. Low on
     *  purpose: a heavy contraption yanked to a new velocity looks wrong. */
    private static final double CRAFT_STEER_GAIN = 0.25;
    /** One server tick. The steering gains were tuned per physics step, so
     *  this is what they are re-scaled against when a step runs long. */
    private static final double NOMINAL_STEP_SECONDS = 0.05;
    /** Slows the craft as it closes on a waypoint so it settles rather than
     *  overshooting - speed is capped at distance * this. */
    private static final double CRAFT_APPROACH_GAIN = 0.6;
    /** How sharply a taxiing aircraft sheds speed on the way onto a stand.
     *  Gentler than the airborne figure, and measured against the distance
     *  still to go rather than to the node, so the run-down finishes as it
     *  arrives instead of being cut off by the parking brake. */
    private static final double GROUND_PARKING_GAIN = 0.35;

    /** The last of it: a slow walk over the final couple of blocks. Without
     *  a floor the run-down approaches the stand asymptotically and takes
     *  forever to close the last stretch. */
    private static final double PARKING_CREEP_SPEED = 0.5;

    /** Planes are big; "arrived" has to be looser than for a point. */
    private static final double CRAFT_ARRIVAL_RADIUS = 6.0;

    /**
     * How many points the final leg is broken into for the descent.
     *
     * The autopilot tracks whatever waypoint is next and lets altitude
     * follow, so a two-point final leg is a single instruction to be much
     * lower by the far end - which an aircraft obeys by arriving high and
     * dropping. Eight steps is enough to read as a slope without filling the
     * path with points the turn logic then has to anticipate around.
     */
    private static final int GLIDE_SLOPE_STEPS = 8;

    /**
     * How close counts as reaching a waypoint while taxiing.
     *
     * Much tighter than the airborne figure, because on the ground the drawn
     * line IS the instruction - a taxiway is a painted route, not a
     * suggestion. At the airborne radius an aircraft could call a node
     * reached from six blocks away and set off for the next one, so it cut
     * every corner and tracked visibly off the pavement. Airborne that same
     * slack is what stops a plane pivoting around each point.
     */
    private static final double GROUND_ARRIVAL_RADIUS = 4.0;

    /**
     * How close counts as parked, at the stand specifically.
     *
     * Tighter than a taxiway node and safe to be, because the stand is the
     * last waypoint of the route and the aircraft decelerates into its last
     * waypoint. It closes on the gate rather than barrelling at it, so a
     * small sphere is something it settles into instead of overshooting.
     */
    private static final double GROUND_PARKING_RADIUS = 2.5;

    /**
     * How close to the stand the parking offset stops being recomputed.
     *
     * Comfortably further out than any plausible offset between the
     * Autopilot block and the craft's centre, so the live version is still
     * stable when it is frozen - but close enough in that the aircraft is
     * nearly straight on the stand by then, so the heading it freezes at is
     * the heading it parks on.
     */
    private static final double PARKING_FREEZE_DISTANCE = 12.0;
    /** How hard the craft turns toward its heading, and the ceiling on how
     *  fast it may rotate (radians/second) - a contraption spinning to face a
     *  new waypoint instantly looks wrong. */
    private static final double TURN_GAIN = 1.5;
    /**
     * Yaw gain while taxiing, well below the airborne one.
     *
     * Airborne, a craft turns against nothing and a stiff gain just turns
     * it. On the ground it is swinging a heavy contraption against friction,
     * where the same gain builds command until the craft breaks grip and
     * slews past the heading - then does it again the other way.
     */
    private static final double GROUND_YAW_GAIN = 0.6;

    /** The gate this parking offset was measured for, and the offset itself -
     *  frozen so the aim point cannot orbit the stand. See aimPointFor. */
    @org.jetbrains.annotations.Nullable
    private transient BlockPos parkingAimFor;
    @org.jetbrains.annotations.Nullable
    private transient Vec3 parkingAimOffset;

    /** Heading error small enough to leave alone, about two degrees. Without
     *  a deadzone there is no error too small to correct, so a craft already
     *  on its heading is nudged either side of it indefinitely. */
    private static final double YAW_DEADZONE_RADIANS = Math.toRadians(2);

    private static final double MAX_TURN_RATE_RAD_PER_SEC = 0.9;
    /** Fraction of the rotation error corrected per tick; damped so the craft
     *  settles on a heading instead of oscillating around it. */
    private static final double TURN_DAMPING = 0.3;
    /** Levelling on the ground is firmer: wheel contact keeps feeding roll
     *  back in, so a gentle correction loses to it. */
    private static final double GROUND_LEVEL_GAIN = 3.0;
    private static final double GROUND_TURN_DAMPING = 0.5;
    /** How much bank to carry per radian of heading error, and the ceiling on
     *  it - about 18 degrees, a gentle airliner bank rather than aerobatics. */
    private static final double BANK_PER_YAW_ERROR = 0.8;
    private static final double MAX_BANK_RADIANS = Math.toRadians(18);
    /** Throttle floor when pointing the wrong way - see alignmentFactor. */
    private static final double MIN_MISALIGNED_THROTTLE = 0.15;
    /** Hold on the centreline before rolling: at least this long, until
     *  aligned, and never longer than the cap. */
    private static final int TAKEOFF_MIN_HOLD_TICKS = 20;
    private static final int TAKEOFF_MAX_HOLD_TICKS = 100;
    private static final double TAKEOFF_ALIGNMENT_THRESHOLD = 0.98;
    /** Seconds of travel before a turn point to start cutting the corner. */
    private static final double TURN_ANTICIPATION_SECONDS = 1.5;
    /** Never cut more than this fraction of the leg being flown - see
     *  turnAnticipationRadius. */
    private static final double MAX_CORNER_CUT = 0.3;
    /** Speed in the pattern and on approach. Slow enough to actually track
     *  the drawn lines instead of overshooting and correcting back. */
    private static final double CRAFT_PATTERN_SPEED = 20.0;
    /** Vertical rate for rotorcraft and airships, up and down. */
    private static final double CRAFT_VERTICAL_SPEED = 8.0;
    /** How far a helicopter tips its nose down to move forward in the cruise.
     *  A blimp gets its lift from buoyancy and stays level. */
    private static final double HELI_CRUISE_PITCH_DEGREES = 8.0;
    /** How far to one side of a busy pad to wait. Off to the side rather
     *  than overhead, so the aircraft leaving can climb straight out. */
    private static final int HOVER_STANDOFF_BLOCKS = 24;
    private static final int HOVER_RECHECK_INTERVAL_TICKS = 20;
    /** How far back from the hold line to wait, so the junction stays clear
     *  for anything that needs to pass. */
    private static final int HOLD_LINE_STANDOFF_BLOCKS = 8;
    /** Fallback reach when the craft's own bounds are not available - about
     *  a small aircraft's half-length. */
    private static final double DEFAULT_CRAFT_REACH = 6.0;

    /** A little further than the tail before the taxiway is handed back, so
     *  "clear" means clear rather than exactly level with the line. */
    private static final double HOLD_LINE_CLEARED_MARGIN = 2.0;

    /** How the route is sampled for terrain, and how much air to insist on
     *  above the highest ground found. */
    /** Tighter than it was: a one-block-wide line sampled every 32 blocks
     *  reliably finds a mountain range, and reliably threads straight
     *  between floating islands. */
    private static final int TERRAIN_SCAN_SPACING = 12;
    private static final int TERRAIN_SCAN_MAX_SAMPLES = 256;
    /** Chunks the scan may generate before it settles for reading whatever
     *  is already loaded. Generating one costs tens of milliseconds and this
     *  runs on the server thread with a player waiting. */
    private static final int TERRAIN_SCAN_MAX_GENERATED_CHUNKS = 64;
    private static final int TERRAIN_CLEARANCE_BLOCKS = 20;
    /** How often to repeat a "this airport is missing something" warning
     *  while an aircraft holds waiting for the player to fix it. */
    private static final int MISSING_FACILITY_REPEAT_TICKS = 200;
    /** How far a vertical craft may drift off the pad before the autopilot
     *  starts pulling it back. Wide enough that a craft making its own thrust
     *  is not corrected every tick, narrow enough to still land on the pad. */
    private static final double VERTICAL_DRIFT_DEADBAND_BLOCKS = 1.5;
    /** Sideways authority once outside the deadband, as a fraction of normal.
     *  Gentle on purpose: the craft is nudged back over a few seconds rather
     *  than snapped, which is what made the descent judder. */
    private static final double VERTICAL_SIDEWAYS_GAIN_SCALE = 0.35;
    /** Beyond this the craft is not drifting, it is off course, and gets the
     *  full correction it needs to actually get back over the pad. */
    private static final double VERTICAL_FULL_AUTHORITY_BLOCKS = 5.0;
    /** How often to re-check power and burn fuel. One second. */
    private static final int POWER_CHECK_INTERVAL_TICKS = 20;
    /** The arrival chime: two note-block bells a fourth apart, high then low,
     *  which is roughly what a cabin seatbelt sign sounds like. */
    private static final float CHIME_VOLUME = 1.0f;
    private static final float CHIME_HIGH_PITCH = 1.335f;
    private static final float CHIME_LOW_PITCH = 1.0f;
    /** Long enough to read as two notes rather than a chord. */
    private static final int CHIME_GAP_TICKS = 7;
    /** Most world time one fuel check may charge for. A craft that has been
     *  unloaded for an hour was not flying for that hour, and should not be
     *  billed as though it were. */
    private static final long MAX_FUEL_CATCHUP_TICKS = 100;
    /** How many unsuccessful laps between "still waiting" reports. */
    private static final int HOLDING_REPORT_EVERY_LAPS = 2;
    /** How often to move the force-loaded bubble; every tick would churn. */
    private static final int CHUNK_FOLLOW_INTERVAL_TICKS = 20;
    /** Traffic within this horizontal distance and altitude band counts as a
     *  conflict; the giving-way plane climbs by the altitude figure. */
    private static final double SEPARATION_RADIUS = 96.0;
    private static final int SEPARATION_ALTITUDE = 24;
    private static final int SEPARATION_CHECK_INTERVAL_TICKS = 10;
    /** How far above the terrain still counts as "on the ground" rather than airborne. */
    private static final int GROUND_HEIGHT_TOLERANCE = 6;

    // The itinerary, and which stop we're currently flying to. The
    // destination airport/gate are read off the current entry rather than
    // stored separately, so there's one source of truth.
    private FlightSchedule schedule = new FlightSchedule();
    private int scheduleIndex = 0;
    /** Game time this WAITING hold ends. -1 until the hold actually starts,
     *  so it is set from a real ServerLevel rather than guessed at. */
    private long waitUntilGameTime = -1;

    @org.jetbrains.annotations.Nullable
    private UUID controllingPlayerId;
    // Which airport this plane taxied out from, for TAXI_OUT/TAKEOFF_ROLL to
    // use that airport's own runway rather than the destination's. Found by
    // ground-proximity at engage() time (see findGroundOrigin), not stored -
    // same reasoning as simulatedPosition below: a prototype flight detail,
    // not worth persisting across a server restart.
    @org.jetbrains.annotations.Nullable
    private UUID originAirportId;
    // Where the plane first turns onto the ground network, so it doesn't have
    // to be parked exactly on a drawn node. Same non-persisted reasoning as
    // simulatedPosition below.
    @org.jetbrains.annotations.Nullable
    private BlockPos joinPoint;
    /** Where the takeoff roll began, to measure how far down the runway the
     *  plane has got. Transient, like the rest of the in-flight values. */
    @org.jetbrains.annotations.Nullable
    private Vec3 takeoffStart;
    /** Ticks spent lined up on the centreline before the roll begins. */
    private int takeoffHoldTicks = 0;
    /** Heading held throughout the climb, fixed at rotation. */
    @org.jetbrains.annotations.Nullable
    private Vec3 climbHeadingLocked;
    /** Stable identity for runway clearances; see planeId(). */
    @org.jetbrains.annotations.Nullable
    private UUID planeId;
    /** Whether the waypoint being steered to is one to stop at, rather than
     *  a turn point to carry speed through. */
    private boolean steeringToLastWaypoint = true;
    /** Length of the last physics step, in seconds. Held between the tick
     *  callback and the steering code, which needs it to stay lag-neutral. */
    private double physicsStepSeconds = NOMINAL_STEP_SECONDS;
    /** The waypoint the distance below belongs to. Compared by value so that
     *  every way of changing target - arriving, cutting a corner, changing
     *  state - resets the memory, rather than only the ones we remembered. */
    private BlockPos lastWaypointTarget;
    /** Distance to the current waypoint on the previous steering pass, for
     *  spotting one that was flown straight past - see steerCraftTowards. */
    private double lastWaypointDistance = Double.MAX_VALUE;
    /** Chunks this plane is currently force-loading. Transient, and the
     *  tickets themselves are made to match: NeoForge would otherwise restore
     *  them on the next boot with nothing left that knows to release them.
     *  See FlightChunkLoader#dropRestoredTickets. */
    private final transient Set<ChunkPos> heldChunks = new HashSet<>();
    /** Whether a taxiing aircraft has stopped getting anywhere - see
     *  GroundStall and the chunk-follow step in runFlightLogic. */
    private final transient GroundStall groundStall = new GroundStall();
    /** Extra altitude currently being flown to stay clear of other traffic. */
    private transient int currentSeparationOffset = 0;
    /** Whether this plane has been cleared past the hold point for the leg
     *  it is currently flying. Reset per leg, not persisted. */
    private transient boolean clearedPastHoldShort = false;
    /** Laps flown waiting for clearance, for the periodic status report. */
    private transient int holdingLaps = 0;
    /** Containers found on this craft, located once per stop. Cleared when
     *  it leaves, since a rebuilt aircraft may have different holds. */
    @org.jetbrains.annotations.Nullable
    private transient java.util.List<BlockPos> cargoContainers;
    /** Containers to draw fuel from, located once and remembered - same
     *  reasoning as cargoContainers. */
    private transient java.util.List<BlockPos> fuelContainers;
    /** Fuel left in the currently-burning item, in reference-speed ticks -
     *  it drains faster than one per tick when flying fast. Persisted, or
     *  reloading would refund whatever was already lit. */
    private double fuelReserve;
    /** Game time of the last power check, to keep the cadence honest
     *  regardless of how often this gets called. */
    private long lastPowerCheckGameTime;
    /** Game time the answering chime note is due, or 0 for none. */
    private long chimeSecondNoteAt;
    /** Cached answer from the last power check, so the steering code can ask
     *  every tick without paying for a container sweep every tick. */
    private boolean hasPowerNow = true;
    /** The pad this aircraft is parked on, so it can be released on takeoff. */
    @org.jetbrains.annotations.Nullable
    private transient UUID occupiedPadAirport;
    @org.jetbrains.annotations.Nullable
    private transient String occupiedPadName;
    /** Route for the current phase; see path(). */
    @org.jetbrains.annotations.Nullable
    private transient List<BlockPos> cachedPath;

    private FlightState state = FlightState.IDLE;
    private int currentWaypointIndex = 0;
    // Which holding-pattern point CRUISE picked as the nearest entry - HOLDING
    // starts its lap there instead of always at index 0. -1 = "not picked yet".
    private int holdingEntryIndex = -1;
    // Set only for the duration of a sable$physicsTick callback - its
    // presence is what switches applyMotionTowards from simulating to
    // actually flying.
    @org.jetbrains.annotations.Nullable
    private transient RigidBodyHandle activeBody;
    // Kept between callbacks so engage() can read the craft's real position
    // rather than approximating it from the player's.
    @org.jetbrains.annotations.Nullable
    private transient ServerSubLevel activeSubLevel;
    // Not Long.MIN_VALUE: `gameTime - this` would overflow to a negative
    // number and make the "was I physics-ticked recently" check below always
    // true, silently disabling the simulated path.
    private long lastPhysicsTickGameTime = -1000;

    /** The craft's position: real when assembled, phantom when this block is
     *  just sitting in the world (which is still useful for testing a layout
     *  without building a plane). */
    @org.jetbrains.annotations.Nullable
    private Vec3 simulatedPosition;
    // Current climb/descent angle, capped at MAX_PITCH_DEGREES. Reported in
    // telemetry; this is the value a real contraption's rotation would be
    // driven from once movement is wired up.
    private float pitchDegrees = 0;

    /**
     * Game ticks this aircraft has run its flight logic on - one per tick,
     * however many times that tick called it.
     *
     * runFlightLogic is driven by sable$physicsTick, which fires once per
     * physics SUBSTEP, and Sable's default is two substeps a tick. Counting
     * calls meant every interval below ran at whatever rate the substep
     * setting happened to be: on the default, the pushback timeout and the
     * wait behind a parked aircraft were half as long as written, the
     * unattended allowance drained twice as fast, and the roster, heartbeat
     * and chunk bubble were all redone twice a tick for nothing. Counting
     * ticks makes every constant here mean what it says on any setting.
     */
    private int tickCounter = 0;
    /** Game time of the pass that last advanced tickCounter. Compared for
     *  equality only, so the starting value cannot overflow anything. */
    private transient long lastLogicGameTime = Long.MIN_VALUE;
    /** True on the first runFlightLogic pass of a game tick, false on the
     *  substeps after it. Steering runs on every pass; bookkeeping on this
     *  one only. */
    private transient boolean firstPassThisTick = true;
    /** The chunk the loaded bubble was last centred on - see the chunk-follow
     *  step in runFlightLogic. */
    @org.jetbrains.annotations.Nullable
    private transient ChunkPos followCentre;
    private transient int followRadius = -1;

    /** Once every `ticks` game ticks, on the first pass of the tick - so a
     *  periodic report is said once, not once per physics substep. */
    private boolean every(int ticks) {
        return firstPassThisTick && tickCounter % ticks == 0;
    }

    /**
     * The tick this aircraft entered its current state, for the phases that
     * can wait forever without anything being wrong enough to notice.
     *
     * Not persisted - it exists to catch a stall inside one run, and after a
     * reload the aircraft gets a fresh benefit of the doubt.
     */
    private transient int stateEnteredTick = 0;

    /**
     * How long pushback may take before the aircraft gives up on it.
     *
     * Pushback drives in a straight reverse line toward a junction on the
     * taxiway, which is the one manoeuvre here that does not follow the
     * routing graph - so anything in the way, a stand whose junction sits
     * somewhere the aircraft cannot reverse to, or a node it can never get
     * close enough to, leaves it grinding backwards forever. It had no
     * timeout and no message either, so the failure looked like the mod
     * doing nothing at all rather than like an aircraft stuck against a
     * wall. Twenty seconds is far longer than a real pushback here takes.
     */
    private static final int PUSHBACK_TIMEOUT_TICKS = 400;

    public AutopilotBlockEntity(BlockPos pos, BlockState state) {
        super(ModBlockEntities.AUTOPILOT.get(), pos, state);
    }

    public void openDestinationPicker(ServerPlayer player) {
        if (!(level instanceof ServerLevel serverLevel)) return;

        List<AirportSummary> airports = AirportRegistry.get(serverLevel).all().stream()
                .map(AirportSummary::of)
                .toList();
        // VORs by name, so the stop button cycles them in an order a player
        // can predict rather than whatever order a HashMap happens to keep.
        List<VorBeacon> vors = AirportRegistry.get(serverLevel).allVors().stream()
                .sorted(java.util.Comparator.comparing(VorBeacon::name, String.CASE_INSENSITIVE_ORDER))
                .toList();
        PacketDistributor.sendToPlayer(player, new OpenAutopilotPayload(
                getBlockPos(), airports, vors, schedule, SkyportConfig.powerRequirement));
    }

    /**
     * Where the craft actually is, if this block is mounted on one. Falls
     * back to {@code fallback} for a block placed loose in the world.
     *
     * This is the real fix for the "a million blocks away" reading: mounted
     * on a craft, getBlockPos() is a sub-level-local coordinate, and the
     * sub-level's pose is what maps it back onto the world.
     */
    private BlockPos craftPositionOr(BlockPos fallback) {
        if (activeSubLevel == null || activeSubLevel.isRemoved()) return fallback;
        return BlockPos.containing(activeSubLevel.logicalPose().transformPosition(getBlockPos().getCenter()));
    }

    /**
     * The craft this block is mounted on, asked of the world rather than
     * remembered from a callback.
     *
     * activeSubLevel is only ever assigned by sable$tick and
     * sable$physicsTick, and both of those return immediately while the
     * autopilot is IDLE. So on a parked aircraft - which is every aircraft at
     * the moment somebody tries to start it - the cached value is null, and
     * it is transient, so it is null again after every reload.
     *
     * That was survivable while the only way to engage was a player standing
     * on the plane, because their position stood in for the craft's. It is
     * not survivable for redstone or for a computer: both fell back to
     * getBlockPos(), which on a mounted block is a coordinate in Sable's plot
     * grid, twenty million blocks from the runway. The refusal that produced
     * - "not parked on a taxiway or at a gate" - was true of the position it
     * was given and useless to the player reading it.
     *
     * The container knows which plot a chunk belongs to whether or not
     * anything has ticked, so ask it.
     */
    @org.jetbrains.annotations.Nullable
    private dev.ryanhcode.sable.sublevel.SubLevel mountedSubLevel(ServerLevel serverLevel) {
        if (activeSubLevel != null && !activeSubLevel.isRemoved()) return activeSubLevel;
        SubLevelContainer container = SubLevelContainer.getContainer(serverLevel);
        if (container == null) return null;
        dev.ryanhcode.sable.sublevel.plot.LevelPlot plot =
                container.getPlot(new ChunkPos(getBlockPos()));
        if (plot == null) return null;
        dev.ryanhcode.sable.sublevel.SubLevel subLevel = plot.getSubLevel();
        return subLevel == null || subLevel.isRemoved() ? null : subLevel;
    }

    /**
     * Where the craft actually is, resolving it from the world if nothing has
     * ticked yet. The fallback is for a block genuinely sitting loose, where
     * its own coordinates are the honest answer.
     */
    private BlockPos craftPositionOr(ServerLevel serverLevel, BlockPos fallback) {
        dev.ryanhcode.sable.sublevel.SubLevel subLevel = mountedSubLevel(serverLevel);
        if (subLevel == null) return fallback;
        return BlockPos.containing(subLevel.logicalPose().transformPosition(getBlockPos().getCenter()));
    }

    @org.jetbrains.annotations.Nullable
    private ScheduleEntry currentEntry() {
        if (scheduleIndex < 0 || scheduleIndex >= schedule.entries().size()) return null;
        return schedule.entries().get(scheduleIndex);
    }

    @org.jetbrains.annotations.Nullable
    private UUID destinationAirportId() {
        ScheduleEntry entry = destinationEntry();
        return entry == null ? null : entry.airportId();
    }

    @org.jetbrains.annotations.Nullable
    private String destinationGateName() {
        ScheduleEntry entry = destinationEntry();
        return entry == null ? null : entry.gateName();
    }

    /**
     * The airport stop this leg is flying to.
     *
     * The same entry as currentEntry on an ordinary leg. On a leg routed over
     * VORs, currentEntry is the VOR being flown toward and this is the airport
     * past it - and nearly everything that asks about "the destination"
     * (clearances, the approach, the pattern, where to taxi) means the
     * airport, never the VOR, so that is what destinationAirportId answers.
     */
    @org.jetbrains.annotations.Nullable
    private ScheduleEntry destinationEntry() {
        int index = schedule.destinationIndexFrom(scheduleIndex);
        return index < 0 ? null : schedule.entries().get(index);
    }

    /** How the pass over the VOR currently being flown toward is going.
     *  Transient: after a reload the pass is simply measured again from
     *  wherever the aircraft now is. */
    private final com.skyport.logic.VorPassage vorPassage = new com.skyport.logic.VorPassage();

    /** Which VOR vorPassage is measuring, so a change of target starts afresh. */
    @org.jetbrains.annotations.Nullable
    private UUID vorPassageFor;

    /**
     * Fly toward the VOR this leg is routed over, if it is routed over one.
     *
     * Aimed at the beacon's x and z at cruise altitude. A VOR is a point on
     * the map to route by; its block stands on the ground, and flying to the
     * block's own height would dive the aircraft at it.
     *
     * @return true if a VOR was flown toward this tick, in which case the rest
     *         of the cruise - the pattern, the pad - waits until it is passed
     */
    private boolean flyOverPendingVor(ServerLevel serverLevel) {
        ScheduleEntry entry = currentEntry();
        if (entry == null || !entry.isVor()) return false;

        VorBeacon vor = findVor(serverLevel, entry.vorId());
        if (vor == null) {
            // Broken, or in another dimension. Skipped rather than fatal: the
            // airport past it is still there, and an aircraft falling out of
            // its cruise because a waypoint vanished is far worse than one
            // taking a straighter line.
            note("A VOR on this route no longer exists - skipping it.");
            passVor();
            return true;
        }

        if (!entry.vorId().equals(vorPassageFor)) {
            vorPassage.reset();
            vorPassageFor = entry.vorId();
        }

        BlockPos overhead = new BlockPos(vor.pos().getX(), cruiseAltitude(), vor.pos().getZ());
        // Flown through, not stopped at - the same reasoning as the pattern
        // entry in the cruise.
        steeringToLastWaypoint = false;
        applyMotionTowards(overhead);

        double distance = horizontalDistance(overhead, BlockPos.containing(simulatedPosition));
        if (vorPassage.update(distance, serverLevel.getGameTime())) {
            note("Passing " + vor.name() + ".");
            passVor();
        }
        return true;
    }

    /**
     * Move on past a VOR to whatever the schedule has next.
     *
     * The pattern entry is forgotten here, and that is most of the point. It
     * is chosen lazily, as the pattern point nearest the aircraft when it is
     * first needed - so left over from before, it was picked back at the
     * departure airport, and a VOR placed to line arrivals up with the
     * pattern would change nothing at all.
     */
    private void passVor() {
        int next = schedule.nextIndex(scheduleIndex);
        if (next >= 0) scheduleIndex = next;
        vorPassage.reset();
        vorPassageFor = null;
        holdingEntryIndex = -1;
        setChanged();
    }

    /** A VOR by id, if it still exists and is in this aircraft's dimension. */
    @org.jetbrains.annotations.Nullable
    private VorBeacon findVor(ServerLevel serverLevel, @org.jetbrains.annotations.Nullable UUID vorId) {
        String dimension = serverLevel.dimension().location().toString();
        return AirportRegistry.get(serverLevel).vorById(vorId)
                .filter(vor -> vor.dimension().equals(dimension))
                .orElse(null);
    }

    /**
     * Every VOR between here and this leg's airport, in the order they will be
     * flown over.
     */
    private List<VorBeacon> vorsAhead(ServerLevel serverLevel) {
        List<VorBeacon> ahead = new ArrayList<>();
        int destination = schedule.destinationIndexFrom(scheduleIndex);
        int index = scheduleIndex;
        for (int step = 0; destination >= 0 && index >= 0 && index != destination
                && step < schedule.entries().size(); step++) {
            ScheduleEntry stop = schedule.entries().get(index);
            VorBeacon vor = stop.isVor() ? findVor(serverLevel, stop.vorId()) : null;
            if (vor != null) ahead.add(vor);
            index = schedule.nextIndex(index);
        }
        return ahead;
    }

    /** Where those VORs are - for checking a routed leg along the path it will
     *  actually take. */
    private List<BlockPos> vorPositionsAhead(ServerLevel serverLevel) {
        return vorsAhead(serverLevel).stream().map(VorBeacon::pos).toList();
    }

    private static String vorNames(List<VorBeacon> vors) {
        return vors.stream().map(VorBeacon::name).collect(java.util.stream.Collectors.joining(", "));
    }

    /**
     * Point this stop at a different gate, permanently.
     *
     * Written back into the schedule rather than just used for this landing,
     * so a renamed gate is corrected once instead of being rediscovered
     * every time the aircraft comes round the loop - and so the Autopilot
     * screen shows where it is actually going.
     */
    private void retargetGate(String gateName) {
        int index = schedule.destinationIndexFrom(scheduleIndex);
        if (index < 0) return;
        ScheduleEntry entry = schedule.entries().get(index);
        schedule.entries().set(index, new ScheduleEntry(
                entry.airportId(), gateName, entry.condition(), entry.waitSeconds()));
        setChanged();
    }

    /**
     * Store a route - see SaveSchedulePayload, and the two peripherals.
     *
     * On an idle aircraft this is what it has always been: keep the route,
     * fly it later. On one already flying it is a reroute, and that is a
     * different thing with an obligation attached.
     *
     * An aircraft that is holding or on approach has booked a runway slot or
     * a helipad in the name of the airport it is going to. Sending it
     * somewhere else used to swap the schedule and walk away, leaving that
     * booking held forever by an aircraft that had left - so everything
     * behind it queued for a ghost. Giving it back has to happen BEFORE the
     * new schedule is stored, because which airport is being released is
     * worked out from the schedule, and after the swap that answer is the
     * new destination rather than the abandoned one.
     *
     * Deliberately not releaseApproach(): that also stops the aircraft
     * advertising itself as traffic, which is right when it lands and wrong
     * here. It is still in the air, and everyone else should still be
     * keeping out of its way.
     */
    public void setSchedule(FlightSchedule newSchedule) {
        UUID abandoned = state == FlightState.IDLE ? null : destinationAirportId();
        boolean rerouting = state != FlightState.IDLE
                && !java.util.Objects.equals(abandoned, destinationOf(newSchedule));

        if (rerouting && state.holdsDestinationBooking()) {
            giveBackDestination(abandoned);
        }

        this.schedule = newSchedule;
        this.scheduleIndex = 0;

        if (rerouting) beginRerouteLeg();
        setChanged();
    }

    /** Where a schedule would send the aircraft if it started now - asked of
     *  a schedule this block is not flying yet, which is why it cannot go
     *  through destinationAirportId. */
    @org.jetbrains.annotations.Nullable
    private UUID destinationOf(FlightSchedule candidate) {
        int index = candidate.destinationIndexFrom(0);
        return index < 0 ? null : candidate.entries().get(index).airportId();
    }

    /** Hand back the slot and the pad booked at an airport this aircraft is
     *  no longer going to, while leaving everything the origin owns alone -
     *  it may still be climbing out of it. */
    private void giveBackDestination(@org.jetbrains.annotations.Nullable UUID abandoned) {
        releasePad();
        if (abandoned == null || planeId == null) return;
        ServerLevel serverLevel = level instanceof ServerLevel direct ? direct
                : (activeSubLevel != null && activeSubLevel.getLevel() instanceof ServerLevel parent ? parent : null);
        if (serverLevel == null) return;
        AirportRegistry registry = AirportRegistry.get(serverLevel);
        releaseBothRunways(registry, abandoned);
        registry.releaseTaxiway(abandoned, planeId);
    }

    /**
     * Start the new leg cleanly.
     *
     * Everything here describes progress through a leg that is being
     * abandoned - how far along its waypoints, which way it entered a
     * holding pattern, how many laps it has flown, whether it passed the VOR
     * it was routed over. Carried into the new leg, each one is a lie about a
     * journey that is not happening.
     *
     * An aircraft that had committed to landing goes back to cruising, since
     * the approach it was flying belongs to an airport it is no longer going
     * to. One that was climbing or cruising simply carries on, now pointed
     * somewhere else.
     */
    private void beginRerouteLeg() {
        currentWaypointIndex = 0;
        holdingEntryIndex = -1;
        holdingLaps = 0;
        clearedPastHoldShort = false;
        vorPassage.reset();
        vorPassageFor = null;

        // CRUISE for both kinds. A rotorcraft's descent onto a pad and a
        // plane's approach are different manoeuvres, but the state they both
        // belong back in is the one that means "flying toward a destination
        // and not yet asking to land".
        if (state.holdsDestinationBooking()) setState(FlightState.CRUISE);
        AirportLayout now = destinationAirportId() == null ? null
                : (level instanceof ServerLevel serverLevel
                        ? AirportRegistry.get(serverLevel).byId(destinationAirportId()).orElse(null)
                        : null);
        message(now == null
                ? "Rerouted in flight."
                : "Rerouted in flight - now heading for " + now.displayName() + ".");
    }

    public FlightSchedule schedule() {
        return schedule;
    }

    /** What this aircraft is doing right now. */
    public FlightState flightState() {
        return state;
    }

    /** Flying, taxiing or waiting at a gate - anything but sitting idle. */
    public boolean isEngaged() {
        return state != FlightState.IDLE;
    }

    /**
     * Where the aircraft actually is in the world.
     *
     * Mounted on a craft this is the craft's position, not the block's:
     * getBlockPos() on a mounted block is a plot-local coordinate, and
     * handing that out is what once had aircraft reporting themselves a
     * million blocks from the airport they were sitting at.
     */
    public net.minecraft.core.BlockPos craftPosition() {
        return level instanceof ServerLevel serverLevel
                ? craftPositionOr(serverLevel, getBlockPos())
                : craftPositionOr(getBlockPos());
    }

    /**
     * Every loaded autopilot, by the id its aircraft is known by.
     *
     * The tower's roster is written down and survives an unloaded chunk,
     * which is what makes it useful and also what makes it thin: a position,
     * a callsign and a state, and nothing else. Everything live - the
     * schedule, which stop it is on, which sub-level Sable has it in - exists
     * only on the block entity, and an admin asking about one aircraft has no
     * other way to reach it. Entries leave on setRemoved.
     */
    private static final java.util.Map<UUID, AutopilotBlockEntity> LOADED =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** The autopilot flying this aircraft, if its chunk is loaded. */
    @org.jetbrains.annotations.Nullable
    public static AutopilotBlockEntity loaded(UUID planeId) {
        AutopilotBlockEntity autopilot = LOADED.get(planeId);
        return autopilot == null || autopilot.isRemoved() ? null : autopilot;
    }

    private void rememberLoaded() {
        if (planeId != null) LOADED.put(planeId, this);
    }

    /** Sable's own id for the craft this autopilot is riding on, or null when
     *  it is not on one - a loose block, or a craft nothing has loaded. */
    @org.jetbrains.annotations.Nullable
    public UUID subLevelId() {
        if (level instanceof ServerLevel serverLevel) {
            dev.ryanhcode.sable.sublevel.SubLevel subLevel = mountedSubLevel(serverLevel);
            return subLevel == null ? null : subLevel.getUniqueId();
        }
        return activeSubLevel == null || activeSubLevel.isRemoved() ? null : activeSubLevel.getUniqueId();
    }

    /** Which stop of the schedule it is working on. */
    public int currentStopIndex() {
        return scheduleIndex;
    }

    /** Seconds of unattended running left - see tickUnattendedAllowance. */
    public int unattendedSecondsLeft() {
        return unattendedTicksLeft / 20;
    }

    /** Fuel still lit, in the units FuelBurn counts. Zero when not burning. */
    public double fuelRemaining() {
        return fuelReserve;
    }

    /** The id the tower and the admin command know this aircraft by, or null
     *  if it has never been engaged. */
    @org.jetbrains.annotations.Nullable
    public UUID aircraftId() {
        return planeId;
    }

    /** When Sable last called the actor tick. Separate from the physics one:
     *  a craft whose chunks have gone still gets actor ticks and stops being
     *  stepped, and telling those apart is the difference between "nothing is
     *  running it" and "nothing is simulating it". */
    private long lastActorTickGameTime;

    /** How long since Sable last called the actor tick, in ticks. */
    public long ticksSinceActorTick(long now) {
        return lastActorTickGameTime == 0 ? -1 : now - lastActorTickGameTime;
    }

    /** How long since the rigid body was last stepped, in ticks. */
    public long ticksSincePhysicsTick(long now) {
        return lastPhysicsTickGameTime == 0 ? -1 : now - lastPhysicsTickGameTime;
    }

    /** How many chunks this aircraft is currently holding open. Zero means it
     *  is relying on somebody else to keep its patch of world loaded. */
    public int heldChunkCount() {
        return heldChunks.size();
    }

    /**
     * Start the saved schedule with no player involved - what a redstone
     * pulse does.
     *
     * Position comes from the craft itself here. There's no player standing
     * on it to borrow a position from, which is fine while it's assembled;
     * a loose block with no craft falls back to its own coordinates.
     */
    public void engageFromRedstone(ServerLevel serverLevel) {
        if (state != FlightState.IDLE || !schedule.hasAirportStop()) return;
        this.scheduleIndex = 0;
        this.controllingPlayerId = null;
        engageCurrentLeg(serverLevel, craftPositionOr(serverLevel, getBlockPos()), null);
    }

    /** Which redstone updates are worth acting on - see RedstoneGate. Not
     *  persisted: after a reload the first update reads as a change, which is
     *  what makes a lever left on engage the plane under it. */
    private final com.skyport.logic.RedstoneGate redstone = new com.skyport.logic.RedstoneGate();

    /**
     * A neighbour changed, and this is the signal it leaves us with.
     *
     * Everything about which of these is worth acting on lives in
     * RedstoneGate, including why: an Autopilot next to a block that pokes
     * its neighbours every tick used to re-run the engage - route check,
     * terrain scan, chunk loading and all - twenty times a second, and hang
     * the server for minutes.
     *
     * Powered goes through the cooldown whether or not the signal changed,
     * because both ways of arriving here repeatedly end in the same expensive
     * place. Unpowered only acts on a real change; disengaging an aircraft
     * that is already idle is cheap but it is not free, and there is nothing
     * to be gained by doing it every tick.
     */
    public void onRedstoneChanged(ServerLevel serverLevel, boolean powered) {
        boolean changed = redstone.signalChanged(powered);

        if (!powered) {
            if (changed) disengage();
            return;
        }

        long now = serverLevel.getGameTime();
        if (!redstone.mayEngage(now)) return;
        redstone.engageAttempted(now);
        engageFromRedstone(serverLevel);
    }

    /**
     * Start the saved schedule on behalf of a computer, and say why not.
     *
     * Distinct from the redstone path in two ways that both come from Lua
     * being a caller that can be told things. It reports its refusal as a
     * string rather than silently returning - a script that asked for a
     * flight deserves to know it is out of fuel - and it goes through the
     * SAME cooldown gate as redstone, because the expensive part is the
     * route scan and a lever plus a loop would otherwise get two budgets
     * between them.
     *
     * @return null when the flight started, otherwise why it did not
     */
    public String engageFromComputer(ServerLevel serverLevel) {
        if (state != FlightState.IDLE) return "Already flying - disengage first.";
        if (schedule.isEmpty()) return "No schedule set.";
        if (!schedule.hasAirportStop()) {
            return "Schedule has no airport to land at - VORs are flown over, not stopped at.";
        }
        long now = serverLevel.getGameTime();
        if (!redstone.mayEngage(now)) {
            long wait = com.skyport.logic.RedstoneGate.ENGAGE_RETRY_TICKS - (now - lastComputerEngage);
            return "Engage was attempted too recently - try again in "
                    + Math.max(1, (wait + 19) / 20) + "s.";
        }
        redstone.engageAttempted(now);
        lastComputerEngage = now;
        engageFromRedstone(serverLevel);
        if (state != FlightState.IDLE) return null;
        // The real reason, recorded by whichever check refused it. The
        // fallback should be unreachable - every refusal records one - but a
        // sixth check added later without doing so would otherwise return
        // null and report a flight that never started as a success.
        return engageRefusal != null ? engageRefusal
                : "Could not start the flight, and the autopilot did not say why.";
    }

    /** Only for wording the cooldown refusal above; the gate itself keeps
     *  the authoritative timestamp. */
    private long lastComputerEngage;

    public void engage(FlightSchedule newSchedule, ServerPlayer player) {
        if (newSchedule.isEmpty()) {
            message(player, "Schedule is empty - add at least one stop first.");
            return;
        }
        if (!newSchedule.hasAirportStop()) {
            message(player, "Schedule has no airport to land at - VORs are flown over, not stopped at.");
            return;
        }
        this.schedule = newSchedule;
        this.scheduleIndex = 0;
        this.controllingPlayerId = player.getUUID();
        // Prefer the craft's own position when it's assembled - that's the
        // real answer. The player's position is the fallback for a block
        // sitting loose in the world, where there's no craft to ask.
        engageCurrentLeg(player.serverLevel(),
                craftPositionOr(player.serverLevel(), player.blockPosition()), player);
    }

    /**
     * @param reference where the plane actually is. The player's position on
     *                  the first leg (they're stood on it, and the block's own
     *                  coordinates are unreliable once assembled - see below);
     *                  the plane's own tracked position on later legs, since
     *                  by then it has flown somewhere the player may not be.
     */
    /**
     * Why the last engage attempt did not start a flight.
     *
     * Engaging refuses in five different places and only ever said so out
     * loud - which works for a player stood next to the plane and for nobody
     * else. A redstone engage had no one to tell, and a computer asking for a
     * flight got back a guess at the reason rather than the reason, which is
     * worse than silence: it sent someone to check the fuel on an aircraft
     * whose fuel was fine.
     *
     * Cleared at the start of every attempt, so it always describes the most
     * recent one and never a stale failure from ten minutes ago.
     */
    @org.jetbrains.annotations.Nullable
    private String engageRefusal;

    /** Record why this engage is being refused, and say it the way this
     *  method always did. */
    private void refuse(String reason) {
        engageRefusal = reason;
        message(reason);
    }

    private void refuse(@org.jetbrains.annotations.Nullable ServerPlayer player, String reason) {
        engageRefusal = reason;
        message(player, reason);
    }

    /**
     * A leg was refused - stop.
     *
     * From idle that is only a matter of staying idle. But this is also how
     * an aircraft leaves a gate on its own, and how it replans in flight, and
     * there it already holds things: a parked bubble of force-loaded chunks,
     * its place on the tower roster, sometimes clearances. Dropping straight
     * to IDLE without letting go of them was a leak - an idle autopilot never
     * ticks again, so nothing was ever going to release them. One aircraft
     * running dry at a gate on an unattended loop kept its chunks loaded
     * until the server restarted, and stayed on the tower's map as a parked
     * aircraft that was really switched off.
     */
    private void abandonLeg(boolean wasEngaged) {
        if (wasEngaged) {
            disengage();
        } else {
            setState(FlightState.IDLE);
        }
    }

    private void engageCurrentLeg(ServerLevel serverLevel, BlockPos reference,
                                  @org.jetbrains.annotations.Nullable ServerPlayer player) {
        engageRefusal = null;
        // Departing from a gate or replanning in flight comes through here as
        // well as a first engage. See abandonLeg for why that matters.
        boolean wasEngaged = state != FlightState.IDLE;
        // Note what this deliberately does NOT use: this block entity's own
        // getBlockPos() and getLevel().
        //
        // Once the block is part of an assembled Create contraption, its
        // blocks live in contraption-local space - getBlockPos() returns a
        // small local offset rather than a world position (which read as the
        // plane being "a million blocks" from the taxiway), and getLevel() is
        // Create's wrapper world rather than the real ServerLevel, which
        // would make this method bail out entirely.
        //
        // The proper fix, once real contraption movement is wired up, is to
        // resolve the owning AbstractContraptionEntity and use
        // toGlobalVector() to convert local -> world.
        this.currentWaypointIndex = 0;
        this.holdingEntryIndex = -1;
        this.vorPassage.reset();
        this.vorPassageFor = null;
        this.simulatedPosition = reference.getCenter();

        // Refuse a route that flies into the ground rather than discovering it
        // the hard way somewhere over a mountain range.
        AirportLayout target = destinationAirportId() == null ? null
                : AirportRegistry.get(serverLevel).byId(destinationAirportId()).orElse(null);
        if (target != null && !destinationIsUsable(target)) {
            abandonLeg(wasEngaged);
            return;
        }
        if (target != null && !routeIsFlyable(serverLevel, reference, target)) {
            abandonLeg(wasEngaged);
            return;
        }

        // Power last of the refusals, because in FUEL mode asking the
        // question lights an item: check it only once everything free to
        // check has already passed, or a layout mistake would quietly burn a
        // coal every time the player pressed Engage.
        fuelContainers = null;
        if (!hasPower(serverLevel.getGameTime())) {
            refuse(powerMissingReason());
            abandonLeg(wasEngaged);
            return;
        }
        hasPowerNow = true;

        // Say what this leg actually routes over.
        //
        // A VOR that is not on this leg - one sitting after the destination in
        // the list, or one on a leg already flown - is the easiest thing to get
        // wrong about a routed schedule, and silence looks exactly like a VOR
        // being ignored. Saying so at the moment of engaging is the cheapest
        // way for someone to find out which they have.
        List<VorBeacon> via = vorsAhead(serverLevel);
        if (!via.isEmpty()) message(player, "Routing via " + vorNames(via) + ".");

        // Rotorcraft and airships have no ground route to join - they lift
        // off from wherever they are standing. No taxiway check, and nothing
        // to claim: they use pads, not the runway everyone else queues for.
        if (craftType().isVertical()) {
            this.originAirportId = null;
            setState(isOnGround(serverLevel, reference)
                    ? FlightState.VERTICAL_CLIMB : FlightState.CRUISE);
            message(player, "Autopilot engaged - lifting off.");
            return;
        }

        if (isOnGround(serverLevel, reference)) {
            AirportRegistry registry = AirportRegistry.get(serverLevel);
            AirportLayout origin = findGroundOrigin(registry, reference);
            if (origin == null) {
                // Nothing marks these positions in the world, so a bare
                // refusal is a dead end - name somewhere concrete to tow to.
                NearestGround nearest = findNearestGround(registry, reference);
                String where = String.format(" (judging from %d, %d)",
                        reference.getX(), reference.getZ());
                if (nearest == null) {
                    refuse(player, "Can't engage here - not parked on a taxiway or at a gate" + where
                            + ". No airport has any runway, taxiway or gate drawn yet."
                            + " Draw one at an Airport Station first.");
                } else {
                    refuse(player, String.format(
                            "Can't engage here - not parked on a taxiway or at a gate%s."
                                    + " Nearest is %s at %d, %d (%.0f blocks away) - tow the plane there.",
                            where, nearest.description(),
                            nearest.pos().getX(), nearest.pos().getZ(), nearest.distance()));
                }
                abandonLeg(wasEngaged);
                return;
            }
            this.originAirportId = origin.id();
            // Turn onto the line before following it, so parking anywhere
            // within the buffer alongside a taxiway is good enough.
            this.joinPoint = nearestPointOnGroundPath(origin, reference);
            // Engaging is attending it, so it starts with a full allowance.
            unattendedTicksLeft = SkyportConfig.unattendedMinutes * 60 * 20;
            setState(FlightState.PUSHBACK);
            message(player, "Autopilot engaged - pushing back.");
        } else {
            this.originAirportId = null;
            setState(FlightState.CLIMB);
            message(player, "Autopilot engaged in flight - climbing to cruising altitude.");
        }
    }

    public void disengage() {
        // Going idle stops this block entity ticking altogether, so a chime
        // still waiting on its second note would never get one. The last stop
        // of a schedule is exactly when that happens, and a half-played
        // arrival chime is more noticeable than none at all.
        flushArrivalChime();
        releaseApproach();
        releasePad();
        releaseChunks();
        // Drop out of the parked list too. That list is persisted, and an
        // aircraft with no schedule left to fly would otherwise be woken by
        // every ATC visit for the rest of the world's life.
        forgetParked();
        setState(FlightState.IDLE);
        controllingPlayerId = null;
        originAirportId = null;
        joinPoint = null;
        takeoffStart = null;
        takeoffHoldTicks = 0;
        climbHeadingLocked = null;
        clearedPastHoldShort = false;
        holdingLaps = 0;
        pitchDegrees = 0;
        waitUntilGameTime = -1;
        setChanged();
    }



    /** If the mass centre resolves further than this from the autopilot
     *  block, it is not in the coordinate space assumed and gets ignored. No
     *  contraption is a hundred and thirty blocks across, so this can only
     *  trip on a wrong answer - and steering an aircraft from a point that
     *  is not on it would be far worse than the wobble this fixes. */
    private static final double CRAFT_CENTRE_SANITY_BLOCKS = 64;

    /**
     * Where the aircraft "is", for steering purposes: its centre of mass,
     * not the autopilot block.
     *
     * The physics body rotates about its centre of mass. Steering from the
     * autopilot block meant the reference point swung in an arc every time
     * the craft yawed - so correcting a heading moved the point being
     * measured from, which changed the bearing to the waypoint, which
     * changed the heading error. The controller was chasing a target that
     * its own corrections were moving. On a craft with the autopilot mounted
     * well off centre the lever arm is long enough for that loop to sustain
     * itself, which is why the wobble eased when the aircraft was nudged
     * onto the centreline: less offset, less swing, less feedback.
     *
     * Rotating about the centre is also simply what an aircraft does. The
     * autopilot block says which way the nose points; it was never meant to
     * be where the aeroplane is.
     */
    private Vec3 craftReferencePosition(ServerSubLevel subLevel) {
        Vec3 blockPosition = subLevel.logicalPose().transformPosition(getBlockPos().getCenter());

        MassData mass = subLevel.getMassTracker();
        if (mass == null || mass.isInvalid()) return blockPosition;
        Vector3dc centre = mass.getCenterOfMass();
        if (centre == null) return blockPosition;

        Vec3 centrePosition = subLevel.logicalPose()
                .transformPosition(new Vec3(centre.x(), centre.y(), centre.z()));
        return centrePosition.distanceTo(blockPosition) > CRAFT_CENTRE_SANITY_BLOCKS
                ? blockPosition
                : centrePosition;
    }
    /**
     * Sable's hook: called every physics tick while this block is part of an
     * assembled craft, handing over that craft's rigid body. This is where
     * the autopilot stops being a simulation and actually flies something.
     *
     * The state machine is shared with {@link #serverTick} - the only
     * difference is that {@link #applyMotionTowards} steers the real body
     * while {@code activeBody} is set, instead of advancing a phantom
     * position. Everything above it (waypoint sequencing, states, schedule)
     * is the same code either way.
     */
    @Override
    public void sable$physicsTick(ServerSubLevel subLevel, RigidBodyHandle body, double deltaSeconds) {
        if (state == FlightState.IDLE) return;
        if (!(subLevel.getLevel() instanceof ServerLevel serverLevel)) return;


        this.activeSubLevel = subLevel;
        rememberLoaded();
        this.lastPhysicsTickGameTime = serverLevel.getGameTime();
        // Clamped, not trusted: a stalled server can hand back a huge step,
        // and scaling a velocity correction by it would fire the craft off
        // the map on the first tick after the hitch.
        this.physicsStepSeconds = Math.max(0.005, Math.min(0.25, deltaSeconds));

        // The craft's real world position: this block sits at local
        // coordinates inside the sub-level, and the sub-level's pose maps
        // those onto the world. This is the honest version of the position
        // engage() currently approximates with the player's.
        this.simulatedPosition = craftReferencePosition(subLevel);

        this.activeBody = body;
        try {
            runFlightLogic(serverLevel);
        } finally {
            // Only valid for the duration of this callback.
            this.activeBody = null;
        }
    }

    /**
     * Sable's other hook: called every server tick for every actor on every
     * loaded sub-level, awake or asleep.
     *
     * This is not a second copy of the physics hook, it is the half that
     * keeps running once a craft settles. SubLevelPhysicsSystem.tick walks
     * every sub-level and calls this before it steps the pipeline at all, so
     * it fires whether or not the rigid body is still being simulated -
     * whereas sable$physicsTick stops dead the moment the body goes to sleep,
     * which is exactly what a parked aircraft does.
     *
     * Without it a parked aircraft is not merely still, it is unreachable: no
     * callback means its gate wait never counts down, it never departs, and
     * nothing it is asked to do from the tower can reach it. That is what
     * "planes not waking" was.
     */
    @Override
    public void sable$tick(ServerSubLevel subLevel) {
        if (state == FlightState.IDLE) return;
        if (!(subLevel.getLevel() instanceof ServerLevel serverLevel)) return;

        this.activeSubLevel = subLevel;
        this.lastActorTickGameTime = serverLevel.getGameTime();
        rememberLoaded();
        // Where the craft actually is. This block's own coordinates are
        // plot-local (see craftReferencePosition), and taking them at face
        // value is what put aircraft somewhere impossible after a reload.
        this.simulatedPosition = craftReferencePosition(subLevel);

        // Parked: run the schedule here rather than waking the physics engine
        // for an aircraft that is not going anywhere. A gate wait needs a
        // tick, not a simulation step, and this is the cheap one.
        if (state == FlightState.WAITING) {
            runFlightLogic(serverLevel);
            if (state == FlightState.WAITING) return;
        }

        // Anything else means it should be moving, and a sleeping body is
        // nobody's to steer: sable$physicsTick will not fire again until
        // something wakes it. This is that something.
        wakeCraft(serverLevel, subLevel);
    }

    /**
     * Keep this craft's rigid body awake while the autopilot has something to
     * do with it.
     *
     * Only ever called for a craft that is meant to be moving. A parked one is
     * deliberately left to sleep, which is both cheaper and how it settles
     * onto its wheels in the first place.
     */
    private void wakeCraft(ServerLevel serverLevel, ServerSubLevel subLevel) {
        SubLevelPhysicsSystem physics = SubLevelPhysicsSystem.get(serverLevel);
        if (physics == null) return;
        PhysicsPipeline pipeline = physics.getPipeline();
        if (pipeline != null) pipeline.wakeUp(subLevel);
    }

    /**
     * Is this block part of an assembled craft?
     *
     * Sable keeps sub-levels as plots inside the same level, so a mounted
     * block still has perfectly ordinary block coordinates - they simply
     * describe a spot in the plot region rather than anywhere in the world.
     * Asking the container is the difference between a position that means
     * something and one that is out by however far the plot happens to be.
     *
     * Checked rather than inferred from activeSubLevel alone, because that is
     * only set once a callback has arrived - and the first server tick after
     * a reload can come first.
     */
    private boolean isMounted(ServerLevel serverLevel) {
        return mountedSubLevel(serverLevel) != null;
    }

    /** Runs every server tick this block entity is loaded and ticking. */
    public void serverTick() {
        if (state == FlightState.IDLE || !(level instanceof ServerLevel serverLevel)) return;
        rememberLoaded();
        // Mounted on a craft: sable$tick and sable$physicsTick own it, and
        // this block's own coordinates describe a spot in the sub-level's plot
        // rather than anywhere in the world. Running the state machine off
        // them sent aircraft somewhere impossible, which then read as "not on
        // the ground" and departed them straight into a climb.
        if (isMounted(serverLevel)) return;

        // A loose block, simulating. Its own position is the honest one here,
        // and it is set on the first tick rather than on load, so that a
        // mounted craft never gets a plot-local position written into it.
        if (simulatedPosition == null) simulatedPosition = getBlockPos().getCenter();
        if (serverLevel.getGameTime() - lastPhysicsTickGameTime < 5) return;

        runFlightLogic(serverLevel);
    }

    private void runFlightLogic(ServerLevel serverLevel) {
        if (simulatedPosition == null) return;

        // One tick of bookkeeping per game tick - see tickCounter.
        long gameTime = serverLevel.getGameTime();
        firstPassThisTick = gameTime != lastLogicGameTime;
        if (firstPassThisTick) {
            lastLogicGameTime = gameTime;
            tickCounter++;
            // Before the state switch, so the answering note lands whatever
            // the aircraft went on to do - including a final arrival, which
            // leaves the state machine idle and would otherwise swallow it.
            tickUnattendedAllowance(serverLevel);
            tickArrivalChime(serverLevel);
        }

        if (state == FlightState.WAITING) {
            // The brake is physics, so it goes on every substep; everything
            // else about waiting at a gate is once a tick.
            applyParkingBrake();
            if (!firstPassThisTick) return;

            // Parked at a gate: stop holding the world open. A stationary
            // aircraft has nothing to fly into, and a long gate wait - or a
            // PLAYER condition nobody comes to satisfy - would otherwise pin
            // a patch of chunks open indefinitely for a plane that isn't
            // going anywhere.
            //
            // The consequence is deliberate: a parked plane's wait only
            // counts down while its chunk is loaded for some other reason,
            // which is how everything else in Minecraft behaves. It resumes
            // when someone comes near, and re-acquires its bubble the moment
            // it starts moving again.
            // Write down where we are, so the ATC block can find and wake us
            // even with these chunks unloaded.
            rememberSelf(serverLevel);

            if (SkyportConfig.keepParkedLoaded || unattendedTicksLeft > 0) {
                // Server has opted into schedules that run unattended, or this
                // aircraft still has allowance of its own: hold a small area
                // rather than sleeping, so the gate wait keeps counting down
                // with nobody around and it carries on to the next stop.
                //
                // This is the whole point of the allowance. Sleeping at the
                // gate is what stopped a route mid-way through: an aircraft
                // that had flown three legs unattended would park, release its
                // chunks, and sit there until someone came looking - so a loop
                // never actually looped unless a player followed it round.
                holdBubble(serverLevel, SkyportConfig.parkedChunkRadius);
            } else {
                releaseChunks();
                // Parked, so nothing of ours holds this patch open any more.
                // If this aircraft was woken and its window has not run out,
                // re-arm here: it was promised a stretch of running time, and
                // arriving somewhere is not a reason to cut that short.
                FleetWake.reassert(serverLevel.getServer(), planeId(),
                        serverLevel.dimension().location().toString(),
                        new ChunkPos(BlockPos.containing(simulatedPosition)));
            }
            tickWaiting(serverLevel);
            return;
        }

        UUID destinationId = destinationAirportId();
        if (destinationId == null) {
            disengage();
            return;
        }

        AirportLayout destination = AirportRegistry.get(serverLevel).byId(destinationId).orElse(null);
        if (destination == null) {
            handleLostDestination(serverLevel);
            return;
        }

        switch (state) {
            // Back out of the gate along its taxiway spur, then forward
            // along the rest of the taxiway network to the runway's gate
            // end - see groundTaxiPath. Simplification: this walks every
            // taxiway point in the order they were drawn rather than
            // pathfinding a specific gate's spur, so with multiple gates
            // every plane currently taxis the whole network, not just its
            // own branch. Fine for one or two gates; revisit with a real
            // graph if that gets confusing with more.
            // Don't leave the gate at all until the airport is ours. On a
            // field where the taxiway and runway are the same strip there is
            // nowhere to pass or hold short, so the decision has to be made
            // before pushback rather than at the runway threshold.
            /*
             * Reverse off the stand before taxiing, the way a real departure
             * does - a plane parked at a gate can't drive forwards out of it.
             *
             * Only when the gate's spur actually has a node between it and the
             * runway: if the gate sits on the runway or its taxiway runs
             * straight there, there's nothing to back away from and the plane
             * just rotates and goes. Attitude is deliberately left alone here
             * (see PUSHBACK in steerCraftTowards) so it tracks backwards
             * rather than swinging its nose round on the stand; the turn onto
             * the taxiway happens once it's clear, in TAXI_OUT.
             */
            case PUSHBACK -> {
                AirportLayout origin = originLayout(serverLevel);
                BlockPos back = origin == null ? null : pushbackTarget(origin);
                // Line the aircraft up with the spur it is reversing along,
                // rather than with wherever it happened to be parked.
                //
                // Holding the heading it started with kept it straight, but
                // straight along its OWN axis - and an aircraft parked a few
                // degrees off the stand's centreline then tracks a few
                // degrees off the taxiway, which reads as reversing sideways.
                // Aiming the nose directly away from the point it is backing
                // toward makes it follow the spur instead, which is what a
                // tug does: the aircraft comes round onto the taxiway as it
                // goes, rather than arriving on it crooked.
                if (back != null && pushbackHeading == null) {
                    aimPushbackAwayFrom(back);
                    // Too close to the junction to tell which way that is -
                    // hold the heading it has rather than none at all, which
                    // is what let it spin freely off its ground contacts.
                    if (pushbackHeading == null) capturePushbackHeading();
                }
                if (back == null) {
                    setState(FlightState.TAXI_OUT);
                } else if (applyMotionTowards(back)) {
                    // Reversing onto the taxiway IS joining the network, so
                    // forget where we joined from. Leaving it set made the
                    // taxi route start beside the gate again - the aircraft
                    // backed out, turned, drove back to the stand it had just
                    // left, turned once more, and only then set off.
                    joinPoint = null;
                    note("Pushback complete.");
                    setState(FlightState.TAXI_OUT);
                } else if (tickCounter - stateEnteredTick > PUSHBACK_TIMEOUT_TICKS) {
                    // Never got there. Say so, and taxi forward from wherever
                    // it actually is rather than reversing into whatever is
                    // behind it for the rest of the session - pushback is a
                    // nicety, and the route out is still drivable from here.
                    message("Could not push back - something is behind the aircraft, or the stand's "
                            + "taxiway junction is unreachable. Taxiing out from here instead.");
                    joinPoint = null;
                    setState(FlightState.TAXI_OUT);
                } else if (every(100)) {
                    note("Pushing back to " + back.getX() + ", " + back.getZ() + ".");
                }
            }
            // Taxi out to the hold point without needing clearance, then wait
            // there for the runway. If no hold point is drawn there's nowhere
            // safe to wait, so the whole airport has to be claimed up front.
            case TAXI_OUT -> {
                AirportLayout origin = originLayout(serverLevel);
                // The line guarding the runway this departure is using.
                BlockPos holdShort = origin == null ? null
                        : holdShortPoint(origin, origin.departureRunway());

                // Nobody leaves a gate while another plane is on the taxiway,
                // hold point included - there's nowhere to pass, so a second
                // plane pushing back would just queue into the first.
                if (origin != null && !claimTaxiway(serverLevel, origin)) {
                    if (every(100)) note("Holding at the gate - taxiway occupied.");
                    break;
                }

                if (holdShort == null) {
                    if (origin != null && !claimTraffic(serverLevel, origin)) {
                        if (every(100)) note("Holding at the gate - airport busy.");
                        break;
                    }
                } else if (!clearedPastHoldShort) {
                    // Roll up to just short of the line, not onto it. Stopping
                    // exactly on the hold point parks the aircraft in the
                    // junction itself, where it blocks anything trying to get
                    // past; a real one waits back from the line and leaves the
                    // intersection clear.
                    final AirportLayout departure = origin;
                    final BlockPos holdTarget = holdShort;
                    followWaypoints(path(() -> {
                        List<BlockPos> toHold = new ArrayList<>();
                        if (joinPoint != null) toHold.add(joinPoint);
                        toHold.add(standoffBefore(departure, holdTarget));
                        return toHold;
                    }), () -> {
                        // ...and only ask for the runway once we're sitting on it.
                        if (claimTraffic(serverLevel, origin)) {
                            clearedPastHoldShort = true;
                            currentWaypointIndex = 0;
                            // The route past the line is a different one.
                            invalidatePath();
                            // The taxiway is NOT released here. Being cleared
                            // to line up is the moment the aircraft starts
                            // crossing, not the moment it has crossed - it is
                            // at its longest across the junction right now.
                            // Held until the tail is over the line; see
                            // crossingHoldLine.
                            crossingHoldLine = holdTarget;
                            note("Cleared to line up.");
                        } else if (every(100)) {
                            note("Holding short - runway in use.");
                        }
                    });
                    break;
                }

                releaseTaxiwayOnceClear(serverLevel, origin);

                final AirportLayout departureAirport = origin;
                followWaypoints(path(() -> {
                    List<BlockPos> out = new ArrayList<>();
                    if (joinPoint != null && !clearedPastHoldShort) out.add(joinPoint);
                    if (departureAirport != null) {
                        // Drop whatever the aircraft has already driven past.
                        //
                        // The route is snapped to the nearest node of the
                        // network, and on a short spur the node nearest an
                        // aircraft that has just reversed off a stand is still
                        // the stand - as is the nearest node to one whose
                        // pushback gave up half way along. Followed literally,
                        // the aircraft drives forward onto the stand it just
                        // left, turns, and comes back out past the junction it
                        // was already sitting on. See GroundNetwork.dropPassed.
                        //
                        // Only here: pushbackTarget reads the untrimmed route,
                        // where the stand IS the first node and the junction to
                        // reverse to is the second.
                        List<BlockPos> outbound = groundTaxiPath(departureAirport, false);
                        out.addAll(simulatedPosition == null ? outbound
                                : GroundNetwork.dropPassed(outbound, BlockPos.containing(simulatedPosition)));
                        // Reversed on a single-runway field: keep going past
                        // the gate end to the far one instead of stopping
                        // there - a real backtrack. TAKEOFF_ROLL reads
                        // takeoffRoll() too, so no turn needs driving here;
                        // arriving pointed the wrong way is exactly what the
                        // roll's own line-up wait is for.
                        List<BlockPos> departure = departureAirport.departureRunway();
                        List<BlockPos> roll = departureAirport.takeoffRoll();
                        if (!roll.isEmpty() && !departure.isEmpty() && !roll.get(0).equals(departure.get(0))) {
                            out.add(roll.get(0));
                        }
                    }
                    return out;
                }), () -> setState(FlightState.TAKEOFF_ROLL));
            }
            // Accelerate along the runway centreline, reaching rotation speed
            // by the halfway point, then pitch up and fly.
            case TAKEOFF_ROLL -> {
                AirportLayout origin = originLayout(serverLevel);
                // Departures roll down the departure runway - the second one
                // if the field has one, the only one otherwise - and backwards
                // along it if the field has just the one and was told to
                // reverse its takeoffs. See AirportLayout#takeoffRoll.
                List<BlockPos> runway = origin != null ? origin.takeoffRoll() : List.<BlockPos>of();
                if (runway.size() < 2) {
                    setState(FlightState.CLIMB);
                } else {
                    runTakeoffRoll(runway);
                }
            }
            // Hold a fixed climb angle along the current heading.
            //
            // This used to chase a point above the holding pattern, which
            // meant that once the plane arrived over that x/z there was no
            // horizontal distance left - it hovered there climbing straight
            // up. A departure is "keep flying forward, nose up", not "fly to
            // a spot", so that's what this does now.
            case CLIMB -> {
                // Airborne now - the departure runway is free for the next
                // aircraft, whether that's an arrival or another departure.
                releaseOriginRunway(serverLevel);
                // Locked at rotation, not recomputed: re-aiming at the
                // destination every tick made the plane wander through the
                // climb instead of flying the runway heading out.
                if (climbHeadingLocked == null) climbHeadingLocked = climbHeading(serverLevel, destination);
                Vec3 forward = climbHeadingLocked;
                double climbY = Math.sin(Math.toRadians(CLIMB_PITCH_DEGREES));
                double climbXZ = Math.cos(Math.toRadians(CLIMB_PITCH_DEGREES));
                flyHeading(new Vec3(forward.x * climbXZ, climbY, forward.z * climbXZ), cruiseSpeed());
                if (simulatedPosition.y >= cruiseAltitude() - 2) setState(FlightState.CRUISE);
            }
            // Level flight toward the nearest holding-pattern point, handing
            // over to HOLDING early enough to turn into the pattern rather
            // than arriving at a point and pivoting on the spot.
            // Head for the holding pattern, but if the runway is free by the
            // time we get near it, go straight in - circling an empty airport
            // is just a delay. Holding is for when someone else is landing.
            // Straight up off the pad. No forward speed at all - a helicopter
            // leaving a rooftop wants to clear whatever it's sitting between
            // before going anywhere.
            case VERTICAL_CLIMB -> {
                // Clear of the pad now - free it for the next arrival.
                releasePad();
                climbVertically(cruiseAltitude());
                if (simulatedPosition.y >= cruiseAltitude() - 2) setState(FlightState.CRUISE);
            }
            /*
             * Waiting for a pad, holding station just off to one side of it.
             *
             * Offset rather than directly overhead on purpose: the aircraft
             * on the pad has to be able to lift straight up to leave, and
             * parking in that column is precisely where it would collide.
             * A helicopter can simply stop and wait, which is the whole
             * advantage it has over a plane in a holding pattern.
             */
            case HOVERING -> {
                BlockPos pad = destinationPad(destination);
                if (pad == null) {
                    holdForMissingPad(destination);
                } else {
                    BlockPos standoff = new BlockPos(
                            pad.getX() + HOVER_STANDOFF_BLOCKS, cruiseAltitude(), pad.getZ());
                    applyMotionTowards(standoff);
                    if (every(HOVER_RECHECK_INTERVAL_TICKS)
                            && claimDestinationPad(serverLevel, destination)) {
                        note("Pad clear - descending.");
                        setState(FlightState.VERTICAL_DESCENT);
                    }
                }
            }
            // Straight down onto the pad, and parked once it's there.
            case VERTICAL_DESCENT -> {
                BlockPos pad = destinationPad(destination);
                if (pad == null) {
                    holdForMissingPad(destination);
                    // Onto the pad that is built, not the height it was drawn
                    // at - a helipad waypoint carries whatever Y the editor
                    // recorded, the same as a runway, and descending to that
                    // rather than to the surface leaves a rotorcraft hovering
                    // over its own pad.
                } else if (applyMotionTowards(withY(pad, touchdownHeight(serverLevel, pad)))) {
                    arrive();
                }
            }
            case CRUISE -> {
                // Over a VOR first, if this leg is routed over one - ahead of
                // everything else in the cruise, rotorcraft included. The pad,
                // the pattern and the approach all belong to the airport past
                // the VOR, and none of them should start until it is passed.
                if (flyOverPendingVor(serverLevel)) break;
                // Rotorcraft don't hold or fly approaches: cross to the pad at
                // altitude, then go straight down onto it.
                if (craftType().isVertical()) {
                    BlockPos pad = destinationPad(destination);
                    if (pad == null) {
                        holdForMissingPad(destination);
                    } else {
                        BlockPos overhead = withY(pad, cruiseAltitude());
                        applyMotionTowards(overhead);
                        if (horizontalDistance(overhead, BlockPos.containing(simulatedPosition)) <= CRAFT_ARRIVAL_RADIUS) {
                            // Only start down if the pad is actually free.
                            if (claimDestinationPad(serverLevel, destination)) {
                                setState(FlightState.VERTICAL_DESCENT);
                            } else {
                                setState(FlightState.HOVERING);
                            }
                        }
                    }
                    break;
                }

                List<BlockPos> loop = positionsOf(destination, Waypoint.Type.HOLDING_PATTERN);
                if (loop.isEmpty()) {
                    beginApproach(serverLevel, destination);
                } else {
                    if (holdingEntryIndex < 0) holdingEntryIndex = nearestIndex(loop, simulatedPosition);
                    BlockPos entry = withY(loop.get(holdingEntryIndex), holdingAltitude(destination));
                    // The pattern entry is flown THROUGH, not stopped at, so
                    // do not ease off approaching it.
                    //
                    // This flag is only ever set inside followWaypoints, and
                    // the cruise leg steers directly - so it arrived here
                    // still holding whatever the climb-out left behind, which
                    // is "this is the last point, slow down for it". At cruise
                    // speed that ramp starts biting forty blocks out, and an
                    // airliner visibly losing speed on the way to a holding
                    // pattern is not something aircraft do.
                    steeringToLastWaypoint = false;
                    applyMotionTowards(entry);
                    if (horizontalDistance(entry, BlockPos.containing(simulatedPosition)) <= HOLDING_ENTRY_LEAD_BLOCKS) {
                        // Straight in only from pattern altitude. Arriving
                        // above it and turning final anyway is what made
                        // arrivals dive at the runway from cruise height:
                        // the approach path starts at the holding altitude,
                        // so all the descent got crammed into the final leg.
                        // Circling down first spreads it around the circuit,
                        // which is both how it is really done and what makes
                        // it look flown rather than dropped.
                        if (!atHoldingAltitude(destination)) {
                            note("Descending to pattern altitude.");
                            setState(FlightState.HOLDING);
                        } else if (claimArrival(serverLevel, destination)) {
                            note("Runway clear - straight in.");
                            setState(FlightState.APPROACH);
                        } else {
                            setState(FlightState.HOLDING);
                        }
                    }
                }
            }
            // One full lap of the holding pattern starting at the point CRUISE
            // entered from, in the layout's configured direction, then
            // cleared to land - no real ATC/queueing yet (see DESIGN.md).
            // Circle until the runway frees up, re-asking each lap.
            case HOLDING -> followWaypoints(path(() -> holdingLap(destination)), () -> {
                // Altitude before clearance, and in that order deliberately:
                // asking for the runway while still descending would hold it
                // against every other arrival for however many laps the
                // descent takes. The lap waypoints already sit at pattern
                // altitude, so flying the circuit is what does the
                // descending - no separate manoeuvre, and the height comes
                // off gradually across the loop.
                if (!atHoldingAltitude(destination)) {
                    currentWaypointIndex = 0;
                    if (++holdingLaps % HOLDING_REPORT_EVERY_LAPS == 0) {
                        note("Still descending to pattern altitude.");
                    }
                } else if (claimArrival(serverLevel, destination)) {
                    setState(FlightState.APPROACH);
                } else {
                    // Still occupied - go round again rather than landing on
                    // top of whoever's down there. Say what we're waiting for,
                    // so a plane circling forever is diagnosable rather than
                    // just mysterious.
                    currentWaypointIndex = 0;
                    if (++holdingLaps % HOLDING_REPORT_EVERY_LAPS == 0) {
                        note("Still holding - " + blockerDescription(serverLevel, destination) + ".");
                    }
                }
            });
            // Final leg (holding pattern -> runway far end, descending), then
            // roll down the runway to the gate end, ready to taxi in.
            case APPROACH -> followWaypoints(path(() -> approachPath(serverLevel, destination)), () -> setState(FlightState.TAXI_IN));
            // Once back past the hold point the plane is clear of the runway,
            // so release then rather than at the gate - that's the whole
            // reason the hold point exists. Without one, hold the clearance
            // to the gate, since there's no defined point at which the plane
            // stops being in the way.
            case TAXI_IN -> {
                BlockPos holdShort = holdShortPoint(destination, destination.arrivalRunway());
                if (holdShort != null && !clearedPastHoldShort
                        && horizontalDistance(holdShort, BlockPos.containing(simulatedPosition)) <= CRAFT_ARRIVAL_RADIUS) {
                    clearedPastHoldShort = true;
                    releaseApproach();
                    note("Runway vacated.");
                }
                followWaypoints(path(() -> groundTaxiPath(destination, true)), this::arrive);
            }
            default -> { }
        }

        // Everything below is bookkeeping, and once a tick is plenty - see
        // tickCounter. The steering above is what needs every substep.
        if (!firstPassThisTick) return;

        // Publish our position for other planes' separation checks, and work
        // out whether we're the one that has to give way.
        AirportRegistry registry = AirportRegistry.get(serverLevel);
        // Keep the roster current wherever we are. This used to remove the
        // aircraft from the written-down list the moment it started moving,
        // on the theory that only parked aircraft needed finding again - but
        // an aircraft frozen halfway through a leg is exactly as lost as one
        // asleep at a gate, and rather harder to go and look for.
        rememberSelf(serverLevel);
        // Keep any clearance we hold alive. Going quiet is what lets another
        // plane reclaim it, so a flight that ends abruptly can't lock a field.
        registry.heartbeat(planeId(), serverLevel.getGameTime());
        // Report whether airborne or not: a plane taxiing is still traffic
        // the tower should be able to see. Separation, though, stays an
        // airborne-only concern - see separationOffset.
        boolean airborne = !isGroundState();
        registry.reportAirborne(new TrafficReport(
                planeId(), callsign(), state.name(), simulatedPosition,
                destinationLabel(registry), airborne), serverLevel.getGameTime());

        if (!airborne) {
            currentSeparationOffset = 0;
        } else if (every(SEPARATION_CHECK_INTERVAL_TICKS)) {
            currentSeparationOffset = separationOffset(serverLevel);
        }

        // Drag the loaded-chunk bubble along with the plane, so it doesn't
        // fly into unloaded world and freeze - see FlightChunkLoader.
        //
        // Moved the moment the aircraft crosses into a new chunk, not only on
        // a timer. Sable stops simulating a craft as soon as any chunk its
        // box (plus up to twenty blocks of travel ahead) touches is out of
        // ticking range, and a once-a-second refresh let anything faster than
        // about thirty blocks a second - well inside the cruise speed range -
        // run off the edge of its own bubble between refreshes. Checking
        // which chunk it is in costs nothing; the tickets only change when
        // that does.
        ChunkPos centre = new ChunkPos(BlockPos.containing(simulatedPosition));
        boolean taxiing = isTaxiing();
        // Taxiing is slow enough that the parked radius covers it: a
        // flying-sized bubble around an aircraft doing walking pace keeps
        // four times the world ticking for nothing.
        int radius = taxiing
                ? Math.min(SkyportConfig.parkedChunkRadius, SkyportConfig.chunkRadius)
                : SkyportConfig.chunkRadius;
        if (every(CHUNK_FOLLOW_INTERVAL_TICKS) || !centre.equals(followCentre) || radius != followRadius) {
            if (taxiing && groundStalled(serverLevel)) {
                // Stuck on the ground with nobody about. Unlike a flight,
                // nothing says this ends, and its bubble was keeping a patch
                // of the world ticking for as long as it sat there. On the
                // ground is somewhere it can safely wait, so let go and wait
                // to be found - a player coming near or the tower waking it
                // clears the stall on the next pass.
                if (!heldChunks.isEmpty()) {
                    releaseChunks();
                    // Its clearances too. Left held, every aircraft behind it
                    // queues for one that is not coming - and while anything
                    // else keeps it loaded it goes on heartbeating, so the
                    // lease never lapses on its own.
                    releaseApproach();
                    message("Not getting anywhere taxiing, with nobody nearby - "
                            + "stopping here until someone comes to look.");
                }
                // Asked again on the periodic pass or when it next moves
                // chunk, not every tick it sits here. Whichever pass finds it
                // attended again is one holdBubble does not skip - periodic
                // or moved - so the whole bubble comes straight back.
                followCentre = centre;
                followRadius = radius;
            } else {
                if (!taxiing) groundStall.reset();
                // Airborne aircraft always hold their bubble, whatever the
                // unattended clock says - see UnattendedPolicy. Letting it run
                // out here stopped the aircraft being simulated wherever it
                // happened to be, which is how one ended up asleep over a
                // VOR. The bound lives at the gate now, where waiting costs
                // nothing.
                holdBubble(serverLevel, radius);
                // Moving under our own bubble now, so hand back any wake
                // ticket that got us started. It has done its job, and leaving
                // it to time out keeps a second patch of world open at the
                // airport this aircraft has already left. The wake WINDOW
                // outlives the ticket on purpose - see FleetWake.claimWake -
                // so this does not put the aircraft straight back to being
                // unattended.
                FleetWake.release(serverLevel.getServer(), planeId());
            }
        }

        // Power, once a second of world time. Both the cadence and the fuel
        // burn are measured against the game clock rather than counted in
        // passes, because this method runs off the physics tick and that
        // fires faster than twenty times a second.
        long now = serverLevel.getGameTime();
        if (now - lastPowerCheckGameTime >= POWER_CHECK_INTERVAL_TICKS) {
            // Elapsed world time, not the nominal interval: a laggy or newly
            // woken aircraft can be well past due, and charging it for the
            // interval it was supposed to take would let a fleet fly for free
            // through exactly the conditions that stop them ticking.
            long elapsed = Math.min(now - lastPowerCheckGameTime, MAX_FUEL_CATCHUP_TICKS);
            lastPowerCheckGameTime = now;
            if (fuelReserve > 0) fuelReserve -= elapsed * fuelBurnRate();
            boolean powered = hasPower(now);
            if (powered != hasPowerNow) {
                hasPowerNow = powered;
                // Losing power is an engine failure, not a pause: steering
                // below drops the linear correction and keeps only attitude,
                // so the craft coasts and comes down instead of hanging in
                // the air on an autopilot that is no longer paying for it.
                message(powered
                        ? "Power restored - back under thrust."
                        : powerMissingReason() + " Coasting.");
            }
        }

        if (every(TELEMETRY_INTERVAL_TICKS)) {
            sendTelemetry(serverLevel.getServer());
        }
    }

    /**
     * Hold a bubble of `radius` chunks around the aircraft, re-issuing tickets
     * only when it has moved chunk or changed size, plus a periodic refresh
     * so a config change still takes effect on an aircraft that is not
     * moving. FlightChunkLoader.follow builds the whole wanted set each call,
     * and a parked aircraft calling it every tick was doing that twenty
     * times a second to arrive at the answer it already had.
     */
    private void holdBubble(ServerLevel serverLevel, int radius) {
        ChunkPos centre = new ChunkPos(BlockPos.containing(simulatedPosition));
        boolean unchanged = centre.equals(followCentre) && radius == followRadius;
        if (unchanged && tickCounter % CHUNK_FOLLOW_INTERVAL_TICKS != 0) return;
        FlightChunkLoader.follow(serverLevel, planeId(), centre, heldChunks, radius);
        followCentre = centre;
        followRadius = radius;
    }

    private void arrive() {
        // Arriving settles which stop this is. On a routed leg the index can
        // still sit on a VOR if anything reached an arrival without the cruise
        // flying over it, and waiting, departing and the message below all
        // count from the airport - not from the VOR before it.
        int arrivedAt = schedule.destinationIndexFrom(scheduleIndex);
        if (arrivedAt >= 0) scheduleIndex = arrivedAt;
        ScheduleEntry entry = currentEntry();
        message("Arrived at " + (entry == null ? "gate" : entry.gateName()) + ".");
        playArrivalChime();
        // Parked and out of everyone's way - the airport is free now, and
        // this plane is no longer traffic to be separated from.
        releaseApproach();
        if (level instanceof ServerLevel serverLevel && planeId != null) {
            AirportRegistry.get(serverLevel).clearAirborne(planeId);
        }

        if (entry == null) {
            disengage();
            return;
        }

        waitUntilGameTime = -1; // started on the first waiting tick, in game time
        cargoContainers = null; // re-locate holds for this stop
        setState(FlightState.WAITING);
        message(switch (entry.condition()) {
            case TIMER -> "Holding at the gate for " + entry.waitSeconds() + "s.";
            case PLAYER -> "Waiting for a player to board.";
            case CARGO_LOADED -> "Waiting for cargo to be loaded.";
            case CARGO_EMPTY -> "Waiting to be unloaded.";
        });
    }

    /**
     * Sits at a gate until this stop's departure condition is met, then flies
     * the next leg (or stops, if the schedule has run out and isn't looping).
     */

    /** How much of a parked craft's residual motion is taken out per second.
     *  Firm enough to settle it in about a second, gentle enough that it
     *  reads as an aircraft coming to rest rather than being switched off. */
    private static final double PARKING_BRAKE = 3.0;

    /**
     * Bring a parked aircraft to a stop.
     *
     * WAITING deliberately does no steering - there is nowhere left to go -
     * and that turned out to be the problem rather than the point. The craft
     * arrives at its stand still carrying whatever motion it had, the
     * autopilot then commands nothing at all, and the rigid body is left to
     * shed that on its own against the ground. What that looks like is an
     * aeroplane parked at a gate quietly rocking.
     *
     * So the last thing the autopilot does is stop. Horizontal motion and
     * rotation are damped out; the vertical axis is left alone, because
     * settling the craft down onto its wheels is gravity's job and cancelling
     * it would hold the aircraft up off the ground.
     */
    private void applyParkingBrake() {
        if (activeBody == null) return;
        double bite = Math.min(1.0, PARKING_BRAKE * physicsStepSeconds);

        Vector3dc v = activeBody.getLinearVelocity();
        Vector3dc spin = activeBody.getAngularVelocity();
        activeBody.addLinearAndAngularVelocity(
                new Vector3d(-v.x() * bite, 0, -v.z() * bite),
                new Vector3d(-spin.x() * bite, -spin.y() * bite, -spin.z() * bite));
    }
    private void tickWaiting(ServerLevel serverLevel) {
        ScheduleEntry entry = currentEntry();
        if (entry == null) {
            disengage();
            return;
        }

        // Count in world time, not in calls.
        //
        // This used to decrement a counter once per pass, which is only a
        // second's worth of passes if something calls it twenty times a
        // second - and while mounted on a craft the driver is Sable's physics
        // tick, which runs faster than that. A ten second wait was ending in
        // about five. An absolute deadline in game time is immune to however
        // often, or from where, this gets called.
        long now = serverLevel.getGameTime();
        if (waitUntilGameTime < 0) {
            waitUntilGameTime = now + Math.max(0, entry.waitSeconds()) * 20L;
        }
        boolean timeUp = now >= waitUntilGameTime;

        boolean ready = switch (entry.condition()) {
            case TIMER -> timeUp;
            case PLAYER -> isPlayerNearby(serverLevel);
            // For cargo the timer becomes a timeout rather than the condition:
            // leave when loaded, or give up waiting after waitSeconds. A
            // waitSeconds of 0 means wait as long as it takes, which is what
            // you want at the loading end of a run that isn't ready yet.
            case CARGO_LOADED -> cargoCount() > 0
                    || (entry.waitSeconds() > 0 && timeUp);
            case CARGO_EMPTY -> cargoCount() == 0
                    || (entry.waitSeconds() > 0 && timeUp);
        };
        if (!ready) {
            if (every(TELEMETRY_INTERVAL_TICKS)) sendTelemetry(serverLevel.getServer());
            return;
        }

        // Out of unattended time: stay at the gate rather than starting a leg
        // nobody is watching. This is the only place the allowance stops
        // anything now - an aircraft already in the air finishes its leg, and
        // a gate is somewhere an aeroplane can wait indefinitely for nothing.
        // Being near refills the clock, so an attended aircraft never sees it.
        if (!UnattendedPolicy.mayDepart(SkyportConfig.keepParkedLoaded, unattendedTicksLeft)) {
            if (every(UNATTENDED_REPORT_TICKS)) {
                note("Out of unattended time - holding at the gate until someone comes by.");
            }
            return;
        }

        // Departing needs an airport ahead, not merely another stop. A
        // schedule that ends on VORs has flown its last leg here: those VORs
        // lead nowhere, and taking off toward them would leave the aircraft
        // without a destination the moment it passed the last one.
        int next = schedule.nextIndex(scheduleIndex);
        if (next < 0 || schedule.destinationIndexFrom(next) < 0) {
            message("Schedule complete.");
            disengage();
            return;
        }

        scheduleIndex = next;
        ScheduleEntry nextEntry = schedule.entries().get(schedule.destinationIndexFrom(next));
        List<VorBeacon> via = vorsAhead(serverLevel);
        note("Departing for " + nextEntry.gateName()
                + (via.isEmpty() ? "" : " via " + vorNames(via)) + ".");
        // Depart from where the plane actually is - it flew here itself, so
        // its own tracked position is right even if the player wandered off.
        ServerPlayer player = controllingPlayerId == null ? null
                : serverLevel.getServer().getPlayerList().getPlayer(controllingPlayerId);
        engageCurrentLeg(serverLevel, BlockPos.containing(simulatedPosition), player);
    }

    /**
     * How much the aircraft is currently carrying.
     *
     * Containers are located once per stop and remembered - see CargoSensor.
     * Reads run against this block entity's own level, which while mounted is
     * the craft's sub-level, so "nearby blocks" means the aircraft's own
     * cargo hold rather than whatever happens to be under it on the ground.
     */
    private int cargoCount() {
        if (level == null) return 0;
        if (cargoContainers == null) {
            cargoContainers = CargoSensor.findContainers(level, getBlockPos());
            if (cargoContainers.isEmpty()) {
                note("No cargo containers found on this aircraft.");
            }
        }
        return CargoSensor.countItems(level, cargoContainers);
    }


    /** How near a player has to be to count as attending an aircraft. Roughly
     *  the distance at which they are loading its chunks anyway, so "someone
     *  is here" and "the world around it is loaded regardless" line up. */
    private static final double UNATTENDED_PLAYER_RADIUS = 128.0;

    /** How often an aircraft that has run out of time says so. */
    private static final int UNATTENDED_REPORT_TICKS = 200;

    /** Ticks of unattended running left. Persisted, because the whole point
     *  is a budget that survives the aircraft going quiet and being found
     *  again later. */
    private int unattendedTicksLeft = 0;

    /**
     * Spend, or refill, the allowance for running unattended.
     *
     * The length of it is performance.unattendedMinutes, a server setting
     * rather than a per-aircraft one: this asks the server to hold chunks
     * open, so left to individual aircraft any player could pin a patch of
     * world for as long as they cared to type into a screen.
     *
     * Refilled rather than paused when a player is near. Pausing would mean
     * an aircraft that had spent its budget stayed spent, so the first
     * unattended stretch would be the only one it ever got - and a route
     * flown past a player every lap would still grind to a halt. Someone
     * turning up means the aircraft is attended again, and it starts the next
     * lonely stretch with a full tank.
     */
    private void tickUnattendedAllowance(ServerLevel serverLevel) {
        int budget = SkyportConfig.unattendedMinutes * 60 * 20;
        if (budget <= 0) {
            unattendedTicksLeft = 0;
            return;
        }
        // An operator who lowers the setting means it, including for aircraft
        // already carrying more time than the new value allows.
        if (unattendedTicksLeft > budget) unattendedTicksLeft = budget;

        // Someone asked for this aircraft from the tower. That is attention
        // too, and the wake ticket has already forced its chunks open - so it
        // gets a full allowance, or the two mechanisms cancel out and Wake
        // does nothing.
        //
        // Once per wake, and then it counts down like any other. Refilling for
        // as long as the window stayed open added the window's minutes to the
        // allowance's, which is more than either setting claims.
        if (FleetWake.claimWake(serverLevel.getServer(), planeId())) {
            unattendedTicksLeft = budget;
            setChanged();
        }

        if (simulatedPosition != null && serverLevel.getNearestPlayer(
                simulatedPosition.x, simulatedPosition.y, simulatedPosition.z,
                UNATTENDED_PLAYER_RADIUS, false) != null) {
            if (unattendedTicksLeft != budget) {
                unattendedTicksLeft = budget;
                setChanged();
            }
            return;
        }
        if (unattendedTicksLeft > 0) unattendedTicksLeft--;
    }

    private boolean isPlayerNearby(ServerLevel serverLevel) {
        if (simulatedPosition == null) return false;
        return serverLevel.getNearestPlayer(
                simulatedPosition.x, simulatedPosition.y, simulatedPosition.z,
                BOARDING_RADIUS, false) != null;
    }

    private void setState(FlightState newState) {
        this.state = newState;
        this.currentWaypointIndex = 0;
        this.stateEnteredTick = tickCounter;
        this.parkingAimFor = null;
        if (newState != FlightState.TAXI_OUT) crossingHoldLine = null;
        // Cleared rather than captured. The heading to hold during pushback
        // is the one that lines the aircraft up with the spur it is reversing
        // along, and that needs the spur - which is not known here. The
        // pushback branch works it out on its first tick, and this makes sure
        // it is asked to.
        pushbackHeading = null;
        // A rotorcraft going straight up or down holds the heading it had
        // on the way in - see verticalHeading.
        verticalHeading = (newState == FlightState.VERTICAL_CLIMB
                || newState == FlightState.VERTICAL_DESCENT
                || newState == FlightState.HOVERING)
                ? currentNoseFlat()
                : null;
        invalidatePath();
        // Each ground phase starts on the near side of the hold point again:
        // taxiing out hasn't been cleared onto the runway yet, and taxiing in
        // hasn't yet crossed back off it.
        if (newState == FlightState.TAXI_OUT || newState == FlightState.TAXI_IN) {
            this.clearedPastHoldShort = false;
        }
        setChanged();
        // Routine progress goes to the action bar, not chat. One plane
        // narrating every state change was tolerable; several of them turn
        // chat into a wall of telemetry, and the ATC screen is the place to
        // read what everything is doing. Chat is kept for things that need a
        // decision - refusals, and arriving somewhere.
        note(switch (newState) {
            case PUSHBACK -> "Pushing back from the gate.";
            case VERTICAL_CLIMB -> "Lifting off.";
            case VERTICAL_DESCENT -> "Descending onto the pad.";
            case HOVERING -> "Holding clear - pad occupied.";
            case TAKEOFF_ROLL -> "On the runway, taking off.";
            case CLIMB -> "Climbing to cruising altitude.";
            case CRUISE -> "Airborne, cruising toward destination.";
            case HOLDING -> "Entering the holding pattern - waiting for clearance.";
            case APPROACH -> "Cleared to land, on final approach.";
            case TAXI_IN -> "Landed, taxiing to gate.";
            default -> null;
        });
    }

    /**
     * The route for the current phase, worked out once instead of every tick.
     *
     * These paths don't change while a phase runs, but they were being
     * rebuilt on every single tick - and for taxiing that meant a full
     * Dijkstra over the ground network, with its maps and priority queue,
     * sixty times a second per aircraft. All of it immediately discarded.
     * Computing on entry and reusing turns the busiest allocation in the mod
     * into nothing.
     *
     * Invalidated by {@link #setState} and anywhere the route genuinely
     * changes mid-phase (crossing the hold line, for instance).
     */
    private List<BlockPos> path(java.util.function.Supplier<List<BlockPos>> compute) {
        if (cachedPath == null) cachedPath = compute.get();
        return cachedPath;
    }

    private void invalidatePath() {
        cachedPath = null;
    }

    /** Walks `targets` in order, one at a time, calling onFinished once the last is reached. */
    private void followWaypoints(List<BlockPos> targets, Runnable onFinished) {
        if (targets.isEmpty() || currentWaypointIndex >= targets.size()) {
            onFinished.run();
            return;
        }

        BlockPos target = targets.get(currentWaypointIndex);
        boolean isLast = currentWaypointIndex == targets.size() - 1;
        steeringToLastWaypoint = isLast;

        // Stop-and-pivot at a sharp corner was tried and reverted. The idea
        // was sound for one clean junction; the trigger (35 degrees) fired on
        // nearly every node of a taxiway actually drawn by hand-clicking a
        // map, 20+ points with the ordinary small jogs that come from that.
        // What should have been a couple of real corners was every corner,
        // and an aircraft stopping to rotate in place every few blocks reads
        // as broken rather than as a taxi. Corner-cutting handles all ground
        // turns again, the same as it does in the air.

        // Start the turn early on intermediate waypoints: cut the corner
        // before arriving so the craft eases onto the new leg, rather than
        // going to the point, stopping, and pivoting. The last waypoint still
        // has to be reached properly.
        //
        // This used to be airborne-only, on the reasoning that a taxiing
        // aircraft should track the painted line exactly. It cannot. An
        // intermediate node was the one thing on the ground that had to be
        // physically hit, and a contraption driven at full taxi speed
        // overshoots a small sphere, then has to turn back - and while it is
        // pointing the wrong way its throttle is at the misalignment floor,
        // a crawl. So it sat beside the node shaking, too slow to reach a
        // point it had already passed. Widening the sphere only moved the
        // size of contraption it happened to; the fix is not requiring the
        // hit at all. Aircraft do not stop at every taxiway node either -
        // they round the corner.
        if (!isLast && activeBody != null) {
            double distance = Math.sqrt(
                    Math.pow(target.getX() + 0.5 - simulatedPosition.x, 2)
                            + Math.pow(target.getZ() + 0.5 - simulatedPosition.z, 2));
            // Measure the leg being flown, so the corner cut is proportional
            // to it. A fixed radius is fine on long cruise legs and disastrous
            // on a tight holding pattern: at cruise speed it exceeded whole
            // pattern legs, so the plane "arrived" at every corner before
            // really flying toward it, cut the entire circuit, and reached the
            // final leg so badly placed it never captured it - going round
            // forever. Scaling to the leg means a small pattern simply gets
            // small anticipation rather than needing a minimum size.
            BlockPos previous = currentWaypointIndex > 0
                    ? targets.get(currentWaypointIndex - 1)
                    : BlockPos.containing(simulatedPosition);
            double legLength = horizontalDistance(previous, target);
            if (distance <= turnAnticipationRadius(legLength)) {
                currentWaypointIndex++;
                return;
            }
        }

        if (applyMotionTowards(target)) {
            currentWaypointIndex++;
            if (currentWaypointIndex >= targets.size()) onFinished.run();
        }
    }

    /**
     * How close counts as arriving, which is three different questions.
     *
     * Airborne is loosest, so a plane flies through its turns rather than
     * pivoting on each point.
     *
     * A taxiway node is tighter, because on the ground the drawn line is the
     * instruction - but not as tight as the stand. Intermediate nodes are
     * driven at full taxi speed with no deceleration, so a contraption
     * overshoots a small sphere, then has to turn back at the misalignment
     * throttle floor, which is a crawl. The result is an aircraft stopped on
     * the taxiway shaking at a node it cannot quite hit. The radius has to be
     * bigger than the distance it covers while turning around.
     *
     * The stand can afford to be tight because it is the last waypoint, and
     * the last waypoint is the one the aircraft decelerates into - so it
     * converges rather than overshooting, and parks on the gate node.
     */
    private double arrivalRadius() {
        if (!isGroundState()) return CRAFT_ARRIVAL_RADIUS;
        return steeringToLastWaypoint ? GROUND_PARKING_RADIUS : GROUND_ARRIVAL_RADIUS;
    }

    /**
     * How far out to begin cutting a corner: scaled to speed, because a
     * faster plane needs more room to come round, but never more than a
     * fraction of the leg it's actually flying, or it skips the leg entirely.
     */
    private double turnAnticipationRadius(double legLength) {
        // Floors on the radius that applies where the craft actually is, so
        // the anticipation can never be smaller than the distance at which
        // the waypoint would have counted as reached anyway - otherwise on
        // the ground the two rules fight and the tighter one wins, which is
        // the shaking this was meant to end.
        double cap = Math.max(arrivalRadius(), legLength * MAX_CORNER_CUT);
        return Math.min(currentTopSpeed() * TURN_ANTICIPATION_SECONDS, cap);
    }

    /**
     * Target speed for whatever the plane is doing now.
     *
     * Cruise speed is for cruising. Flying a holding pattern or an approach
     * at 24+ blocks/second means overshooting every turn and correcting back,
     * which looks nothing like an aircraft in a circuit - so the pattern and
     * the approach run at a slower fixed speed, or the schedule's cruise
     * speed if that's already slower.
     */
    private double currentTopSpeed() {
        if (state == FlightState.PUSHBACK) return groundSpeed() * PUSHBACK_SPEED_FRACTION;
        if (isGroundState()) return groundSpeed();
        if (state == FlightState.HOLDING || state == FlightState.APPROACH) {
            return Math.min(cruiseSpeed(), CRAFT_PATTERN_SPEED);
        }
        return cruiseSpeed();
    }

    /**
     * PROTOTYPE ONLY: advances {@link #simulatedPosition} toward `target`
     * at a fixed speed and reports whether it arrived this tick. This
     * stands in for actually moving a Create Aeronautics contraption,
     * which needs APIs from that mod this scaffold was written without
     * access to (see README "Before your first real build"). Everything
     * that CALLS this method - the state machine above - is the real
     * logic; only this one method needs to change to move a real plane
     * instead of a phantom position: look at how Create's own train
     * entities update their position each tick and apply the same delta
     * to the contraption here instead of to `simulatedPosition`.
     */
    private boolean applyMotionTowards(BlockPos target) {
        if (activeBody != null) return steerCraftTowards(target);
        return advanceSimulatedTowards(target);
    }


    /**
     * The point the craft's centre should be steered at, which is the
     * waypoint itself everywhere except the stand.
     *
     * Steering is done from the centre of mass, because that is what the
     * craft rotates about and measuring from anywhere else makes the
     * heading controller chase its own corrections. But a gate is not a
     * navigation point, it is where the aeroplane parks, and what should
     * end up on it is the Autopilot block - the part a player placed
     * deliberately, and the part that marks the aircraft on the stand.
     *
     * So for the last waypoint of a taxi-in the aim point is shifted by the
     * offset from the block to the centre, which puts the block on the gate
     * node while everything else still steers from the middle of the craft.
     * Computed every tick rather than cached because the offset is a world
     * vector: it rotates with the aircraft, so it is different on the way in
     * than it was on the way out.
     */
    private Vec3 aimPointFor(BlockPos target) {
        Vec3 waypoint = Vec3.atCenterOf(target);
        if (state != FlightState.TAXI_IN || !steeringToLastWaypoint) {
            parkingAimFor = null;
            return waypoint;
        }
        if (activeSubLevel == null) return waypoint;

        // The offset is a world vector: it turns with the aircraft, so it is
        // only valid for the heading it was measured at.
        //
        // Horizontal only. A gate is a spot on the ground, and the Autopilot
        // block generally sits above the craft's centre of mass - a 3D offset
        // put the aim point below the gate node, somewhere an aircraft on its
        // wheels can never reach.
        Vec3 blockPosition = activeSubLevel.logicalPose()
                .transformPosition(getBlockPos().getCenter());
        Vec3 liveOffset = simulatedPosition.subtract(blockPosition).multiply(1, 0, 1);

        if (!target.equals(parkingAimFor)) {
            parkingAimFor = target;
            parkingAimOffset = null;
        }

        // Live while there is still distance to run, frozen once close.
        //
        // Both halves are necessary and they fail in opposite directions.
        // Recomputing every tick makes the aim point orbit the gate as the
        // craft yaws - it steers at the point, which rotates it, which moves
        // the point. That feedback only runs away when the offset is large
        // compared to the distance left, which is to say near the stand.
        //
        // Freezing avoids the orbit, but a frozen offset is stale the moment
        // the aircraft turns. Freezing at the START of the final leg - which
        // is what this did - meant a stand approached round a corner had its
        // offset measured on the old heading, and the aircraft parked a full
        // offset-width to one side. Four or five blocks, into whatever was
        // parked next to it.
        //
        // So: freeze late. Far out the live offset is small next to the
        // distance and perfectly stable; by the time it is frozen the
        // aircraft is nearly straight on the stand and the heading it will
        // park on is the heading it already has.
        if (parkingAimOffset == null) {
            double toGate = Math.sqrt(
                    Math.pow(waypoint.x - simulatedPosition.x, 2)
                            + Math.pow(waypoint.z - simulatedPosition.z, 2));
            if (toGate > PARKING_FREEZE_DISTANCE) return waypoint.add(liveOffset);
            parkingAimOffset = liveOffset;
        }
        return waypoint.add(parkingAimOffset);
    }

    /** How close to runway height counts as landed. */
    private static final double TOUCHDOWN_TOLERANCE = 1.5;
    /** How far below the aircraft's underside to look for ground. Half a
     *  block: close enough that it means "on it" rather than "over it". */
    private static final double TOUCHDOWN_GROUND_PROBE = 0.5;


    /**
     * Has the aircraft actually got down onto the runway?
     *
     * Only asked of the last waypoint of an approach, and it exists because
     * arrival is a sphere. The airborne radius is six blocks in three
     * dimensions, so a plane could satisfy "reached the touchdown point"
     * while still well above it - and the state it moves into next is
     * TAXI_IN, which deliberately commands nothing vertical and leaves
     * height to gravity and the wheels. The result was an aeroplane landing
     * a couple of blocks up, sitting there, and then dropping the rest of
     * the way the moment it started taxiing.
     *
     * The settled test is the escape hatch. If the drawn runway height is
     * below the surface actually built - easy to do, the waypoint carries
     * whatever Y it was drawn at - then the craft comes to rest on the real
     * runway with the target still under it and would never close that gap.
     * Resting on something with no vertical motion is landed, whatever the
     * map says.
     */
    private boolean touchedDown(Vec3 delta) {
        // Both ways of arriving on the ground, not just the aeroplane one.
        // A rotorcraft descends straight onto its pad without going through
        // followWaypoints at all, so it never had steeringToLastWaypoint set
        // and this check passed it straight through - which is why the
        // helicopter kept finishing its landing a few blocks up.
        boolean landing = (state == FlightState.APPROACH && steeringToLastWaypoint)
                || state == FlightState.VERTICAL_DESCENT;
        if (!landing) return true;

        double above = -delta.y;
        if (above <= TOUCHDOWN_TOLERANCE) return true;

        // Otherwise: is there actually ground under the wheels?
        //
        // This used to ask whether the craft had stopped descending, which
        // cannot tell an aircraft resting on a runway from one hanging
        // motionless in the air - and a rigid body that has been put to
        // sleep reports exactly zero vertical velocity while doing the
        // latter. So a landing completed two blocks up, the aircraft taxied
        // on nothing, and it dropped whenever something disturbed the body
        // again.
        //
        // The escape hatch is still needed: a runway waypoint carries
        // whatever Y it was drawn at, which can sit below the surface
        // actually built, and then the craft comes to rest on the real
        // runway with its target still underneath it. Asking the world what
        // is beneath the aircraft answers that without caring where the map
        // says the runway is, or what the physics engine is doing.
        if (activeSubLevel == null || simulatedPosition == null) return false;
        if (!(activeSubLevel.getLevel() instanceof ServerLevel parent)) return false;

        double underside = activeSubLevel.boundingBox().minY();
        BlockPos beneath = BlockPos.containing(
                simulatedPosition.x, underside - TOUCHDOWN_GROUND_PROBE, simulatedPosition.z);
        return !parent.getBlockState(beneath).isAir();
    }

    /** How far ahead to look for something to run into, on top of the
     *  aircraft's own reach. */
    private static final double PROXIMITY_STOP_BLOCKS = 6.0;

    /** How often a held aircraft says why, in ticks. */
    private static final int PROXIMITY_REPORT_TICKS = 60;

    /** How long to wait for something in the way before going anyway - eight
     *  seconds. Long enough to let a taxiing aircraft clear, short enough
     *  that a stale roster entry does not close the airport. */
    private static final int PROXIMITY_MAX_WAIT_TICKS = 160;

    /** When the current hold began, or -1 when not held. */
    private transient int blockedSinceTick = -1;

    /** How far off dead-ahead still counts as being in the way - about 60
     *  degrees either side. Wide, because a contraption is wide: something
     *  beside the nose is still something the wing will reach. */
    private static final double PROXIMITY_AHEAD_COS = 0.5;

    /** Aircraft further apart than this vertically are not in each other's
     *  way, whatever the plan view says - one is flying over the other. */
    private static final double PROXIMITY_HEIGHT_BLOCKS = 8.0;

    /**
     * Is there another aircraft in the way?
     *
     * The clearance system reserves ROUTES - one aircraft on the taxiway,
     * one on the runway - and that is genuinely strict: two aircraft cannot
     * be taxiing at the same airport at once. What it does not reserve is
     * SPACE. An aircraft parked at a gate has given back every lease it
     * held, because it is not going anywhere, so nothing marks the ground it
     * is standing on as occupied. A taxi route that passes an occupied stand
     * therefore drives straight through it, and no amount of hold-line
     * drawing prevents that - the collision is with something the booking
     * system does not consider traffic at all.
     *
     * So this looks at where aircraft actually are rather than at what they
     * have booked. It catches parked aircraft, aircraft under someone else's
     * control, and anything else on the roster, and it does not care how the
     * airport was drawn.
     *
     * Deliberately only a stop. Steering around an obstacle needs somewhere
     * to steer to, and on a taxiway there generally is not one; stopping and
     * waiting is both what a real aircraft does and the option that cannot
     * make things worse.
     */
    private boolean blockedAhead(ServerLevel level, Vec3 heading) {
        if (simulatedPosition == null || planeId == null) return false;

        String dimension = level.dimension().location().toString();
        double range = craftReach() + PROXIMITY_STOP_BLOCKS;
        AirportRegistry registry = AirportRegistry.get(level);
        long now = level.getGameTime();

        for (AirportRegistry.KnownAircraft other : registry.known()) {
            if (other.planeId().equals(planeId)) continue;
            if (!other.dimension().equals(dimension)) continue;

            // Everything on the roster counts, reporting or not - see
            // blockedTooLong for why this cannot simply skip the quiet ones.

            BlockPos at = other.position();
            if (Math.abs(at.getY() - simulatedPosition.y) > PROXIMITY_HEIGHT_BLOCKS) continue;

            double dx = at.getX() - simulatedPosition.x;
            double dz = at.getZ() - simulatedPosition.z;
            double distance = Math.sqrt(dx * dx + dz * dz);
            if (distance > range || distance < 1.0e-6) continue;

            // Only what is in front. Something already behind has been
            // passed, and stopping for it would strand the aircraft.
            if ((dx * heading.x + dz * heading.z) / distance >= PROXIMITY_AHEAD_COS) return true;
        }
        return false;
    }
    /**
     * Flies the real craft toward a waypoint by nudging its velocity, rather
     * than by setting its position.
     *
     * Deliberately a velocity controller and not a teleport: Sable is running
     * a rigid-body simulation, and overwriting the transform each tick would
     * fight it (and throw away collisions, and look wrong). Steering by
     * velocity correction leaves the physics engine in charge of how the
     * craft actually gets there. The gain is intentionally gentle - a big
     * correction on a heavy contraption reads as a lurch.
     */
    private boolean steerCraftTowards(BlockPos target) {
        Vec3 position = simulatedPosition;
        Vec3 delta = aimPointFor(target).subtract(position);
        double distance = delta.length();

        // A new waypoint starts with no history, or the check below would
        // read "further than last time" off the point we were flying to
        // before and count the new one as already reached.
        if (!target.equals(lastWaypointTarget)) {
            lastWaypointTarget = target;
            lastWaypointDistance = Double.MAX_VALUE;
        }

        // Arrival is a sphere, and a sphere can be jumped clean over: one
        // long physics step - a server hitch, a chunk load - moves the craft
        // further than the radius and it never registers, so it turns around
        // and comes back for a point it has already passed. Receding from a
        // waypoint it had got close to counts as reaching it.
        //
        // Parking is the exception. Anywhere else, overshooting a point and
        // carrying on is right - the aircraft is on its way somewhere else
        // anyway. At the stand there is nowhere else to be, and accepting
        // the overshoot means calling it parked while five blocks past the
        // gate and still moving away from it. So the last ground waypoint
        // has to be genuinely reached, not merely approached and abandoned;
        // an aircraft that sails past its stand comes round and settles on
        // it, which is what parking at a gate is.
        double passedWithin = isGroundState() && steeringToLastWaypoint
                ? arrivalRadius()
                : arrivalRadius() * 2.5;
        boolean passed = distance > lastWaypointDistance
                && lastWaypointDistance <= passedWithin;

        // Arriving is a 2D question on the ground, the same way steering
        // already is. A taxiing aircraft's height above a waypoint drawn at
        // the station's level is not something it can do anything about -
        // it is on its wheels - so counting that gap toward the arrival
        // radius means it can be permanently short of a waypoint it is
        // sitting on top of. That is worst at the stand, which has the
        // tightest radius of all.
        double arrivalDistance = isGroundState()
                ? Math.sqrt(delta.x * delta.x + delta.z * delta.z)
                : distance;
        if ((arrivalDistance <= arrivalRadius() || passed) && touchedDown(delta)) {
            pitchDegrees = 0;
            lastWaypointTarget = null;
            lastWaypointDistance = Double.MAX_VALUE;
            return true;
        }
        lastWaypointDistance = distance;

        Vec3 heading = delta.normalize();
        boolean onGround = isGroundState();

        if (onGround) {
            // Taxiing is a 2D problem - let gravity and the wheels own the
            // vertical axis rather than steering into or out of the ground.
            double flat = Math.sqrt(heading.x * heading.x + heading.z * heading.z);
            if (flat < 1.0e-4) return true;
            heading = new Vec3(heading.x / flat, 0, heading.z / flat);
        } else {
            // Same 30-degree limit as the simulation, applied to the
            // direction we're asking for rather than to a position step.
            double horizontal = Math.sqrt(heading.x * heading.x + heading.z * heading.z);
            if (horizontal > 1.0e-4) {
                double maxVertical = horizontal * MAX_PITCH_TANGENT;
                if (Math.abs(heading.y) > maxVertical) {
                    heading = new Vec3(heading.x, Math.copySign(maxVertical, heading.y), heading.z).normalize();
                }
            }
        }

        // Ease off on the way in so it settles on the waypoint instead of
        // overshooting and having to come back.
        // Only ease off for a waypoint the plane actually has to stop at.
        // Braking for every point in the route is what made it slow down,
        // arrive, and then turn sharply - a plane passing a turn point should
        // carry its speed through the corner.
        double topSpeed = currentTopSpeed();
        double speed;
        if (!steeringToLastWaypoint) {
            speed = topSpeed;
        } else if (isGroundState()) {
            // Roll onto a stand rather than driving at it and stopping dead.
            //
            // The airborne profile eases off toward zero speed at zero
            // distance - but an aircraft does not park at zero distance, it
            // parks when it reaches the arrival radius, and it was still
            // doing about a block and a half a second when it got there. The
            // parking brake then took that out in one go, which is the lurch
            // at the end of a taxi.
            //
            // Measuring the run-down against the distance still to GO, rather
            // than to the gate node itself, means the speed is genuinely
            // trailing off as it arrives. The creep term is what stops it
            // asymptotically never quite getting there.
            double toGo = Math.max(0.0, arrivalDistance - arrivalRadius());
            speed = Math.min(topSpeed, toGo * GROUND_PARKING_GAIN + PARKING_CREEP_SPEED);
        } else {
            speed = Math.min(topSpeed, distance * CRAFT_APPROACH_GAIN);
        }
        speed *= alignmentFactor(heading);

        // Whatever the booking system says, do not drive into anything.
        //
        // Applied last so it overrides every other reason to be moving. The
        // aircraft still steers and still holds its attitude - it is stopping,
        // not shutting down - and it starts again on its own the moment the
        // way is clear.
        if (onGround && activeSubLevel != null
                && activeSubLevel.getLevel() instanceof ServerLevel parent
                && blockedAhead(parent, heading)) {
            if (blockedSinceTick < 0) blockedSinceTick = tickCounter;

            // Give way, but never for good.
            //
            // The roster is written down and survives the world, so an
            // aircraft that left without its Autopilot block being broken
            // properly - disassembled, WorldEdited away - leaves an entry
            // behind at its last position forever. Treating the roster as
            // physical turns that ghost into a permanent roadblock, which is
            // exactly what it did: traffic queued behind an aeroplane that
            // was not there.
            //
            // Skipping aircraft that are not reporting looks like the fix and
            // is not safe. A genuinely parked craft may not be physics-ticked
            // at all, and the report comes from that tick - so "quiet" covers
            // both the ghost and a real aircraft sitting on the taxiway, and
            // guessing wrong the other way is a collision. Nothing available
            // here separates them reliably.
            //
            // A timeout does not have to. Wait, because it is probably real;
            // then go, because it might not be. A ghost clears itself after a
            // few seconds, and a real aircraft genuinely parked in the way is
            // a layout problem that no amount of waiting was going to fix -
            // so say so rather than queue behind it until the world ends.
            if (tickCounter - blockedSinceTick < PROXIMITY_MAX_WAIT_TICKS) {
                speed = 0;
                if (every(PROXIMITY_REPORT_TICKS)) note("Holding - aircraft ahead.");
            } else if (every(PROXIMITY_REPORT_TICKS)) {
                message("Something is parked in the way and has not moved - going around it. "
                        + "If nothing is there, the tower is showing an aircraft that has gone.");
            }
        } else {
            blockedSinceTick = -1;
        }

        Vec3 desired = heading.scale(speed);

        Vector3dc v = activeBody.getLinearVelocity();
        // Correct a fixed fraction of the error per SECOND rather than per
        // call. At the nominal 20 ticks a second this is exactly the old
        // behaviour; when the server is running long steps it stops the
        // craft steering sluggishly just because it is being asked less
        // often. Capped at 1 so it converges instead of overshooting.
        double gain = Math.min(1.0, CRAFT_STEER_GAIN * physicsStepSeconds / NOMINAL_STEP_SECONDS);
        Vec3 correction = desired.subtract(new Vec3(v.x(), v.y(), v.z())).scale(gain);

        // On the ground, leave the vertical axis alone entirely.
        //
        // The heading has its vertical component zeroed for ground states,
        // meant as "taxiing is a 2D problem, height is for gravity and the
        // wheels". In a velocity controller it means a DESIRED vertical
        // velocity of zero - and asking for zero vertical velocity is asking
        // to cancel gravity. The aircraft is then held at whatever height it
        // arrived at: touching down two blocks up and taxiing along on
        // nothing until something interrupts the correction and it drops.
        //
        // The unpowered branch immediately below already does exactly this,
        // with the same multiply, for the same reason - the correct handling
        // was eight lines further down the method the whole time.
        if (onGround) correction = correction.multiply(1, 0, 1);

        // Unpowered: steer, but don't drive. Attitude control below still
        // runs - an aircraft losing its engine keeps its wings level - but
        // nothing accelerates the craft or holds it up, so it coasts and
        // descends the way an unpowered aircraft should. Braking is still
        // allowed, or an aircraft that ran dry on the taxiway would be
        // unable to stop.
        if (!hasPowerNow) {
            boolean slowingDown = correction.dot(new Vec3(v.x(), v.y(), v.z())) < 0;
            correction = slowingDown ? correction.multiply(1, 0, 1) : Vec3.ZERO;
        }

        // Going straight up or down, ease off sideways.
        //
        // A rotorcraft or airship carrying sails makes its own forward thrust,
        // and it does not stop making it because the autopilot would rather
        // hold station. Correcting that away at full gain on every physics
        // tick is a controller fighting a constant disturbance: the craft is
        // shoved back, the sails push again, and the result is a visible
        // judder all the way down.
        //
        // Inside the deadband nothing is corrected at all, so a little drift
        // is simply allowed. Beyond it the correction returns gently. The
        // vertical axis keeps full authority throughout - that is the one
        // actually flying the manoeuvre, and a soft descent rate would be a
        // real problem rather than a cosmetic one.
        if (isVerticalManoeuvre()) {
            double driftX = position.x - (target.getX() + 0.5);
            double driftZ = position.z - (target.getZ() + 0.5);
            double drift = Math.sqrt(driftX * driftX + driftZ * driftZ);
            // Graded, not simply on or off. Full authority while genuinely
            // off course, or a craft under its own thrust would never make it
            // to the pad in the first place - it would drift away at a third
            // of the strength needed to bring it back. Softened only in the
            // endgame, where the judder actually happens.
            double sideways;
            if (drift <= VERTICAL_DRIFT_DEADBAND_BLOCKS) {
                sideways = 0.0;
            } else if (drift >= VERTICAL_FULL_AUTHORITY_BLOCKS) {
                sideways = 1.0;
            } else {
                sideways = VERTICAL_SIDEWAYS_GAIN_SCALE;
            }
            correction = new Vec3(correction.x * sideways, correction.y, correction.z * sideways);
        }

        // Pushing back: hold the heading it started with and roll backwards.
        // Steering toward the direction of travel would have the aircraft
        // pirouette on the stand - but steering nothing at all, which is what
        // this did before, let it spin freely off its ground contacts. It
        // holds a heading now rather than merely declining to chase one.
        Vector3d spin;
        if (state == FlightState.PUSHBACK) {
            spin = pushbackHeading != null
                    ? angularCorrectionTowards(pushbackHeading)
                    : levelOnlyCorrection();
        } else if (isVerticalManoeuvre() && verticalHeading != null) {
            // Going straight down, the direction to the target has no
            // horizontal component worth reading - see verticalHeading.
            spin = angularCorrectionTowards(verticalHeading);
        } else {
            spin = angularCorrectionTowards(heading);
        }
        activeBody.addLinearAndAngularVelocity(
                new Vector3d(correction.x, correction.y, correction.z), spin);

        double headingHorizontal = Math.sqrt(heading.x * heading.x + heading.z * heading.z);
        pitchDegrees = headingHorizontal > 1.0e-4
                ? (float) Math.toDegrees(Math.atan2(heading.y, headingHorizontal))
                : 0;
        return false;
    }

    /**
     * How much of the commanded speed to actually apply, based on how well
     * the nose is already lined up with where we're going.
     *
     * Steering was pushing the craft along the path regardless of which way
     * it faced, so any time the turn lagged the heading, the plane slid
     * sideways. Aircraft don't: they have to be pointing roughly where
     * they're going to make progress. Backing off the throttle while badly
     * misaligned lets the turn catch up first, which is also what stops the
     * craft carving sideways out of a corner.
     */
    private double alignmentFactor(Vec3 heading) {
        if (activeSubLevel == null) return 1.0;

        Quaterniondc orientation = activeSubLevel.logicalPose().orientation();
        Direction facing = getBlockState().hasProperty(AutopilotBlock.FACING)
                ? getBlockState().getValue(AutopilotBlock.FACING)
                : Direction.NORTH;
        Vector3d nose = orientation.transform(
                new Vector3d(facing.getStepX(), facing.getStepY(), facing.getStepZ()));

        double noseLen = Math.sqrt(nose.x * nose.x + nose.z * nose.z);
        double headLen = Math.sqrt(heading.x * heading.x + heading.z * heading.z);
        if (noseLen < 1.0e-6 || headLen < 1.0e-6) return 1.0;

        double dot = (nose.x * heading.x + nose.z * heading.z) / (noseLen * headLen);
        // Reversing off a stand is nose-backwards on purpose, so a dot of -1
        // there means perfectly aligned, not perfectly wrong. Without this
        // the whole pushback ran at the misalignment floor - a crawl - which
        // only became obvious once pushback covered the full gate spur.
        if (state == FlightState.PUSHBACK) dot = Math.abs(dot);
        // 1 when pointing straight at it, tapering to a crawl when sideways -
        // never zero, or a craft that starts badly aligned could never build
        // the speed it needs for the turn to bite.
        return Math.max(MIN_MISALIGNED_THROTTLE, dot);
    }

    /** Hold the current heading, just keep the craft level and stop it
     *  spinning - used while reversing off a stand. */
    private Vector3d levelOnlyCorrection() {
        if (activeSubLevel == null || activeBody == null) return new Vector3d();
        Vector3d nose = noseVector();
        Quaterniondc orientation = activeSubLevel.logicalPose().orientation();
        Vector3d up = orientation.transform(new Vector3d(0, 1, 0));
        // Target heading == current heading, so only the roll/pitch levelling
        // terms do anything.
        return attitudeCorrection(nose, up, new Vector3d(nose), true);
    }

    /** The craft's nose in world space, from the Autopilot block's facing
     *  turned by the craft's own orientation. */
    private Vector3d noseVector() {
        Quaterniondc orientation = activeSubLevel.logicalPose().orientation();
        Direction facing = getBlockState().hasProperty(AutopilotBlock.FACING)
                ? getBlockState().getValue(AutopilotBlock.FACING)
                : Direction.NORTH;
        return orientation.transform(
                new Vector3d(facing.getStepX(), facing.getStepY(), facing.getStepZ()));
    }

    /**
     * The heading to hold while reversing off a stand.
     *
     * Pushback used to steer no heading at all: the attitude call passed the
     * craft's own nose as the target, so the error was exactly zero by
     * construction and the yaw term could never ask for anything. Telemetry
     * showed what that costs - every pushback reading had yawErr=0.000 while
     * the craft rotated at up to 2.3 radians a second. Dragging a
     * contraption backwards over its ground contacts generates yaw torque,
     * and nothing was holding it straight.
     *
     * It then left pushback pointing over a hundred degrees off and handed
     * TAXI_OUT a recovery to fly, which is the spinning that got reported -
     * and why chasing it in the taxi controller never worked. That
     * controller was fine. The readings right after show it closing a 127
     * degree error smoothly, every tick.
     *
     * Holding the heading pushback began with keeps the original intent -
     * the nose does not swing round to face the direction of travel, the
     * aircraft still tracks backwards - while giving the yaw axis something
     * to defend. Which is what a tug does.
     */
    @org.jetbrains.annotations.Nullable
    private transient Vec3 pushbackHeading;


    /**
     * Point the nose directly away from the spot the aircraft is reversing
     * toward, so it backs along the spur rather than along its own axis.
     *
     * Computed once per pushback and then held, for the same reason the
     * parking offset is: recomputing a heading that the aircraft's own
     * rotation feeds into is how a controller ends up chasing itself. Once
     * is enough here anyway - the spur does not move.
     */
    private void aimPushbackAwayFrom(BlockPos back) {
        if (simulatedPosition == null) return;
        double dx = simulatedPosition.x - (back.getX() + 0.5);
        double dz = simulatedPosition.z - (back.getZ() + 0.5);
        double length = Math.sqrt(dx * dx + dz * dz);
        if (length < 1.0) return;   // too close to say which way that is
        pushbackHeading = new Vec3(dx / length, 0, dz / length);
    }
    private void capturePushbackHeading() {
        pushbackHeading = currentNoseFlat();
    }

    /** The craft's nose, flattened and normalised, or null if it is pointing
     *  straight up or down and has no heading worth the name. */
    @org.jetbrains.annotations.Nullable
    private Vec3 currentNoseFlat() {
        if (activeSubLevel == null) return null;
        Vector3d nose = noseVector();
        double flat = Math.sqrt(nose.x * nose.x + nose.z * nose.z);
        return flat < 1.0e-4 ? null : new Vec3(nose.x / flat, 0, nose.z / flat);
    }

    /**
     * The heading to hold while going straight up or down.
     *
     * A rotorcraft descending onto a pad is travelling almost entirely
     * vertically, so the horizontal part of "the direction to the target" is
     * a fraction of a block of drift - which is to say noise. Deriving a
     * heading from it has the aircraft chase a bearing that swings at random,
     * and it spins over its own pad instead of settling on it.
     *
     * The existing guard anticipated this and only catches an exactly zero
     * horizontal component, which never happens; a tenth of a block sails
     * past it. But widening the guard is not the answer either, because
     * falling into it means a yaw error of zero, and a yaw error of zero
     * means no authority to hold the heading with - which is how pushback
     * came to spin freely off its ground contacts.
     *
     * So the same answer as pushback: capture a heading on the way in and
     * defend that instead. A helicopter coming down on a pad keeps the
     * heading it approached with, which is both stable and what a real one
     * does.
     */
    @org.jetbrains.annotations.Nullable
    private transient Vec3 verticalHeading;

    /** Straight up, straight down, or holding station - the manoeuvres where
     *  the craft has no forward flight to speak of. */
    private boolean isVerticalManoeuvre() {
        return state == FlightState.VERTICAL_CLIMB
                || state == FlightState.VERTICAL_DESCENT
                || state == FlightState.HOVERING;
    }

    /** Moving about on the ground between a gate and a runway - the phases
     *  where an aircraft holds chunks but nothing guarantees it gets
     *  anywhere. The takeoff roll is left out: it is short, fast, and ends
     *  in the air. */
    private boolean isTaxiing() {
        return state == FlightState.PUSHBACK
                || state == FlightState.TAXI_OUT
                || state == FlightState.TAXI_IN;
    }

    /** See GroundStall. Somebody nearby, or a tower wake still running,
     *  counts as attended. */
    private boolean groundStalled(ServerLevel serverLevel) {
        boolean attended = serverLevel.getNearestPlayer(
                simulatedPosition.x, simulatedPosition.y, simulatedPosition.z,
                UNATTENDED_PLAYER_RADIUS, false) != null
                || FleetWake.isWoken(serverLevel.getServer(), planeId());
        return groundStall.update(simulatedPosition.x, simulatedPosition.z,
                serverLevel.getGameTime(), attended,
                SkyportConfig.groundStallMinutes * 60L * 20L);
    }

    private boolean isGroundState() {
        return state == FlightState.PUSHBACK
                || state == FlightState.TAXI_OUT
                || state == FlightState.TAKEOFF_ROLL
                || state == FlightState.TAXI_IN
                || state == FlightState.WAITING;
    }

    /**
     * Turns the craft to point where it's going, and keeps its wings level.
     *
     * Without this the autopilot only pushed the craft around, leaving it to
     * fly sideways in whatever attitude it happened to hold. The actual
     * control is in {@link #attitudeCorrection}; this works out the nose and
     * up vectors and the heading to aim for.
     */
    private Vector3d angularCorrectionTowards(Vec3 heading) {
        if (activeSubLevel == null) return new Vector3d();

        Quaterniondc orientation = activeSubLevel.logicalPose().orientation();
        Direction facing = getBlockState().hasProperty(AutopilotBlock.FACING)
                ? getBlockState().getValue(AutopilotBlock.FACING)
                : Direction.NORTH;

        Vector3d nose = orientation.transform(
                new Vector3d(facing.getStepX(), facing.getStepY(), facing.getStepZ()));
        Vector3d up = orientation.transform(new Vector3d(0, 1, 0));

        // On the ground a plane yaws flat; it doesn't pitch its nose down to
        // chase a waypoint that happens to sit below it.
        boolean onGround = isGroundState();
        Vector3d target = new Vector3d(heading.x, onGround ? 0 : heading.y, heading.z);
        if (target.lengthSquared() < 1.0e-8) return new Vector3d();
        target.normalize();

        return attitudeCorrection(nose, up, target, onGround);
    }

    /**
     * Drives the craft's attitude by controlling yaw, pitch and roll
     * separately, rather than by the shortest rotation from its nose to the
     * target heading.
     *
     * The shortest-arc version banked into turns and sometimes wedged: for a
     * turn approaching 180 degrees the two vectors are nearly opposite, and
     * the shortest arc between nearly-opposite vectors has an essentially
     * arbitrary axis - frequently a roll. Planes don't turn like that. They
     * yaw about vertical, pitch about the wing axis, and hold the wings
     * level, which is what these three independent terms do.
     *
     * Roll is always commanded to zero, in the air as well as on the ground.
     * Correcting only the roll RATE (what the ground path did before) leaves
     * a craft that started out banked staying banked - which is exactly the
     * "took off banked 20 degrees" case.
     */
    private Vector3d attitudeCorrection(Vector3d nose, Vector3d up, Vector3d target, boolean onGround) {
        Vector3d worldUp = new Vector3d(0, 1, 0);

        double flatLen = Math.sqrt(nose.x * nose.x + nose.z * nose.z);
        if (flatLen < 1.0e-6) return new Vector3d(); // pointing straight up/down; nothing sane to yaw about

        // --- yaw: turn about the world vertical, always the short way round.
        //
        // A straight-up or straight-down target has no heading to speak of,
        // and atan2(0, 0) quietly answers "north" - so a descending helicopter
        // was being told to swing its nose round to face north, and to bank
        // into that turn, which is exactly the wobble you'd see on the way
        // down. With no horizontal component there is nothing to aim at, so
        // hold whatever heading the craft already has.
        double targetFlat = Math.sqrt(target.x * target.x + target.z * target.z);
        double yawError = 0;
        if (targetFlat > 1.0e-4) {
            double noseYaw = Math.atan2(nose.x / flatLen, nose.z / flatLen);
            double targetYaw = Math.atan2(target.x, target.z);
            yawError = Math.atan2(Math.sin(targetYaw - noseYaw), Math.cos(targetYaw - noseYaw));
        }

        // --- pitch: about the craft's wing axis. Level on the ground.
        double nosePitch = Math.asin(Math.max(-1, Math.min(1, nose.y)));
        // Level on the ground, and level on the way down: a plane on final
        // holds its attitude and descends, rather than aiming its nose at the
        // threshold. Only the climb actually pitches.
        boolean holdLevel = onGround || state == FlightState.APPROACH;
        double targetPitch;
        if (craftType().isVertical()) {
            // A helicopter tips its nose down to push itself along, and holds
            // that attitude in the cruise; an airship just floats level. Both
            // stay level going straight up or down, where there's no forward
            // motion to lean into.
            boolean movingAlong = state == FlightState.CRUISE;
            targetPitch = (movingAlong && craftType() == CraftType.HELICOPTER)
                    ? -Math.toRadians(HELI_CRUISE_PITCH_DEGREES)
                    : 0;
        } else {
            targetPitch = holdLevel ? 0 : Math.asin(Math.max(-1, Math.min(1, target.y)));
        }
        double pitchError = targetPitch - nosePitch;

        Vector3d right = new Vector3d(nose).cross(worldUp);
        if (right.lengthSquared() < 1.0e-8) return new Vector3d();
        right.normalize();

        // --- roll: hold the wings level, except in a turn.
        //
        // Airborne, bank into the turn by an amount proportional to how hard
        // we're turning - a plane that changes heading with its wings dead
        // level looks like it's sliding sideways through the air. Kept well
        // short of a real aerobatic bank: enough to read as an aeroplane, not
        // enough to look like it's falling out of the sky. On the ground the
        // target stays zero, since a taxiing plane has wheels, not wings.
        Vector3d idealUp = new Vector3d(right).cross(nose).normalize();
        double actualRoll = Math.atan2(up.dot(right), up.dot(idealUp));
        double desiredRoll = onGround ? 0
                : Math.max(-MAX_BANK_RADIANS, Math.min(MAX_BANK_RADIANS, -yawError * BANK_PER_YAW_ERROR));
        double rollError = actualRoll - desiredRoll;

        Vector3d noseUnit = new Vector3d(nose).normalize();
        double rollGain = onGround ? GROUND_LEVEL_GAIN : TURN_GAIN;

        // Yaw is gentler on the ground, and stops entirely once close.
        //
        // In the air a craft turns against nothing, so a stiff gain simply
        // turns it. On the ground it is turning a heavy contraption against
        // friction: the command builds until the craft breaks grip, it swings
        // past the heading, the error reverses, and the same thing happens the
        // other way. That is the shake, and it appears exactly when the
        // aircraft has a turn to make - worst just after pushback, which is a
        // half-turn from a standstill.
        //
        // The deadzone is the other half. Without one there is no heading
        // error small enough to be left alone, so a craft that has arrived on
        // its heading keeps being nudged either side of it forever. A couple
        // of degrees is far below what anyone can see on a taxiway.
        double yawGain = onGround ? GROUND_YAW_GAIN : TURN_GAIN;
        double yawCommand = Math.abs(yawError) < YAW_DEADZONE_RADIANS ? 0 : yawError * yawGain;

        Vector3d desiredSpin = new Vector3d();
        desiredSpin.fma(clampRate(yawCommand), worldUp);
        desiredSpin.fma(clampRate(pitchError * rollGain), right);
        desiredSpin.fma(clampRate(-rollError * rollGain), noseUnit);

        // Correct a fraction of the error per SECOND, not per call - the same
        // treatment the linear steering already gets, and for the same
        // reason. A flat per-call fraction means the turn is driven harder
        // the more often this happens to run, so on a server with uneven
        // steps the craft over-corrects on a long tick, overshoots the
        // heading, over-corrects back, and sits there oscillating. That is
        // the shaking: not a waypoint it cannot reach, a heading it cannot
        // settle on. It shows up worst just after pushback, where the
        // aircraft is pointing backwards and has a full half-turn to make at
        // the misalignment throttle floor, so it is turning almost in place
        // with nothing but this loop to damp it.
        //
        // Capped at 1 so it converges rather than overshooting when a step
        // runs long.
        double damping = onGround ? GROUND_TURN_DAMPING : TURN_DAMPING;
        double gain = Math.min(1.0, damping * physicsStepSeconds / NOMINAL_STEP_SECONDS);

        Vector3dc current = activeBody.getAngularVelocity();

        // Behind the telemetry switch, off by default, because a craft that
        // will not settle on a heading cannot be diagnosed by watching it.
        // Four attempts at the ground shake were spent on the pathing before
        // it was clear the aircraft was reaching its waypoints perfectly well
        // and simply could not hold an attitude. These are the three axes and
        // the step length, which is the whole state this controller has: if
        // one error term is swinging sign every reading, that axis is
        // ringing, and if the step length is jumping around then the loop is
        // being asked at a rate it cannot damp.
        if (onGround && SkyportConfig.telemetry && every(20)) {
            // noseYaw and targetYaw are logged separately, not just their
            // difference, because the difference is what is behaving
            // impossibly: the craft rotates steadily and the error does not
            // move. That can only happen if the controller's picture of the
            // craft rotates with it, and these two say which half is at
            // fault. A noseYaw that does not change while spin is 0.8 rad/s
            // means the orientation being read is stale - the aircraft is
            // turning and the autopilot cannot see it. A noseYaw that tracks
            // while targetYaw follows it round means the aim point is moving
            // with the craft, and the reference position is the problem.
            double noseYawLog = Math.atan2(nose.x, nose.z);
            double targetYawLog = Math.atan2(target.x, target.z);
            Skyport.LOGGER.info(
                    "[turn] {} state={} yawErr={} noseYaw={} targetYaw={} spin=({}, {}, {}) pos=({}, {}) step={}s",
                    callsign(), state,
                    String.format("%.3f", yawError),
                    String.format("%.3f", noseYawLog),
                    String.format("%.3f", targetYawLog),
                    String.format("%.3f", current.x()), String.format("%.3f", current.y()),
                    String.format("%.3f", current.z()),
                    String.format("%.1f", simulatedPosition == null ? 0 : simulatedPosition.x),
                    String.format("%.1f", simulatedPosition == null ? 0 : simulatedPosition.z),
                    String.format("%.4f", physicsStepSeconds));
        }

        return desiredSpin.sub(current.x(), current.y(), current.z()).mul(gain);
    }

    private static double clampRate(double rate) {
        return Math.max(-MAX_TURN_RATE_RAD_PER_SEC, Math.min(MAX_TURN_RATE_RAD_PER_SEC, rate));
    }

    private boolean advanceSimulatedTowards(BlockPos target) {
        Vec3 targetCenter = Vec3.atCenterOf(target);
        Vec3 delta = targetCenter.subtract(simulatedPosition);
        double distance = delta.length();
        if (distance <= ARRIVAL_RADIUS) {
            simulatedPosition = targetCenter;
            pitchDegrees = 0;
            return true;
        }

        Vec3 step = delta.normalize().scale(Math.min(SIMULATED_SPEED_BLOCKS_PER_TICK, distance));

        // Cap how steeply the plane climbs or descends: a plane gains
        // altitude by nosing up and covering ground, not by rising
        // vertically, so the vertical part of each step is limited to what
        // MAX_PITCH_DEGREES allows for the ground distance covered.
        //
        // Only while there is ground left to cover, though. Capping against
        // the step's own horizontal component deadlocks: as the plane closes
        // on a target that is mostly above or below it, the horizontal
        // component shrinks, which shrinks the allowed climb rate, which
        // leaves it hovering just short of altitude forever. Once it's
        // effectively over the target, let it close the remaining height.
        double horizontalToTarget = Math.sqrt(delta.x * delta.x + delta.z * delta.z);
        double stepHorizontal = Math.sqrt(step.x * step.x + step.z * step.z);
        if (horizontalToTarget > 1.0) {
            double maxVertical = stepHorizontal * MAX_PITCH_TANGENT;
            if (Math.abs(step.y) > maxVertical) {
                step = new Vec3(step.x, Math.copySign(maxVertical, step.y), step.z);
            }
        }

        simulatedPosition = simulatedPosition.add(step);
        pitchDegrees = stepHorizontal > 1.0e-4
                ? (float) Math.toDegrees(Math.atan2(step.y, stepHorizontal))
                : (float) Math.copySign(90, step.y);
        return false;
    }

    private static List<BlockPos> positionsOf(AirportLayout layout, Waypoint.Type type) {
        return layout.waypoints(type).stream().map(Waypoint::pos).toList();
    }

    private static BlockPos withY(BlockPos pos, int y) {
        return new BlockPos(pos.getX(), y, pos.getZ());
    }

    private static int nearestIndex(List<BlockPos> points, Vec3 from) {
        int best = 0;
        double bestDistSq = Double.MAX_VALUE;
        for (int i = 0; i < points.size(); i++) {
            double d = Vec3.atCenterOf(points.get(i)).distanceToSqr(from);
            if (d < bestDistSq) {
                bestDistSq = d;
                best = i;
            }
        }
        return best;
    }

    /** This plane's identity for runway clearances - generated once and
     *  persisted, so a clearance can be matched back to its holder. */
    private UUID planeId() {
        if (planeId == null) {
            planeId = UUID.randomUUID();
            setChanged();
        }
        return planeId;
    }

    /**
     * How far above this plane's normal altitude to fly to stay clear of
     * other traffic - 0 when there's nobody to avoid.
     *
     * Altitude separation rather than steering around each other, which is
     * how real ATC does it and for the same reason: if both aircraft turn,
     * they can turn into each other, and a dodge that depends on predicting
     * the other's dodge is unstable. Here only ONE plane ever moves - the one
     * with the higher id, compared directly - and it moves along an axis the
     * other isn't using. No negotiation, no oscillation, and it resolves the
     * same way no matter which plane runs its tick first.
     */
    private int separationOffset(ServerLevel serverLevel) {
        if (simulatedPosition == null || planeId == null) return 0;

        int stacked = 0;
        for (Map.Entry<UUID, TrafficReport> other : AirportRegistry.get(serverLevel).airborneTraffic().entrySet()) {
            if (other.getKey().equals(planeId)) continue;
            // Planes on the ground aren't a separation problem - they're
            // handled by the taxiway and runway clearances instead.
            if (!other.getValue().airborne()) continue;
            Vec3 pos = other.getValue().position();
            double dx = pos.x - simulatedPosition.x;
            double dz = pos.z - simulatedPosition.z;
            if (dx * dx + dz * dz > SEPARATION_RADIUS * SEPARATION_RADIUS) continue;
            if (Math.abs(pos.y - simulatedPosition.y) > SEPARATION_ALTITUDE) continue;
            // Only the higher id gives way, so the pair never both move.
            if (planeId.compareTo(other.getKey()) > 0) stacked++;
        }
        return stacked * SEPARATION_ALTITUDE;
    }

    /**
     * Where to reverse to when leaving a stand: the next node along the route
     * out, but only if that node isn't already the runway.
     *
     * Returns null when the gate connects straight to the runway - there's
     * nothing to back out of, so the plane just turns and goes.
     */
    /**
     * The hold line the aircraft is currently straddling, or null.
     *
     * Set when it is cleared to line up and held until the tail is across.
     * Not persisted: an aircraft reloaded mid-crossing is one whose lease has
     * lapsed anyway, and re-acquiring beats inheriting a half-crossing.
     */
    @org.jetbrains.annotations.Nullable
    private transient BlockPos crossingHoldLine;


    /**
     * How far the aircraft reaches from its centre, horizontally.
     *
     * Taken from the craft's own bounding box rather than assumed, because
     * the whole point of the hold line is that it is sized to the aircraft
     * using it - a fixed standoff that suits a light single leaves an
     * airliner's tail across the junction. The box is world-axis-aligned, so
     * it changes shape as the craft turns; the largest extent from the
     * centre is used, which errs toward holding further back. That is the
     * right way to be wrong about a runway crossing.
     */
    private double craftReach() {
        if (activeSubLevel == null || simulatedPosition == null) return DEFAULT_CRAFT_REACH;
        var box = activeSubLevel.boundingBox();
        double reach = Math.max(
                Math.max(box.maxX() - simulatedPosition.x, simulatedPosition.x - box.minX()),
                Math.max(box.maxZ() - simulatedPosition.z, simulatedPosition.z - box.minZ()));
        return reach <= 0 ? DEFAULT_CRAFT_REACH : reach;
    }

    /**
     * Give the taxiway back once the aircraft is genuinely off it.
     *
     * The lease used to be released the instant the runway was granted,
     * which is the moment the aircraft BEGINS to cross - it is lying across
     * the junction at its full length right then, and the next departure was
     * being told the taxiway was free while there was still an aeroplane
     * across it. Now it is held until the trailing edge is past the line.
     */
    private void releaseTaxiwayOnceClear(ServerLevel serverLevel, @org.jetbrains.annotations.Nullable AirportLayout origin) {
        if (crossingHoldLine == null || origin == null || simulatedPosition == null) return;
        double past = horizontalDistance(crossingHoldLine, BlockPos.containing(simulatedPosition));
        if (past < craftReach() + HOLD_LINE_CLEARED_MARGIN) return;

        releaseTaxiway(serverLevel, origin);
        crossingHoldLine = null;
        note("Runway vacated - taxiway clear behind.");
    }


    /**
     * Which way an aircraft is travelling as it passes a point on its route.
     *
     * Found by asking which SEGMENT the point lies nearest to, rather than
     * which node it equals. A hold point can sit anywhere along a taxiway
     * now, so it usually equals no node at all - and equality matching
     * silently returned the wrong end of the route rather than failing.
     */
    @org.jetbrains.annotations.Nullable
    private static Vec3 travelDirectionAt(List<BlockPos> route, BlockPos point) {
        Vec3 best = null;
        double bestDistance = Double.MAX_VALUE;
        for (int i = 0; i + 1 < route.size(); i++) {
            BlockPos from = route.get(i);
            BlockPos to = route.get(i + 1);
            double dx = to.getX() - from.getX();
            double dz = to.getZ() - from.getZ();
            double length = Math.sqrt(dx * dx + dz * dz);
            if (length < 1.0e-6) continue;

            double distance = horizontalDistance(closestPointOnSegment(from, to, point), point);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = new Vec3(dx / length, 0, dz / length);
            }
        }
        return best;
    }
    /**
     * A waiting spot short of the hold line, backed off along the route the
     * aircraft arrived on.
     *
     * Falls back to the line itself if there's no route to measure a
     * direction from - being on the line beats not knowing where to stop.
     */
    private BlockPos standoffBefore(AirportLayout origin, BlockPos holdShort) {
        // Backed off along the route, against the direction of travel where
        // the hold point sits.
        //
        // This used to find that direction by matching the hold point
        // against a route NODE, which worked only while hold points had to
        // be placed on nodes. They can now sit anywhere along a segment, so
        // the match never succeeded: the loop ran to the end of the route
        // and took the LAST node - the runway - as the thing to back off
        // toward. The standoff pointed the wrong way down the taxiway and
        // put the aircraft past the line instead of behind it.
        //
        // Asking which segment the point lies on works either way, and does
        // not care whether it happens to coincide with a node.
        List<BlockPos> route = groundTaxiPath(origin, false);
        Vec3 travel = travelDirectionAt(route, holdShort);
        if (travel == null) return holdShort;

        double dx = -travel.x;
        double dz = -travel.z;
        double length = 1.0;

        // Backed off by the aircraft's own reach as well as the fixed
        // clearance, so what waits behind the line is the whole aeroplane
        // rather than the point the autopilot steers. A fixed standoff sized
        // for a light aircraft leaves an airliner's nose over the junction.
        double standoff = HOLD_LINE_STANDOFF_BLOCKS + craftReach();
        return new BlockPos(
                (int) Math.round(holdShort.getX() + dx / length * standoff),
                holdShort.getY(),
                (int) Math.round(holdShort.getZ() + dz / length * standoff));
    }


    private BlockPos pushbackTarget(AirportLayout origin) {
        List<BlockPos> route = groundTaxiPath(origin, false);
        if (route.size() < 2) return null; // straight onto the runway

        // The SECOND node, not the first. The first is whatever node the
        // aircraft is already parked on, so reversing to it barely moves -
        // which is why pushback used to be a nudge and a pirouette. A real
        // pushback runs the length of the stand's spur, back to the junction
        // where it can turn and drive forward.
        BlockPos junction = route.get(1);

        // Unless that junction is the runway itself: a stand that opens
        // straight onto it has nothing to back along, so just turn and go.
        // Either runway's gate end counts - a stand opening straight onto
        // one has nothing to back along whichever strip it is.
        List<BlockPos> arrival = origin.arrivalRunway();
        List<BlockPos> departure = origin.departureRunway();
        if (!arrival.isEmpty() && junction.equals(arrival.get(0))) return null;
        if (!departure.isEmpty() && junction.equals(departure.get(0))) return null;
        return junction;
    }

    /** Names whatever is keeping this plane out of the airport, so "why is it
     *  circling" has an answer in game rather than needing a code read. */
    private String blockerDescription(ServerLevel serverLevel, AirportLayout destination) {
        AirportRegistry registry = AirportRegistry.get(serverLevel);
        UUID holder = registry.trafficHolder(destination.id(), AirportRegistry.ARRIVAL_RUNWAY);
        if (holder == null) return "waiting for the taxiway to clear";
        TrafficReport report = registry.airborneTraffic().get(holder);
        return report == null
                ? "runway held by an aircraft that isn't reporting"
                : "runway held by " + report.callsign() + " (" + prettyState(report.state()) + ")";
    }

    private static String prettyState(String state) {
        return state.replace('_', ' ').toLowerCase(java.util.Locale.ROOT);
    }

    /** "Airport / Gate" for the ATC readout - "via" the VOR being flown toward,
     *  on a routed leg - or the gate alone if the airport has since been
     *  deleted out from under us. */
    private String destinationLabel(AirportRegistry registry) {
        ScheduleEntry entry = destinationEntry();
        if (entry == null) return "-";
        String gate = entry.gateName();
        String label = registry.byId(entry.airportId())
                .map(layout -> layout.displayName() + " / " + gate)
                .orElse(gate);
        ScheduleEntry current = currentEntry();
        if (current != null && current.isVor()) {
            label += " via " + registry.vorById(current.vorId()).map(VorBeacon::name).orElse("a VOR");
        }
        return label;
    }

    /** Remove this aircraft from the persisted parked list, wherever we can
     *  reach a real level from. */
    /** Write down where this aircraft is, so the tower can find it again
     *  once its chunks are gone. */
    private void rememberSelf(ServerLevel serverLevel) {
        if (simulatedPosition == null) return;
        registry(serverLevel).remember(planeId(),
                serverLevel.dimension().location().toString(),
                BlockPos.containing(simulatedPosition),
                callsign(), destinationLabel(registry(serverLevel)),
                state.name(), serverLevel.getGameTime());
    }

    private void forgetParked() {
        if (planeId == null) return;
        ServerLevel serverLevel = level instanceof ServerLevel direct ? direct
                : (activeSubLevel != null && activeSubLevel.getLevel() instanceof ServerLevel parent ? parent : null);
        if (serverLevel != null) AirportRegistry.get(serverLevel).forget(planeId);
    }

    private static AirportRegistry registry(ServerLevel level) {
        return AirportRegistry.get(level);
    }

    /**
     * What to do when the airport this aircraft was heading for no longer
     * exists - someone broke its station block, possibly while the aircraft
     * was halfway there.
     *
     * Simply disengaging, which is what this used to do, is the worst
     * available answer: an aircraft in the cruise stops being controlled
     * wherever it happens to be, which for a physics-driven craft means it
     * drops out of the sky. Something has to be done with it instead.
     *
     * In order of preference: continue to the next stop that still exists;
     * failing that, divert to the nearest airport that does; and only if the
     * world contains no airports at all, give up - because at that point
     * there is genuinely nowhere to go.
     */
    private void handleLostDestination(ServerLevel serverLevel) {
        AirportRegistry registry = AirportRegistry.get(serverLevel);

        // Drop every stop whose airport is gone - keeping them would just
        // strand the aircraft again at the next leg.
        schedule.entries().removeIf(entry -> !entry.isVor() && registry.byId(entry.airportId()).isEmpty());

        if (schedule.hasAirportStop()) {
            scheduleIndex = 0;
            ScheduleEntry next = schedule.entries().get(schedule.destinationIndexFrom(0));
            message("Destination removed - continuing to " + next.gateName() + ".");
            replanFrom(serverLevel);
            return;
        }

        AirportLayout alternate = nearestAirport(registry);
        if (alternate == null) {
            // Nothing left anywhere. Say so plainly rather than silently
            // going limp - this is the one case with no good outcome.
            message("Destination removed and no other airport exists - autopilot off.");
            disengage();
            return;
        }

        String stop = firstStopAt(alternate);
        // Anything still in the schedule is a VOR from the old route, and a
        // diversion does not fly somebody else's routing on the way.
        schedule.entries().clear();
        schedule.entries().add(new ScheduleEntry(alternate.id(), stop,
                ScheduleEntry.WaitCondition.TIMER, 10));
        schedule.setLoop(false); // a diversion is a one-off, not a new route
        scheduleIndex = 0;
        message("Destination removed - diverting to " + alternate.displayName() + ".");
        replanFrom(serverLevel);
    }

    /** Re-enter the route from wherever the aircraft currently is, rather than
     *  from a gate it may be nowhere near. */
    private void replanFrom(ServerLevel serverLevel) {
        ServerPlayer player = controllingPlayerId == null ? null
                : serverLevel.getServer().getPlayerList().getPlayer(controllingPlayerId);
        engageCurrentLeg(serverLevel, BlockPos.containing(simulatedPosition), player);
    }

    @org.jetbrains.annotations.Nullable
    private AirportLayout nearestAirport(AirportRegistry registry) {
        AirportLayout best = null;
        double bestDistance = Double.MAX_VALUE;
        for (AirportLayout candidate : registry.all()) {
            BlockPos at = AirportSummary.of(candidate).position();
            double distance = horizontalDistance(at, BlockPos.containing(simulatedPosition));
            if (distance < bestDistance) {
                bestDistance = distance;
                best = candidate;
            }
        }
        return best;
    }

    /** A gate or pad to aim for at a diversion airport, whichever this craft
     *  can actually use. */
    private String firstStopAt(AirportLayout airport) {
        var stops = craftType().isVertical() ? airport.helipads() : airport.gates();
        return stops.isEmpty() ? "" : stops.keySet().iterator().next();
    }

    private CraftType craftType() {
        return schedule.craftType();
    }

    /** What a route scan found: whether the cruise band is clear, and if not,
     *  the lowest altitude that clears everything sampled. */
    private record RouteScan(boolean clear, int blockedAtY, BlockPos blockedNear, int clearAbove,
                             boolean partial) {}

    /** Identifies a route for the clear-route memory: where it starts, to the
     *  chunk, then every point it flies over, at what height. */
    private record RouteKey(String dimension, int altitude, int fromChunkX, int fromChunkZ,
                            List<BlockPos> rest) {}

    /**
     * Is the cruise altitude band clear the whole way there?
     *
     * This used to ask "how high is the ground" via the WORLD_SURFACE
     * heightmap and demand the plane fly above it. Two things were wrong with
     * that. Level#getHeight returns getMinBuildHeight() for a chunk that
     * isn't loaded rather than reading it off disk, so on any route through
     * terrain nobody had loaded - the normal case - every sample came back as
     * the world floor and the check passed trivially. And a heightmap only
     * knows the topmost block in a column, so on a world with floating
     * islands it reported an island's roof and refused routes that would fly
     * safely underneath.
     *
     * So: scan the band the aircraft will actually occupy, and load chunks
     * far enough to have real blocks in them. Anything outside the band is
     * not this check's business.
     */
    private RouteScan scanRoute(ServerLevel serverLevel, BlockPos from, BlockPos to, int altitude,
                                ScanBudget budget) {
        double distance = horizontalDistance(from, to);
        int samples = (int) Math.min(TERRAIN_SCAN_MAX_SAMPLES,
                Math.max(2, distance / TERRAIN_SCAN_SPACING));

        int bandBottom = Math.max(serverLevel.getMinBuildHeight(), altitude - TERRAIN_CLEARANCE_BLOCKS);
        int bandTop = Math.min(serverLevel.getMaxBuildHeight() - 1, altitude + TERRAIN_CLEARANCE_BLOCKS);

        boolean clear = true;
        int blockedAtY = 0;
        BlockPos blockedNear = null;
        int highestSolid = serverLevel.getMinBuildHeight();

        ChunkAccess chunk = null;
        long chunkKey = Long.MIN_VALUE;
        boolean partial = false;
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

        for (int i = 0; i <= samples; i++) {
            double t = (double) i / samples;
            int x = (int) Math.round(from.getX() + (to.getX() - from.getX()) * t);
            int z = (int) Math.round(from.getZ() + (to.getZ() - from.getZ()) * t);

            // Consecutive samples usually land in the same chunk - fetching it
            // once per chunk rather than once per sample is the difference
            // between a hitch and a stall on a long route.
            long key = ChunkPos.asLong(SectionPos.blockToSectionCoord(x), SectionPos.blockToSectionCoord(z));
            if (key != chunkKey) {
                chunkKey = key;
                // SURFACE, not FULL: enough to have the landmass in place,
                // without running features, structures and spawning for every
                // chunk along a route the player is merely flying over.
                //
                // Generating one is still tens of milliseconds, and a long
                // route crosses hundreds of chunks - enough to freeze the
                // server outright while someone stands at a gate. So there's
                // a budget: past it the scan reads chunks that happen to be
                // loaded and reports itself as partial rather than stalling
                // the tick to be thorough.
                //
                // Only a chunk that has to be fetched is charged to it. This
                // used to charge every chunk read while budget remained,
                // including ones already sitting in memory - free to read -
                // so a route that started over loaded ground spent its budget
                // there and then skipped the unloaded stretch it was for.
                int chunkX = SectionPos.blockToSectionCoord(x);
                int chunkZ = SectionPos.blockToSectionCoord(z);
                chunk = serverLevel.getChunk(chunkX, chunkZ, ChunkStatus.SURFACE, false);
                if (chunk == null && budget.mayGenerate()) {
                    chunk = serverLevel.getChunk(chunkX, chunkZ, ChunkStatus.SURFACE, true);
                    budget.spent();
                }
                if (chunk == null) partial = true;
            }
            if (chunk == null) continue;

            for (int y = bandBottom; y <= bandTop; y++) {
                cursor.set(x, y, z);
                if (chunk.getBlockState(cursor).isAir()) continue;
                if (clear) {
                    clear = false;
                    blockedAtY = y;
                    blockedNear = new BlockPos(x, y, z);
                }
                highestSolid = Math.max(highestSolid, y);
            }

            // Only worth finding a clear altitude to suggest once something
            // has actually blocked the way.
            if (!clear) {
                for (int y = bandTop; y < serverLevel.getMaxBuildHeight(); y++) {
                    cursor.set(x, y, z);
                    if (!chunk.getBlockState(cursor).isAir()) highestSolid = Math.max(highestSolid, y);
                }
            }
        }

        return new RouteScan(clear, blockedAtY, blockedNear,
                highestSolid + TERRAIN_CLEARANCE_BLOCKS + 1, partial);
    }

    /**
     * Refuse to set off into a mountain - or an island.
     *
     * Raising the altitude automatically would be friendlier right up until
     * it silently flew a schedule at some height the player never chose and
     * couldn't see; telling them the number to set is both honest and
     * actionable. Checked at engage, when there's still someone standing
     * there to read it.
     *
     * Note the asymmetry: the check permits any altitude whose band is clear,
     * including one that threads under a floating island, but the number it
     * suggests always clears everything on the route. Permissive about what
     * you fly, conservative about what it advises.
     */
    private boolean routeIsFlyable(ServerLevel serverLevel, BlockPos from, AirportLayout destination) {
        // Along the route as it will be flown, VORs included. Scanning the
        // straight line to the airport would refuse exactly the route a VOR is
        // most often placed to make: the one that goes round the mountain.
        List<BlockPos> route = new ArrayList<>();
        route.add(from);
        route.addAll(vorPositionsAhead(serverLevel));
        route.add(AirportSummary.of(destination).position());

        // Already passed recently - see AirportRegistry#rememberClearRoute.
        // Keyed on the chunk it starts from rather than the exact block, so
        // an aircraft that parks a block or two off where it did last lap is
        // still recognised as flying the same route.
        AirportRegistry registry = AirportRegistry.get(serverLevel);
        long now = serverLevel.getGameTime();
        RouteKey key = new RouteKey(serverLevel.dimension().location().toString(), cruiseAltitude(),
                SectionPos.blockToSectionCoord(from.getX()), SectionPos.blockToSectionCoord(from.getZ()),
                List.copyOf(route.subList(1, route.size())));
        if (registry.routeKnownClear(key, now)) return true;

        RouteScan scan = scanLegs(serverLevel, route, cruiseAltitude());
        if (scan.clear()) {
            registry.rememberClearRoute(key, now);
            // Let it go, but don't pretend the route was checked end to end -
            // silently approving an unverified route is how a plane ends up
            // inside a hill the scan never looked at.
            if (scan.partial()) {
                message("Route is clear as far as could be checked - part of it "
                        + "runs through unloaded terrain.");
            }
            return true;
        }

        String where = scan.blockedNear() == null ? "on this route"
                : "near " + scan.blockedNear().getX() + ", " + scan.blockedNear().getZ();
        refuse("Cruising at Y " + cruiseAltitude() + " runs into terrain at Y "
                + scan.blockedAtY() + " " + where
                + " - set cruise altitude to at least Y " + scan.clearAbove() + ".");
        return false;
    }

    /**
     * scanRoute along each leg of a route in turn, as one answer: clear only
     * if every leg is, blocked where the first blocked leg is, and naming an
     * altitude that clears all of them.
     */
    private RouteScan scanLegs(ServerLevel serverLevel, List<BlockPos> route, int altitude) {
        // One budget for the route, not one per leg - see ScanBudget.
        ScanBudget budget = new ScanBudget();
        boolean clear = true;
        boolean partial = false;
        int blockedAtY = 0;
        BlockPos blockedNear = null;
        int clearAbove = Integer.MIN_VALUE;
        for (int i = 1; i < route.size(); i++) {
            RouteScan leg = scanRoute(serverLevel, route.get(i - 1), route.get(i), altitude, budget);
            partial |= leg.partial();
            clearAbove = Math.max(clearAbove, leg.clearAbove());
            if (clear && !leg.clear()) {
                clear = false;
                blockedAtY = leg.blockedAtY();
                blockedNear = leg.blockedNear();
            }
        }
        return new RouteScan(clear, blockedAtY, blockedNear, clearAbove, partial);
    }

    /**
     * How much terrain one route check is allowed to generate, shared by
     * every leg of it.
     *
     * It used to be a local inside scanRoute, which meant the budget was per
     * LEG - so a route over three VORs allowed four times as much generation
     * as the number was ever meant to permit, all of it synchronous, all of
     * it on the main thread. Counting the route as a whole is what the figure
     * always claimed to be.
     */
    private static final class ScanBudget {
        private int generated;

        boolean mayGenerate() {
            return generated < TERRAIN_SCAN_MAX_GENERATED_CHUNKS;
        }

        void spent() {
            generated++;
        }
    }

    /**
     * Take the destination pad if it's free, remembering which one so it can
     * be given back on departure.
     *
     * Held right through the landing and the gate wait, not just the descent:
     * a parked helicopter is still occupying that pad, and the next one
     * arriving needs to know.
     */
    private boolean claimDestinationPad(ServerLevel serverLevel, AirportLayout destination) {
        String padName = destinationPadName(destination);
        if (padName == null) return true; // nothing named to contend over
        boolean granted = AirportRegistry.get(serverLevel)
                .tryClaimPad(destination.id(), padName, planeId(), serverLevel.getGameTime());
        if (granted) {
            occupiedPadAirport = destination.id();
            occupiedPadName = padName;
        }
        return granted;
    }

    /** Give back whichever pad this aircraft is sitting on - it's leaving. */
    private void releasePad() {
        if (occupiedPadName == null || occupiedPadAirport == null || planeId == null) return;
        ServerLevel serverLevel = level instanceof ServerLevel direct ? direct
                : (activeSubLevel != null && activeSubLevel.getLevel() instanceof ServerLevel parent ? parent : null);
        if (serverLevel != null) {
            AirportRegistry.get(serverLevel).releasePad(occupiedPadAirport, occupiedPadName, planeId);
        }
        occupiedPadAirport = null;
        occupiedPadName = null;
    }

    /** The pad name this leg targets, if the destination actually has it. */
    @org.jetbrains.annotations.Nullable
    private String destinationPadName(AirportLayout destination) {
        String name = destinationGateName();
        if (name != null && destination.helipads().containsKey(name)) return name;
        return destination.helipads().isEmpty() ? null
                : destination.helipads().keySet().iterator().next();
    }

    /** The pad this leg is heading for. Falls back to the airport's only pad
     *  if the schedule names one that has since been renamed or removed. */
    @org.jetbrains.annotations.Nullable
    /**
     * The destination has no pad to land on. Hold, don't pretend to arrive.
     *
     * This used to call arrive(), which is how a helicopter ended up taking
     * off and immediately landing back on the pad it left. arrive() parks the
     * aircraft: it sets WAITING, which stops issuing any motion at all, so
     * the craft simply fell out of the air onto whatever was beneath it -
     * usually its own departure pad, because the fake arrival happened the
     * moment it reached cruise altitude overhead. Worse, it counted the leg
     * as flown, so the schedule advanced past a stop the aircraft never
     * reached.
     *
     * Now it holds altitude and keeps saying so. There is no correct
     * automatic recovery - the layout is missing something only the player
     * can draw - so the useful behaviour is to stay safely airborne and be
     * loud about why.
     */
    private void holdForMissingPad(AirportLayout destination) {
        climbVertically(cruiseAltitude());
        if (every(MISSING_FACILITY_REPEAT_TICKS)) {
            message("No landing pad at " + destination.displayName()
                    + " - holding. Draw a pad there, or send this craft somewhere else.");
        }
    }

    /**
     * Can this craft actually land where it is being sent?
     *
     * Checked at engage alongside the terrain scan, for the same reason: the
     * player is standing there and can fix it. A rotorcraft needs a pad and a
     * plane needs a runway, and neither can be improvised on arrival.
     */
    private boolean destinationIsUsable(AirportLayout destination) {
        if (craftType().isVertical()) {
            if (!destination.helipads().isEmpty()) return true;
            refuse(destination.displayName() + " has no landing pad - "
                    + "draw one on its map before sending a " + craftType().name().toLowerCase(Locale.ROOT)
                    + " there.");
            return false;
        }
        if (positionsOf(destination, Waypoint.Type.RUNWAY).size() >= 2) return true;
        refuse(destination.displayName() + " has no runway drawn - "
                + "a plane cannot land there.");
        return false;
    }

    /**
     * Does the craft have power right now, burning fuel if that's the mode?
     *
     * Called once a second rather than every physics tick: a fuel check
     * sweeps containers, and the difference between running out of coal now
     * and running out a second from now is not worth a per-tick scan.
     */
    /**
     * The power mode this particular aircraft is held to.
     *
     * Every other mode is the same for the whole server, but EITHER is a
     * server saying "pay in one or the other" and leaving the choice to the
     * machine, so the configured value has to be resolved against this
     * craft's own setting before anything asks it what it needs. Going
     * through here rather than reading the config directly is what keeps a
     * craft that chose rotation from also being asked for coal.
     */
    private SkyportConfig.PowerRequirement powerMode() {
        return SkyportConfig.powerRequirement.resolved(schedule.prefersFuel());
    }

    private boolean hasPower(long now) {
        SkyportConfig.PowerRequirement requirement = powerMode();
        if (requirement == SkyportConfig.PowerRequirement.NONE) return true;
        if (level == null) return true;

        // Rotation first, and in BOTH the order is the point: an aircraft
        // whose powertrain has stopped must not go on burning fuel to find
        // out it has no power anyway. Checking the cheap half first also
        // means a stopped engine never touches the containers.
        if (requirement.needsRotation() && !PowerSource.hasRotation(level, getBlockPos())) return false;
        if (!requirement.needsFuel()) return true;

        // Burn down what's lit, then light another item when it runs out.
        // Fuel is only spent while actually flying a leg - an aircraft
        // sitting at a gate for ten minutes shouldn't empty its bunker.
        if (fuelReserve > 0) return true;

        if (fuelContainers == null) fuelContainers = PowerSource.findFuelContainers(level, getBlockPos());
        int burnTime = PowerSource.consumeFuel(level, fuelContainers);
        if (burnTime <= 0) {
            // The hold may have been refilled since the scan, or the scan may
            // predate a chest being added. Look once more before declaring
            // the aircraft dry.
            fuelContainers = PowerSource.findFuelContainers(level, getBlockPos());
            burnTime = PowerSource.consumeFuel(level, fuelContainers);
        }
        if (burnTime <= 0) return false;
        fuelReserve = burnTime;
        setChanged();
        return true;
    }

    /**
     * How fast fuel drains right now, relative to flying at the reference
     * speed.
     *
     * Rate rises with speed raised to a configured power, which is what makes
     * choosing a cruise speed a real decision. It has to rise FASTER than
     * linearly for there to be a decision at all: if the rate merely doubled
     * with speed, a trip would cost the same fuel however fast it was flown,
     * and nobody would ever fly slowly. At the default exponent of 2 the fuel
     * per block travelled scales with speed, so doubling cruise speed doubles
     * the cost of the journey. Drag genuinely rises with the square of speed,
     * so this is close to the honest answer as well as the interesting one.
     *
     * Measured from the craft's real velocity where there is one, so a
     * headwind or a climb costs what it actually costs, falling back to the
     * commanded speed for the phantom simulation.
     */
    private double fuelBurnRate() {
        double speed;
        if (activeBody != null) {
            Vector3dc v = activeBody.getLinearVelocity();
            speed = Math.sqrt(v.x() * v.x() + v.y() * v.y() + v.z() * v.z());
        } else {
            speed = currentTopSpeed();
        }

        // The curve itself lives in FuelBurn, where it can be tested: the
        // property that makes it worth having - faster costs more for the
        // same journey, not just more per second - is easy to break by
        // accident and invisible when broken.
        return FuelBurn.rateForSpeed(speed);
    }

    /**
     * What to tell the player when there's no power, in this mode's terms.
     *
     * In BOTH, name the half that is actually missing rather than both at
     * once: "it needs rotation and fuel" is true and useless, and the
     * aircraft already knows which one stopped it. Rotation is asked about
     * first because that is the order hasPower refuses them in.
     */
    private String powerMissingReason() {
        SkyportConfig.PowerRequirement requirement = powerMode();
        if (requirement.needsRotation()
                && (level == null || !PowerSource.hasRotation(level, getBlockPos()))) {
            return "No rotational force at the autopilot - it needs at least "
                    + SkyportConfig.rotationMinimumRpm + " RPM from a shaft or cogwheel against it.";
        }
        return "No fuel aboard - put something burnable in a container on the aircraft.";
    }

    private BlockPos destinationPad(AirportLayout destination) {
        String name = destinationGateName();
        BlockPos pad = name == null ? null : destination.helipads().get(name);
        if (pad != null) return pad;
        return destination.helipads().isEmpty() ? null : destination.helipads().values().iterator().next();
    }

    /**
     * Rise straight up, no forward component.
     *
     * The pitch cap that keeps a plane from climbing like a rocket is
     * deliberately not applied - that rule exists because wings need airflow,
     * and a rotor or a gasbag doesn't care. This is the one place a craft is
     * allowed to gain height without covering ground.
     */
    private void climbVertically(int targetY) {
        double remaining = targetY - simulatedPosition.y;
        double speed = Math.min(CRAFT_VERTICAL_SPEED, Math.max(1.0, Math.abs(remaining)));
        flyHeading(new Vec3(0, Math.signum(remaining), 0), speed);
    }

    /**
     * Where on the hold line an aircraft stops, if one is drawn.
     *
     * The line is two points painted across the taxiway, the way a real one
     * is - it is a boundary, not a parking spot. Aircraft aim at its middle,
     * which is the part of it the taxiway actually crosses.
     *
     * A single point still works: that is what every airport drawn before the
     * line existed has, and it is exactly the position they were using.
     */
    @org.jetbrains.annotations.Nullable
    private static BlockPos holdShortPoint(AirportLayout layout, List<BlockPos> runway) {
        List<BlockPos> points = positionsOf(layout, Waypoint.Type.HOLD_SHORT);
        if (points.isEmpty()) return null;

        // Which line guards this runway? The nearest one to the end aircraft
        // enter and leave by. An airport can draw as many as it likes - one
        // per runway is the case that matters, and a field with two runways
        // wants two - so picking by proximity means each line ends up
        // protecting the strip it was drawn beside, without anyone having to
        // say so.
        BlockPos reference = runway.isEmpty() ? null : runway.get(0);
        BlockPos best = null;
        double bestDistance = Double.MAX_VALUE;
        // Every point is its own hold point. They were read in pairs and
        // averaged, which only made sense while a hold line was two ends of a
        // line painted across the taxiway - and once they could be placed
        // anywhere along a segment, pairing joined up points on unrelated
        // taxiways and put the hold point midway between them, out in the
        // grass. A hold point is a place on a route; the route says which way
        // it runs.
        for (BlockPos point : points) {
            if (reference == null) return point;
            double distance = horizontalDistance(point, reference);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = point;
            }
        }
        return best;
    }

    /**
     * The two-tone cabin chime, on arriving at a gate.
     *
     * Built from vanilla note-block bells rather than a bundled sound file:
     * two notes a fourth apart, the high one first, which is what a seatbelt
     * sign sounds like. A real recording would be better and this mod ships
     * no audio assets at all, so borrowing an instrument that is already in
     * everyone's resource pack is the version that actually exists.
     *
     * The second note is scheduled rather than played immediately, because a
     * chord is not a chime. Nothing here needs a radius check - playSound
     * already only reaches players near the aircraft, which for once is
     * exactly the rule we want.
     */
    private void playArrivalChime() {
        ServerLevel world = worldLevel();
        if (world == null || simulatedPosition == null) return;
        world.playSound(null, simulatedPosition.x, simulatedPosition.y, simulatedPosition.z,
                SoundEvents.NOTE_BLOCK_BELL.value(), SoundSource.BLOCKS,
                CHIME_VOLUME, CHIME_HIGH_PITCH);
        chimeSecondNoteAt = world.getGameTime() + CHIME_GAP_TICKS;
    }

    /** Plays the answering note once its moment arrives. */
    private void tickArrivalChime(ServerLevel serverLevel) {
        if (chimeSecondNoteAt <= 0 || serverLevel.getGameTime() < chimeSecondNoteAt) return;
        playSecondChimeNote(serverLevel);
    }

    /**
     * Play the answering note now, due or not.
     *
     * Going idle stops this block entity ticking, so a chime still waiting on
     * its second note would never get one - and the last stop of a schedule
     * is exactly when that happens.
     */
    private void flushArrivalChime() {
        ServerLevel world = worldLevel();
        if (chimeSecondNoteAt > 0 && world != null) playSecondChimeNote(world);
    }

    private void playSecondChimeNote(ServerLevel world) {
        chimeSecondNoteAt = 0;
        if (simulatedPosition == null) return;
        world.playSound(null, simulatedPosition.x, simulatedPosition.y, simulatedPosition.z,
                SoundEvents.NOTE_BLOCK_BELL.value(), SoundSource.BLOCKS,
                CHIME_VOLUME, CHIME_LOW_PITCH);
    }

    private static BlockPos midpoint(BlockPos a, BlockPos b) {
        return new BlockPos((a.getX() + b.getX()) / 2, a.getY(), (a.getZ() + b.getZ()) / 2);
    }

    /**
     * Short identifier for this plane, so chat is readable once more than one
     * aircraft is flying - "[Skyport] Holding short" is ambiguous the moment
     * there are two of them.
     */
    public String callsign() {
        // A name the player typed beats a generated one: "Cargo 1" is what
        // they'll look for on the tower's traffic strip, not SKY-4F2A.
        String named = schedule.craftName();
        if (named != null && !named.isBlank()) return named;
        return "SKY-" + planeId().toString().substring(0, 4).toUpperCase(java.util.Locale.ROOT);
    }

    /** Ask for the run of an airport - covers the runway and everything
     *  committed to it, bounded by the hold-short point where one is drawn. */
    private boolean claimTraffic(ServerLevel level, AirportLayout departure) {
        return AirportRegistry.get(level).tryClaimTraffic(departure.id(),
                departureRunwayIndex(departure), planeId(), level.getGameTime());
    }

    /** Which runway a departure uses here: its own if the field has one,
     *  otherwise the same strip arrivals use. */
    private static int departureRunwayIndex(AirportLayout airport) {
        return airport.hasDepartureRunway()
                ? AirportRegistry.DEPARTURE_RUNWAY
                : AirportRegistry.ARRIVAL_RUNWAY;
    }

    private boolean claimTaxiway(ServerLevel level, AirportLayout airport) {
        return AirportRegistry.get(level).tryClaimTaxiway(airport.id(), planeId(), level.getGameTime());
    }

    private void releaseTaxiway(ServerLevel level, AirportLayout airport) {
        if (planeId != null) AirportRegistry.get(level).releaseTaxiway(airport.id(), planeId);
    }

    /** Arrivals take runway and taxiway together - see tryClaimArrival for
     *  why splitting them deadlocks against departures. */
    private boolean claimArrival(ServerLevel level, AirportLayout destination) {
        return AirportRegistry.get(level).tryClaimArrival(destination.id(), planeId(), level.getGameTime());
    }

    /** Take the clearance if it's going, then start down regardless - used
     *  where there's no holding pattern to wait in. */
    private void beginApproach(ServerLevel level, AirportLayout destination) {
        claimTraffic(level, destination);
        setState(FlightState.APPROACH);
    }

    /** Hand back every force-loaded chunk. Called on disengage and when the
     *  block is removed - a plane that vanished while holding tickets would
     *  pin that patch of world open for the rest of the session. */
    private void releaseChunks() {
        // Forget where the bubble was, so the next holdBubble re-issues it
        // rather than deciding nothing has changed.
        followCentre = null;
        followRadius = -1;
        if (heldChunks.isEmpty() || planeId == null) return;
        ServerLevel serverLevel = level instanceof ServerLevel direct ? direct
                : (activeSubLevel != null && activeSubLevel.getLevel() instanceof ServerLevel parent ? parent : null);
        if (serverLevel == null) {
            heldChunks.clear();
            return;
        }
        FlightChunkLoader.releaseAll(serverLevel, planeId, heldChunks);
    }

    /**
     * Called when this block entity stops existing - which includes the chunk
     * simply unloading, not only the block being broken.
     *
     * That distinction is the whole point of this comment. Releasing chunks
     * and clearances here is right either way: an aircraft that has stopped
     * ticking should not keep holding tickets or lock an airport. But taking
     * it off the tower's roster here was wrong, and quietly defeated every
     * attempt to make sleeping aircraft visible - the aircraft wrote down
     * where it was, released its chunks, and the resulting unload deleted the
     * record a tick later. Nothing showed on the map, and the entry was gone
     * before anyone could ask to wake it.
     *
     * Roster removal belongs to genuine removal, so it lives in
     * {@link #unregister} instead, called from the block's onRemove.
     */
    @Override
    public void setRemoved() {
        if (planeId != null) LOADED.remove(planeId, this);
        super.setRemoved();
        releaseChunks();
        // Hand back any clearance too. Breaking an autopilot mid-flight used
        // to leave its airport locked with no plane left to release it, so
        // everyone else circled a field that was actually empty. The lease
        // timeout would recover it eventually; this makes it immediate.
        releaseApproach();
    }

    /**
     * The autopilot block itself is gone for good - take its aircraft off the
     * tower's roster.
     *
     * Deliberately called from the block's onRemove rather than from
     * setRemoved, which also fires on a chunk unload. Same reasoning as
     * AirportStationBlockEntity#unregister, and the same trap.
     */
    public void unregister() {
        forgetParked();
    }

    /** Give the departure airport's runway back once safely airborne. */
    /**
     * Hand back everything the departure airport lent us, now we are airborne.
     *
     * Both clearances, not just the runway. A departure takes the taxiway on
     * pushback and only gives it back at the hold line - and that release
     * lives inside the hold-line branch, so an airport with no hold line
     * drawn never ran it. This method then nulled originAirportId, putting
     * the lease permanently out of reach of every other release path, while
     * the aircraft went on heartbeating happily from the far side of the map
     * so the lease never timed out either.
     *
     * The symptom was an arrival holding forever over an airport with nothing
     * on it: arrivals claim runway and taxiway together, and the taxiway was
     * still held by an aeroplane that had left minutes ago.
     */
    /** Hand back both runway keys rather than working out which one is held.
     *  Releasing a clearance you do not hold is a no-op, and guessing wrong
     *  here leaves an airport locked with no aircraft left to clear it. */
    private void releaseBothRunways(AirportRegistry registry, UUID airportId) {
        registry.releaseTraffic(airportId, AirportRegistry.ARRIVAL_RUNWAY, planeId);
        registry.releaseTraffic(airportId, AirportRegistry.DEPARTURE_RUNWAY, planeId);
    }

    private void releaseOriginRunway(ServerLevel serverLevel) {
        if (originAirportId == null || planeId == null) return;
        AirportRegistry registry = AirportRegistry.get(serverLevel);
        releaseBothRunways(registry, originAirportId);
        registry.releaseTaxiway(originAirportId, planeId);
        originAirportId = null;
    }

    /** Release every runway this plane might be holding - both the one it was
     *  landing at and the one it was departing from. Disengaging mid-taxi
     *  while holding the departure runway would otherwise block that airport
     *  with no plane left to clear it. */
    private void releaseApproach() {
        if (planeId == null) return;
        ServerLevel serverLevel = level instanceof ServerLevel direct ? direct
                : (activeSubLevel != null && activeSubLevel.getLevel() instanceof ServerLevel parent ? parent : null);
        if (serverLevel == null) return;

        AirportRegistry registry = AirportRegistry.get(serverLevel);
        UUID destinationId = destinationAirportId();
        if (destinationId != null) {
            releaseBothRunways(registry, destinationId);
            registry.releaseTaxiway(destinationId, planeId);
        }
        if (originAirportId != null) {
            releaseBothRunways(registry, originAirportId);
            registry.releaseTaxiway(originAirportId, planeId);
        }
        // Stop advertising as traffic too, or everyone else keeps dodging a
        // plane that is no longer flying anywhere.
        registry.clearAirborne(planeId);
    }

    /** Cruise altitude including any separation offset - so a plane giving
     *  way climbs above the traffic rather than through it. */
    /**
     * Taxi speed at whichever airport this aircraft is actually on.
     *
     * Departing, that is the origin; arriving, the destination. It matters
     * which: an aircraft that taxis briskly at its home field should still
     * creep at the cramped one it is visiting, and reading the speed off the
     * wrong end of the route would get that exactly backwards.
     *
     * Falls back to the old constant when there is no airport to ask - an
     * aircraft engaged somewhere off-airport still has to be able to move.
     */
    private double groundSpeed() {
        AirportLayout here = null;
        if (level instanceof ServerLevel serverLevel) {
            AirportRegistry registry = AirportRegistry.get(serverLevel);
            UUID id = state == FlightState.TAXI_IN ? destinationAirportId() : originAirportId;
            if (id == null) id = originAirportId != null ? originAirportId : destinationAirportId();
            if (id != null) here = registry.byId(id).orElse(null);
        }
        return here == null ? CRAFT_TAXI_SPEED : here.taxiSpeed();
    }

    private int cruiseAltitude() {
        return schedule.cruiseAltitude() + currentSeparationOffset;
    }

    /** The destination's holding altitude, likewise offset - two planes in
     *  the same pattern need to be at different heights, not the same one. */
    private int holdingAltitude(AirportLayout destination) {
        return destination.holdingPatternHeight() + currentSeparationOffset;
    }

    /**
     * How close to pattern altitude counts as being at it.
     *
     * Loose on purpose. This gates turning final, and a tight band would
     * have an aircraft circling repeatedly while a rigid-body simulation
     * hunts the last two blocks of height - which reads as a plane that
     * cannot make up its mind rather than one flying a circuit.
     */
    private static final int HOLDING_ALTITUDE_TOLERANCE = 10;

    /** Is this aircraft down at the circuit height yet? Absolute Y, so it
     *  works the same whether the field is on a mountain or in a superflat
     *  world sitting below zero. */
    private boolean atHoldingAltitude(AirportLayout destination) {
        if (simulatedPosition == null) return true;
        return Math.abs(simulatedPosition.y - holdingAltitude(destination)) <= HOLDING_ALTITUDE_TOLERANCE;
    }


    /** The craft's actual speed over the ground, as opposed to the speed it
     *  is being asked for. Zero before the body exists, which reads as "not
     *  yet fast enough" and is the safe answer everywhere it is used. */
    private double horizontalSpeed() {
        if (activeBody == null) return 0;
        Vector3dc v = activeBody.getLinearVelocity();
        return Math.sqrt(v.x() * v.x() + v.z() * v.z());
    }
    private double cruiseSpeed() {
        return schedule.cruiseSpeed();
    }

    /**
     * The takeoff roll: accelerate down the runway centreline, hitting
     * rotation speed by the halfway point, and rotate at the far end.
     *
     * Speed is ramped by how far along the runway the plane is rather than
     * by a timer, so it works the same on a short strip or a long one.
     */
    private void runTakeoffRoll(List<BlockPos> runway) {
        BlockPos start = runway.get(0);
        BlockPos end = runway.get(1);

        double dxAlign = end.getX() - start.getX();
        double dzAlign = end.getZ() - start.getZ();
        double alignLen = Math.sqrt(dxAlign * dxAlign + dzAlign * dzAlign);
        Vec3 centreline = alignLen < 1.0e-6
                ? new Vec3(1, 0, 0)
                : new Vec3(dxAlign / alignLen, 0, dzAlign / alignLen);

        // Line up on the centreline before rolling. Starting the roll while
        // still turning is what produced departures that tracked sideways -
        // the craft was committed to a heading it hadn't finished taking.
        if (takeoffHoldTicks < TAKEOFF_MAX_HOLD_TICKS
                && (takeoffHoldTicks < TAKEOFF_MIN_HOLD_TICKS
                    || alignmentFactor(centreline) < TAKEOFF_ALIGNMENT_THRESHOLD)) {
            if (firstPassThisTick) takeoffHoldTicks++; // ticks, not substeps
            flyHeading(centreline, 0); // hold still, but keep turning onto the heading
            return;
        }

        if (takeoffStart == null) takeoffStart = simulatedPosition;

        double runwayLength = horizontalDistance(start, end);
        double rolled = Math.sqrt(
                Math.pow(simulatedPosition.x - takeoffStart.x, 2)
                        + Math.pow(simulatedPosition.z - takeoffStart.z, 2));

        // Accelerate toward cruise, not merely to the minimum flying speed.
        // Rotating at 14 and then flying the climb at 24 meant the aircraft
        // left the ground slower than it was about to fly and made up the
        // difference in the air, which is backwards: the runway is where a
        // departure gains its speed, and the length of it is the whole
        // reason a plane needs one.
        double rollTarget = Math.max(CRAFT_TAKEOFF_SPEED, cruiseSpeed());
        double ramp = runwayLength <= 1 ? 1 : Math.min(1.0, rolled / (runwayLength * TAKEOFF_ROLL_FRACTION));
        double speed = CRAFT_TAXI_SPEED + (rollTarget - CRAFT_TAXI_SPEED) * ramp;

        flyHeading(centreline, speed);

        // Rotate on actual speed rather than on distance alone - the point of
        // a longer roll is to leave the ground genuinely flying, and distance
        // only stands in for that while the craft accelerates as expected. A
        // heavy contraption that does not will otherwise rotate on schedule
        // and mush into the ground beyond the threshold.
        //
        // The distance cap is the safety net: whatever the aircraft has
        // managed by the last of the runway, it goes now. Running off the end
        // still trying to reach a speed it cannot make is worse than a
        // sluggish climb, and without this an underpowered craft would never
        // rotate at all.
        boolean fastEnough = ramp >= 1.0 && horizontalSpeed() >= CRAFT_TAKEOFF_SPEED;
        boolean outOfRunway = runwayLength > 1 && rolled >= runwayLength * TAKEOFF_ROTATE_LATEST;
        if (fastEnough || outOfRunway) {
            takeoffStart = null;
            takeoffHoldTicks = 0;
            // Climb out along the runway heading. Locking it here rather than
            // letting CLIMB work it out is the point: CLIMB used to take its
            // heading from the bearing to the destination, so the plane
            // rotated and immediately struck off across the airfield - often
            // perpendicular to the strip it had just used. Departures fly the
            // runway heading out, then turn once they're up.
            climbHeadingLocked = centreline;
            setState(FlightState.CLIMB);
        }
    }

    /** Which way to climb out: toward the destination's holding pattern if
     *  there is one, otherwise straight ahead on the current heading. */
    private Vec3 climbHeading(AirportLayout destination) {
        List<BlockPos> loop = positionsOf(destination, Waypoint.Type.HOLDING_PATTERN);
        if (!loop.isEmpty()) {
            BlockPos entry = loop.get(nearestIndex(loop, simulatedPosition));
            double dx = entry.getX() - simulatedPosition.x;
            double dz = entry.getZ() - simulatedPosition.z;
            double len = Math.sqrt(dx * dx + dz * dz);
            if (len > 1.0) return new Vec3(dx / len, 0, dz / len);
        }
        if (activeBody != null) {
            Vector3dc v = activeBody.getLinearVelocity();
            double len = Math.sqrt(v.x() * v.x() + v.z() * v.z());
            if (len > 0.1) return new Vec3(v.x() / len, 0, v.z() / len);
        }
        return new Vec3(1, 0, 0);
    }

    /**
     * The climb-out heading for this leg - out toward its first VOR, when it
     * has one. Aiming at the destination's pattern instead points a routed
     * departure away from the point it is about to turn round and fly to.
     */
    private Vec3 climbHeading(ServerLevel serverLevel, AirportLayout destination) {
        ScheduleEntry entry = currentEntry();
        VorBeacon vor = entry != null && entry.isVor() ? findVor(serverLevel, entry.vorId()) : null;
        if (vor != null) {
            double dx = vor.pos().getX() - simulatedPosition.x;
            double dz = vor.pos().getZ() - simulatedPosition.z;
            double len = Math.sqrt(dx * dx + dz * dz);
            if (len > 1.0) return new Vec3(dx / len, 0, dz / len);
        }
        return climbHeading(destination);
    }

    /**
     * Fly a heading at a speed, rather than toward a point. Used where the
     * plane should keep going in a direction - the takeoff roll and the climb
     * out - instead of converging on a spot and stopping.
     */
    private void flyHeading(Vec3 direction, double speed) {
        if (activeBody == null) {
            // Simulation fallback: same motion, no physics body to push.
            simulatedPosition = simulatedPosition.add(direction.scale(speed / 20.0));
            pitchDegrees = (float) Math.toDegrees(Math.asin(Math.max(-1, Math.min(1, direction.y))));
            return;
        }
        Vec3 desired = direction.scale(speed);
        Vector3dc v = activeBody.getLinearVelocity();
        Vec3 correction = desired.subtract(new Vec3(v.x(), v.y(), v.z())).scale(CRAFT_STEER_GAIN);

        // The second copy of the same three lines, and it needs the same
        // treatment. Airborne, driving vertical velocity toward the desired
        // value is how an aircraft holds an altitude and must stay. On the
        // ground it lifts the craft off its wheels - and this method is what
        // holds a departure still while it lines up on the runway, called
        // with a speed of zero, which makes the desired vertical velocity
        // zero too.
        if (isGroundState()) correction = correction.multiply(1, 0, 1);

        activeBody.addLinearAndAngularVelocity(
                new Vector3d(correction.x, correction.y, correction.z),
                angularCorrectionTowards(direction));
        pitchDegrees = (float) Math.toDegrees(Math.asin(Math.max(-1, Math.min(1, direction.y))));
    }


    /** One lap of the holding pattern starting at holdingEntryIndex, in the
     *  layout's configured direction, ending back where it started. */
    private List<BlockPos> holdingLap(AirportLayout destination) {
        List<BlockPos> loop = positionsOf(destination, Waypoint.Type.HOLDING_PATTERN);
        int n = loop.size();
        if (n == 0) return List.of();
        int start = holdingEntryIndex >= 0 && holdingEntryIndex < n ? holdingEntryIndex : 0;
        int step = destination.holdingPatternClockwise() ? 1 : -1;
        List<BlockPos> lap = new ArrayList<>(n + 1);
        for (int i = 0; i <= n; i++) {
            int at = Math.floorMod(start + i * step, n);
            lap.add(withY(loop.get(at), holdingAltitude(destination)));
        }
        return lap;
    }

    /**
     * The actual route across the ground network, from where the plane is to
     * the runway (departing) or to its gate (arriving).
     *
     * This used to just walk every taxiway point in the order they were
     * drawn, which zigzagged between unrelated segments - a plane would head
     * for a point behind it, oscillate around a target it kept overshooting,
     * and sit there looking stopped. Now the taxiway segments are treated as
     * what they are, a graph, and this finds the shortest path through it.
     */
    private List<BlockPos> groundTaxiPath(AirportLayout layout, boolean arriving) {
        // Taxi to whichever runway this leg actually uses: out to the
        // departure runway, in from the one arrivals land on.
        List<BlockPos> runway = arriving ? layout.arrivalRunway() : layout.departureRunway();
        if (runway.isEmpty()) return List.of();
        BlockPos gateEnd = runway.get(0);

        BlockPos from;
        BlockPos to;
        if (arriving) {
            from = gateEnd;
            BlockPos gate = layout.gates().get(destinationGateName());
            if (gate == null) {
                // The stand this flight was booked onto is gone - renamed,
                // or deleted out of the layout. An empty route here used to
                // mean the waypoint follower had nothing to do and reported
                // the flight arrived, so the aircraft "parked" wherever it
                // happened to be standing, silently and usually across a
                // taxiway. Send it to the first gate that does exist and say
                // what happened; a stand it was not booked onto beats a
                // taxiway it is blocking.
                String replacement = layout.gates().keySet().stream().findFirst().orElse(null);
                if (replacement == null) {
                    if (every(MISSING_FACILITY_REPEAT_TICKS)) {
                        message(layout.displayName() + " has no gates - nowhere to park.");
                    }
                    return List.of();
                }
                message("Gate " + destinationGateName() + " no longer exists at "
                        + layout.displayName() + " - parking at " + replacement + " instead.");
                retargetGate(replacement);
                gate = layout.gates().get(replacement);
            }
            to = gate;
        } else {
            from = joinPoint != null ? joinPoint : BlockPos.containing(simulatedPosition);
            to = gateEnd;
        }

        List<BlockPos> route = shortestGroundRoute(layout, from, to);
        if (!route.isEmpty()) return route;

        // No connected route - head straight there rather than refusing to
        // move at all, but say so. This used to be a quiet fallback because
        // the only way to reach it was a layout drawn before the editor
        // enforced connectivity, which nobody would hit by accident. One-way
        // taxiways make it something a player can create on purpose, and an
        // aircraft that answers by driving across the grass in a straight
        // line needs to explain itself rather than just look broken.
        message("No taxi route to " + (arriving ? "the gate" : "the runway")
                + " - the one-way directions may not allow it. Going direct.");
        return List.of(to);
    }

    /**
     * Route across the ground network.
     *
     * The graph and the search live in {@link GroundNetwork} because the map
     * editor needs the same answers - once taxiway segments can be one-way,
     * "can an aircraft still get to that gate" is a question the editor has
     * to be able to ask before the player closes the screen.
     */
    private static List<BlockPos> shortestGroundRoute(AirportLayout layout, BlockPos from, BlockPos to) {
        return GroundNetwork.route(layout, from, to);
    }


    /**
     * The height to actually land at: the surface that is built, not the
     * height the runway was drawn at.
     *
     * A runway waypoint carries whatever Y the map editor recorded when it
     * was placed, and that need not match the strip the player then built -
     * a couple of blocks out is easy and invisible on a top-down map. The
     * approach flew to the drawn height perfectly correctly, which for a
     * runway drawn high means levelling off in mid-air, "landing" there, and
     * dropping the moment ground steering stopped holding the altitude. It
     * looked like a physics fault and was a data one, which is why it
     * happened at one runway and not the others.
     *
     * Falls back to the drawn height when the surface cannot be read.
     * Level#getHeight answers with the minimum build height for a chunk that
     * is not loaded, and taking that literally would fly the approach into
     * the void - the same trap the terrain avoidance hit.
     */
    private int touchdownHeight(ServerLevel level, BlockPos threshold) {
        int surface = level.getHeight(Heightmap.Types.WORLD_SURFACE, threshold.getX(), threshold.getZ());
        int ground = surface > level.getMinBuildHeight() ? surface : threshold.getY();

        // Plus the craft's own half-height, because what is being steered is
        // the centre of mass and what has to end up on the runway is the
        // wheels. Aiming the centre AT ground level buries the bottom half of
        // the aircraft in the strip; the physics engine then resolves that by
        // shoving it upward, and it settles again the moment steering stops -
        // which is an aeroplane that lands, rises a couple of blocks, and
        // drops back down.
        return ground + (int) Math.round(centreAboveUnderside());
    }

    /**
     * How far the craft's centre sits above its own underside.
     *
     * Sanity-bounded: a nonsense answer here would aim a landing well above
     * or below the runway, and falling back to zero merely reproduces the
     * old behaviour rather than inventing a new failure.
     */
    private double centreAboveUnderside() {
        if (activeSubLevel == null || simulatedPosition == null) return 0;
        var box = activeSubLevel.boundingBox();
        double lift = simulatedPosition.y - box.minY();
        boolean usable = lift > 0 && lift < CRAFT_CENTRE_SANITY_BLOCKS;

        // Logged because this number has now been wrong twice and guessing at
        // it a third time is not a plan. It rests on boundingBox() being the
        // craft's own extent - if it is the sub-level's plot instead, minY
        // sits well below the aircraft, the figure is rejected as nonsense,
        // and the fallback quietly aims the landing at ground level again,
        // which is the fault it was added to fix. One line says which.
        if (SkyportConfig.telemetry && every(20)) {
            Skyport.LOGGER.info("[land] {} centreY={} boxY={}..{} lift={} used={}",
                    callsign(),
                    String.format("%.2f", simulatedPosition.y),
                    String.format("%.2f", box.minY()), String.format("%.2f", box.maxY()),
                    String.format("%.2f", lift), usable);
        }
        return usable ? lift : 0;
    }
    /**
     * The descent: join the final leg at pattern altitude, then fly down it
     * so the plane is at runway height by the time it reaches the threshold -
     * a glide slope, rather than arriving high and dropping.
     *
     * The leg's own two points are drawn flat on the map, so the altitudes
     * are supplied here: start at the holding pattern's height, finish at the
     * runway's. After touchdown it rolls out to the runway's gate end.
     */
    private List<BlockPos> approachPath(ServerLevel level, AirportLayout destination) {
        List<BlockPos> leg = positionsOf(destination, Waypoint.Type.FINAL_LEG);
        // Always the arrival runway - the final leg is drawn to it, and a
        // departure runway has no approach path of its own by design.
        List<BlockPos> runway = destination.arrivalRunway();
        List<BlockPos> path = new ArrayList<>();

        if (leg.size() == 2) {
            int runwayY = touchdownHeight(level, runway.isEmpty() ? leg.get(1) : runway.get(1));
            int topY = destination.holdingPatternHeight();
            BlockPos from = leg.get(0);
            BlockPos to = leg.get(1);

            // Stepped rather than a single long segment, and that is the
            // difference between a glide and a plummet. Given two points the
            // autopilot steers at the far one and lets the height look after
            // itself, so an aircraft with eighty blocks to lose arrives over
            // the threshold still high and dumps the remainder vertically -
            // the "descending like a helicopter" landing. Intermediate points
            // give it a slope to actually track, so the height comes off
            // evenly along the leg instead of all at the end.
            for (int step = 0; step <= GLIDE_SLOPE_STEPS; step++) {
                double t = (double) step / GLIDE_SLOPE_STEPS;
                path.add(new BlockPos(
                        (int) Math.round(from.getX() + (to.getX() - from.getX()) * t),
                        (int) Math.round(topY + (runwayY - topY) * t),
                        (int) Math.round(from.getZ() + (to.getZ() - from.getZ()) * t)));
            }
        } else {
            path.addAll(leg);
        }
        // The roll-out, at the same corrected height as the touchdown.
        //
        // This used to be the runway node as drawn, which undid the whole
        // point of correcting the touchdown height: the aircraft descended
        // onto the real surface, then set off down the strip toward a
        // waypoint two blocks above it. APPROACH is an airborne state, so the
        // vertical correction is live and it duly climbed - and dropped again
        // the moment TAXI_IN handed height back to gravity. An aeroplane that
        // lands, lifts, and thumps down.
        if (runway.size() == 2) {
            path.add(withY(runway.get(0), touchdownHeight(level, runway.get(0))));
        }
        return path;
    }

    @org.jetbrains.annotations.Nullable
    private AirportLayout originLayout(ServerLevel level) {
        return originAirportId == null ? null : AirportRegistry.get(level).byId(originAirportId).orElse(null);
    }

    /** Finds the first registered airport whose runway, taxiway, a gate, or a
     *  gate's short segment to the runway's gate end passes within
     *  GROUND_PATH_RADIUS of this block - i.e. "is this plane actually
     *  parked somewhere on charted airport ground infrastructure." */
    @org.jetbrains.annotations.Nullable
    private AirportLayout findGroundOrigin(AirportRegistry registry, BlockPos pos) {
        for (AirportLayout candidate : registry.all()) {
            if (isNearGroundPath(candidate, pos)) return candidate;
        }
        return null;
    }

    /**
     * The closest point ON a taxiway or runway line (not just the closest
     * drawn node) to `from`. Engaging steers the plane here first, so parking
     * anywhere within the buffer alongside a line is enough - the plane turns
     * and joins the line itself rather than needing to sit exactly on a node.
     */
    @org.jetbrains.annotations.Nullable
    private static BlockPos nearestPointOnGroundPath(AirportLayout layout, BlockPos from) {
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;

        List<BlockPos> runway = positionsOf(layout, Waypoint.Type.RUNWAY);
        if (runway.size() == 2) {
            BlockPos p = closestPointOnSegment(runway.get(0), runway.get(1), from);
            best = p;
            bestDist = horizontalDistance(p, from);
        }
        List<BlockPos> taxiway = positionsOf(layout, Waypoint.Type.TAXIWAY);
        for (int i = 0; i + 1 < taxiway.size(); i += 2) {
            BlockPos p = closestPointOnSegment(taxiway.get(i), taxiway.get(i + 1), from);
            double d = horizontalDistance(p, from);
            if (d < bestDist) {
                bestDist = d;
                best = p;
            }
        }
        return best;
    }

    /** The point on segment a-b closest to p, keeping a/b's Y (ground height
     *  varies; the horizontal projection is what matters here). */
    private static BlockPos closestPointOnSegment(BlockPos a, BlockPos b, BlockPos p) {
        double ax = a.getX(), az = a.getZ();
        double dx = b.getX() - ax, dz = b.getZ() - az;
        double lengthSq = dx * dx + dz * dz;
        double t = lengthSq == 0 ? 0 : ((p.getX() - ax) * dx + (p.getZ() - az) * dz) / lengthSq;
        t = Math.max(0, Math.min(1, t));
        return new BlockPos(
                (int) Math.round(ax + t * dx),
                (int) Math.round(a.getY() + t * (b.getY() - a.getY())),
                (int) Math.round(az + t * dz));
    }

    /** The closest piece of drawn ground infrastructure to this block, across
     *  every registered airport, for the "tow it here" hint. */
    private record NearestGround(String description, BlockPos pos, double distance) { }

    @org.jetbrains.annotations.Nullable
    private NearestGround findNearestGround(AirportRegistry registry, BlockPos from) {
        NearestGround best = null;
        for (AirportLayout layout : registry.all()) {
            for (var gate : layout.gates().entrySet()) {
                best = closer(best, new NearestGround(
                        layout.displayName() + " " + gate.getKey(), gate.getValue(),
                        horizontalDistance(gate.getValue(), from)));
            }
            best = closer(best, nearestOnPoints(layout, Waypoint.Type.RUNWAY, "runway", from));
            best = closer(best, nearestOnPoints(layout, Waypoint.Type.TAXIWAY, "taxiway", from));
        }
        return best;
    }

    @org.jetbrains.annotations.Nullable
    private static NearestGround nearestOnPoints(AirportLayout layout, Waypoint.Type type, String label, BlockPos from) {
        NearestGround best = null;
        for (BlockPos point : positionsOf(layout, type)) {
            best = closer(best, new NearestGround(
                    layout.displayName() + " " + label, point, horizontalDistance(point, from)));
        }
        return best;
    }

    @org.jetbrains.annotations.Nullable
    private static NearestGround closer(@org.jetbrains.annotations.Nullable NearestGround a,
                                        @org.jetbrains.annotations.Nullable NearestGround b) {
        if (a == null) return b;
        if (b == null) return a;
        return b.distance() < a.distance() ? b : a;
    }

    private static boolean isNearGroundPath(AirportLayout layout, BlockPos pos) {
        for (BlockPos gate : layout.gates().values()) {
            if (horizontalDistance(gate, pos) <= GROUND_PATH_RADIUS) return true;
        }
        if (isNearSegment(positionsOf(layout, Waypoint.Type.RUNWAY), pos)) return true;
        // Taxiway is a set of 2-point segments (backbone + one per gate
        // spur, see AirportMapScreen), not one line - check every pair.
        List<BlockPos> taxiway = positionsOf(layout, Waypoint.Type.TAXIWAY);
        for (int i = 0; i + 1 < taxiway.size(); i += 2) {
            if (distanceToSegment(taxiway.get(i), taxiway.get(i + 1), pos) <= GROUND_PATH_RADIUS) return true;
        }
        return false;
    }

    private static boolean isNearSegment(List<BlockPos> line, BlockPos pos) {
        return line.size() == 2 && distanceToSegment(line.get(0), line.get(1), pos) <= GROUND_PATH_RADIUS;
    }

    private static double horizontalDistance(BlockPos a, BlockPos b) {
        double dx = a.getX() - b.getX();
        double dz = a.getZ() - b.getZ();
        return Math.sqrt(dx * dx + dz * dz);
    }

    /** Closest distance from `p` to the line segment a-b, ignoring Y (ground
     *  proximity is a horizontal question - ramps and terrain height vary). */
    private static double distanceToSegment(BlockPos a, BlockPos b, BlockPos p) {
        double ax = a.getX(), az = a.getZ();
        double bx = b.getX(), bz = b.getZ();
        double dx = bx - ax, dz = bz - az;
        double lengthSq = dx * dx + dz * dz;
        double t = lengthSq == 0 ? 0 : ((p.getX() - ax) * dx + (p.getZ() - az) * dz) / lengthSq;
        t = Math.max(0, Math.min(1, t));
        double closestX = ax + t * dx;
        double closestZ = az + t * dz;
        double ddx = p.getX() - closestX, ddz = p.getZ() - closestZ;
        return Math.sqrt(ddx * ddx + ddz * ddz);
    }

    /** "On the ground" = close to the terrain surface below, as opposed to
     *  mid-flight. A real contraption would have proper flight/grounded
     *  state to read instead of this heightmap proxy - see class doc. */
    private static boolean isOnGround(ServerLevel level, BlockPos pos) {
        int surfaceY = level.getHeight(Heightmap.Types.WORLD_SURFACE, pos.getX(), pos.getZ());
        return pos.getY() <= surfaceY + GROUND_HEIGHT_TOLERANCE;
    }

    private void sendTelemetry(MinecraftServer server) {
        if (!SkyportConfig.telemetry) return;
        if (controllingPlayerId == null || simulatedPosition == null) return;
        ServerPlayer player = server.getPlayerList().getPlayer(controllingPlayerId);
        // Same earshot rule as everything else. This is the noisiest thing
        // the mod can do - once a second, forever - and it was the one path
        // that skipped the radius check, so turning telemetry on to watch one
        // aircraft meant every aircraft narrating from across the map.
        if (player == null || !withinEarshot(player)) return;
        String pos = String.format("%.0f, %.0f, %.0f", simulatedPosition.x, simulatedPosition.y, simulatedPosition.z);
        String pitch = Math.abs(pitchDegrees) < 1 ? "level" : String.format("%+.0f deg", pitchDegrees);
        // Says outright whether it's flying a real craft or just simulating,
        // so "the plane isn't moving" is answerable at a glance instead of
        // needing a code read.
        boolean flyingReal = server.getTickCount() >= 0
                && lastPhysicsTickGameTime > 0
                && server.overworld().getGameTime() - lastPhysicsTickGameTime < 20;
        String mode = flyingReal ? "FLYING" : "sim";
        player.displayClientMessage(
                Component.literal("[" + callsign() + "] " + state + " @ " + pos + "  " + pitch
                        + fuelReadout() + "  (" + mode + ")"), true);
    }

    /**
     * Seconds of flight left in the lit fuel, at the rate it is burning now.
     *
     * Seconds rather than a raw reserve because the reserve is denominated in
     * reference-speed ticks, which means nothing to anyone: the useful
     * question is how long you have at the speed you are actually flying, and
     * that answer moves when the throttle does.
     */
    private String fuelReadout() {
        if (!powerMode().needsFuel()) return "";
        if (fuelReserve <= 0) return "  DRY";
        return String.format("  fuel %.0fs", fuelReserve / fuelBurnRate() / 20.0);
    }

    private void message(String text) {
        if (level == null || level.isClientSide || controllingPlayerId == null) return;
        ServerPlayer player = ((ServerLevel) level).getServer().getPlayerList().getPlayer(controllingPlayerId);
        if (!withinEarshot(player)) return;
        message(player, text);
    }

    /** Progress update - action bar rather than chat, so a fleet of planes
     *  doesn't bury everything else the player is reading. */
    private void note(@org.jetbrains.annotations.Nullable String text) {
        if (!SkyportConfig.actionBarMessages) return;
        if (text == null || level == null || level.isClientSide || controllingPlayerId == null) return;
        ServerPlayer player = ((ServerLevel) level).getServer().getPlayerList().getPlayer(controllingPlayerId);
        if (player == null || !withinEarshot(player)) return;
        player.displayClientMessage(Component.literal("[" + callsign() + "] " + text), true);
    }

    /**
     * Is the player close enough to this aircraft to be told what it is doing?
     *
     * An aircraft narrating its whole schedule to whoever last touched it is
     * fine with one aeroplane and unbearable with six, especially when they
     * are all somewhere else. Standing next to the thing is a good proxy for
     * caring what it is up to right now; the tower is where you go to check
     * on one you are not standing next to.
     *
     * Measured against the craft's tracked position rather than getBlockPos,
     * which is sub-level-local while mounted and would compare a player's
     * world coordinates against an offset inside the aircraft.
     */
    /** The real world this aircraft is in, seeing through the sub-level it
     *  may be riding inside. */
    @org.jetbrains.annotations.Nullable
    private ServerLevel worldLevel() {
        if (activeSubLevel != null && activeSubLevel.getLevel() instanceof ServerLevel parent) return parent;
        return level instanceof ServerLevel direct ? direct : null;
    }

    private boolean withinEarshot(@org.jetbrains.annotations.Nullable ServerPlayer player) {
        if (player == null) return false;
        int radius = SkyportConfig.messageRadius;
        if (radius <= 0) return true; // 0 means "wherever I am", as before
        if (simulatedPosition == null) return true;
        // A player in the Nether is not near an aircraft in the Overworld,
        // however close the numbers happen to look.
        ServerLevel world = worldLevel();
        if (world != null && player.level() != world) return false;
        // simulatedPosition is already in world coordinates, so comparing a
        // player's position against it is valid whether the block is mounted
        // on a craft or sitting on the ground.
        return player.position().closerThan(simulatedPosition, radius);
    }

    private void message(@org.jetbrains.annotations.Nullable ServerPlayer player, @org.jetbrains.annotations.Nullable String text) {
        if (!SkyportConfig.chatMessages) return;
        if (player == null || text == null) return;
        player.sendSystemMessage(Component.literal("[" + callsign() + "] " + text));
    }

    @Override
    protected void saveAdditional(CompoundTag tag, HolderLookup.Provider registries) {
        super.saveAdditional(tag, registries);
        // The schedule IS worth persisting - it's player-authored config,
        // not transient flight state, and losing it on reload would mean
        // retyping the whole itinerary.
        tag.put("schedule", schedule.save());
        lock.save(tag);
        tag.putInt("scheduleIndex", scheduleIndex);
        if (controllingPlayerId != null) tag.putUUID("controllingPlayerId", controllingPlayerId);
        if (planeId != null) tag.putUUID("planeId", planeId);
        tag.putString("state", state.name());
        tag.putInt("currentWaypointIndex", currentWaypointIndex);
        // Fuel already lit is spent - reloading must not hand it back. Held
        // as a remaining amount rather than a deadline, so it simply pauses
        // while this block entity is unloaded instead of draining away in a
        // world clock the aircraft was not flying in.
        if (fuelReserve > 0) tag.putDouble("fuelReserve", fuelReserve);
        tag.putInt("unattendedTicksLeft", unattendedTicksLeft);
        // originAirportId, holdingEntryIndex, waitUntilGameTime and
        // simulatedPosition are intentionally NOT persisted - transient
        // stand-ins for real contraption movement, not worth preserving
        // across a restart. They re-initialize next time it starts moving.
    }

    @Override
    protected void loadAdditional(CompoundTag tag, HolderLookup.Provider registries) {
        super.loadAdditional(tag, registries);
        lock.load(tag);
        if (tag.contains("schedule")) schedule = FlightSchedule.load(tag.getCompound("schedule"));
        scheduleIndex = tag.getInt("scheduleIndex");
        if (tag.hasUUID("controllingPlayerId")) controllingPlayerId = tag.getUUID("controllingPlayerId");
        if (tag.hasUUID("planeId")) planeId = tag.getUUID("planeId");
        if (tag.contains("state")) state = FlightState.valueOf(tag.getString("state"));
        currentWaypointIndex = tag.getInt("currentWaypointIndex");
        fuelReserve = tag.getDouble("fuelReserve");
        // An absent tag is an aircraft saved before this setting existed.
        // Born with a full allowance rather than none: zero would mean every
        // aircraft already in a world woke up out of time, which is exactly
        // the state that made Wake look broken.
        unattendedTicksLeft = tag.contains("unattendedTicksLeft")
                ? tag.getInt("unattendedTicksLeft")
                : SkyportConfig.unattendedMinutes * 60 * 20;
        // simulatedPosition is deliberately NOT restored here.
        //
        // It used to be seeded with getBlockPos().getCenter(), which for a
        // block on an assembled craft is a plot-local coordinate - somewhere
        // in the sub-level storage region, not where the aeroplane is. The
        // state machine then ran against it on the first tick after a reload:
        // isOnGround said no, so a departure went to CLIMB instead of
        // PUSHBACK and the aircraft flew off without taxiing, and rememberSelf
        // wrote that position to the tower, which is where the ghost aircraft
        // on the map came from.
        //
        // Both callbacks set it from the sub-level's own pose, and serverTick
        // sets it for a block with no craft at all. Leaving it null until then
        // is what makes those the only sources.
    }
}
