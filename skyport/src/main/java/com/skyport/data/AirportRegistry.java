package com.skyport.data;

import com.skyport.Skyport;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.phys.Vec3;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The world-level list of every airport that exists, keyed by a random id
 * assigned when its station block is placed. This is what makes "pick any
 * airport, anywhere" possible in the autopilot GUI, instead of only being
 * able to fly to airports within loaded chunks.
 *
 * Always stored on the Overworld (see {@link #get}) so it survives even if
 * an airport itself is in the Nether/End and that dimension isn't loaded.
 *
 * Also holds the live traffic picture and the clearances that keep aircraft
 * out of each other's way. Those are transient - see each field for why -
 * with the exception of the aircraft roster, which must survive precisely
 * because an aircraft that stops ticking cannot report itself.
 */
public class AirportRegistry extends SavedData {

    private static final String DATA_NAME = Skyport.MOD_ID + "_airports";

    public static final SavedData.Factory<AirportRegistry> FACTORY =
            new SavedData.Factory<>(AirportRegistry::new, AirportRegistry::load, null);

    private final Map<UUID, AirportLayout> airports = new HashMap<>();

    public static AirportRegistry get(ServerLevel level) {
        ServerLevel overworld = level.getServer().overworld();
        return overworld.getDataStorage().computeIfAbsent(FACTORY, DATA_NAME);
    }

    public Optional<AirportLayout> byId(UUID id) {
        return Optional.ofNullable(airports.get(id));
    }

    public Collection<AirportLayout> all() {
        return airports.values();
    }

    public void put(AirportLayout layout) {
        airports.put(layout.id(), layout);
        setDirty();
    }

    public void remove(UUID id) {
        airports.remove(id);
        setDirty();
    }

    /**
     * Every VOR beacon, by id.
     *
     * Persisted, and kept here rather than in a registry of its own because a
     * schedule names airports and VORs in the same list: both have to be
     * found from anywhere, loaded or not, through the lookup the autopilot
     * already makes.
     */
    private final Map<UUID, VorBeacon> vors = new HashMap<>();

    public Optional<VorBeacon> vorById(@org.jetbrains.annotations.Nullable UUID id) {
        return id == null ? Optional.empty() : Optional.ofNullable(vors.get(id));
    }

    public Collection<VorBeacon> allVors() {
        return vors.values();
    }

    public void putVor(VorBeacon vor) {
        vors.put(vor.id(), vor);
        setDirty();
    }

    public void removeVor(UUID id) {
        if (vors.remove(id) != null) setDirty();
    }

    /**
     * Which plane currently has the run of each runway - the smallest thing
     * that counts as air traffic control.
     *
     * A departure holds one from pushback until it is airborne; an arrival
     * holds one from final approach until it is parked at the gate. Between
     * those, at the gate, it is free. The taxiway is claimed separately,
     * because at a small field it is often the same strip as the runway and
     * two aircraft on it cannot pass.
     *
     * Deliberately NOT persisted: it describes planes moving right now, and
     * a clearance surviving a restart would block an airport forever with no
     * plane left to release it.
     *
     * Keyed by runway, not by airport, so a field with a separate departure
     * strip can run a departure and an arrival at once - which is the entire
     * point of drawing a second one.
     *
     * An airport with one runway resolves both roles to the same key, so it
     * behaves exactly as it did: one aircraft on the strip at a time.
     */
    private final transient Map<String, UUID> trafficClearances = new HashMap<>();

    /** Runway 0 is the one arrivals land on; 1 is the departure strip, if
     *  the field has one. See AirportLayout#departureRunway. */
    public static final int ARRIVAL_RUNWAY = 0;
    public static final int DEPARTURE_RUNWAY = 1;

    public static String runwayKey(UUID airportId, int runwayIndex) {
        return airportId + "#" + runwayIndex;
    }

    /**
     * When each clearance was last confirmed by the plane holding it.
     *
     * A clearance is a lease, not a lock. Every path that hands one back can
     * be skipped - the block is broken mid-flight, its chunk unloads, the
     * server stops - and a clearance nobody is left to release locks the
     * airport permanently, with every other aircraft circling a field that is
     * actually empty. Holders re-confirm each tick (see heartbeat), so a
     * clearance whose holder has gone quiet can simply be taken.
     */
    private final transient Map<UUID, Long> clearanceSeen = new HashMap<>();

    /** How long a holder can go silent before its clearance is up for grabs. */
    private static final long CLEARANCE_TIMEOUT_TICKS = 200; // 10 seconds

    private <K> boolean available(Map<K, UUID> clearances, K key, UUID planeId, long now) {
        UUID holder = clearances.get(key);
        if (holder == null || holder.equals(planeId)) return true;
        Long seen = clearanceSeen.get(holder);
        return seen == null || now - seen > CLEARANCE_TIMEOUT_TICKS;
    }

    /** Called every tick by a plane holding any clearance, to keep its lease
     *  alive. Silence is what lets a stuck clearance be reclaimed. */
    public void heartbeat(UUID planeId, long now) {
        clearanceSeen.put(planeId, now);
    }

    /**
     * Ask for the run of an airport. Granted if nobody else holds it, if this
     * plane already does (so re-asking every tick is harmless), or if the
     * current holder has gone silent long enough to be presumed gone.
     */
    public boolean tryClaimTraffic(UUID airportId, int runwayIndex, UUID planeId, long now) {
        String key = runwayKey(airportId, runwayIndex);
        if (!available(trafficClearances, key, planeId, now)) return false;
        trafficClearances.put(key, planeId);
        clearanceSeen.put(planeId, now);
        return true;
    }

    /** Give the runway back - parked at a gate, safely airborne, or disengaged. */
    public void releaseTraffic(UUID airportId, int runwayIndex, UUID planeId) {
        trafficClearances.remove(runwayKey(airportId, runwayIndex), planeId);
    }

    /**
     * Who is on each helipad, keyed by airport and pad name.
     *
     * Deliberately its own thing, sharing nothing with the runway and taxiway
     * clearances. A helicopter landing on a pad doesn't stop a plane using
     * the runway, and vice versa - they don't occupy the same ground - so
     * folding pads into the airport-wide clearance would serialise aircraft
     * that never actually conflict. One pad, one aircraft; nothing more.
     */
    private final transient Map<String, UUID> padClaims = new HashMap<>();

    private static String padKey(UUID airportId, String padName) {
        return airportId + "/" + padName;
    }

    /** Claim a pad to land on, or keep one already held. Refused if another
     *  aircraft is parked there and still reporting. */
    public boolean tryClaimPad(UUID airportId, String padName, UUID planeId, long now) {
        String key = padKey(airportId, padName);
        UUID holder = padClaims.get(key);
        if (holder != null && !holder.equals(planeId)) {
            Long seen = clearanceSeen.get(holder);
            if (seen != null && now - seen <= CLEARANCE_TIMEOUT_TICKS) return false;
        }
        padClaims.put(key, planeId);
        clearanceSeen.put(planeId, now);
        return true;
    }

    /** Free a pad - on lifting off from it, or on disengaging. */
    public void releasePad(UUID airportId, String padName, UUID planeId) {
        padClaims.remove(padKey(airportId, padName), planeId);
    }

    /** Who is sitting on this pad, if anyone. */
    @org.jetbrains.annotations.Nullable
    public UUID padHolder(UUID airportId, String padName) {
        return padClaims.get(padKey(airportId, padName));
    }

    /** Who currently holds the runway here, if anyone - so a plane stuck in
     *  the pattern can say what it's waiting for instead of just circling. */
    @org.jetbrains.annotations.Nullable
    public UUID trafficHolder(UUID airportId, int runwayIndex) {
        return trafficClearances.get(runwayKey(airportId, runwayIndex));
    }

    /**
     * Who is on the taxiway - the stretch between the gates and the hold
     * point. Separate from the runway clearance so a plane can be waiting at
     * the hold line while another is taking off, but still only one plane at
     * a time, because a shared strip has nowhere to pass.
     */
    private final transient Map<UUID, UUID> taxiwayClearances = new HashMap<>();

    public boolean tryClaimTaxiway(UUID airportId, UUID planeId, long now) {
        if (!available(taxiwayClearances, airportId, planeId, now)) return false;
        taxiwayClearances.put(airportId, planeId);
        clearanceSeen.put(planeId, now);
        return true;
    }

    public void releaseTaxiway(UUID airportId, UUID planeId) {
        taxiwayClearances.remove(airportId, planeId);
    }

    /**
     * Who holds the run of the taxiways here, if anyone.
     *
     * One answer for the whole airport, because that is what the claim is -
     * the taxiways are taken as a set, not a segment at a time. Anything
     * showing this to a player has to say so rather than implying a
     * particular strip is busy.
     */
    @org.jetbrains.annotations.Nullable
    public UUID taxiwayHolder(UUID airportId) {
        return taxiwayClearances.get(airportId);
    }

    /**
     * Is this holder still reporting in, or has it gone quiet?
     *
     * Every clearance here is a lease rather than a lock - see
     * clearanceSeen - so one whose holder has stopped confirming it is
     * already free for the taking even though the map still lists it. A
     * clearance in that state and one genuinely occupied look identical from
     * the outside, and they mean opposite things to somebody waiting, so
     * anything displaying them needs to be able to tell them apart.
     */
    public boolean clearanceIsLive(@org.jetbrains.annotations.Nullable UUID planeId, long now) {
        if (planeId == null) return false;
        Long seen = clearanceSeen.get(planeId);
        return seen != null && now - seen <= CLEARANCE_TIMEOUT_TICKS;
    }

    /**
     * Take the runway and the taxiway together, or neither.
     *
     * Arrivals have to claim both up front, and this is a deadlock fix, not
     * caution: a departure takes the taxiway then wants the runway, so an
     * arrival taking them in the opposite order - runway first, then the
     * taxiway to reach a gate - is the classic cycle where each holds what
     * the other needs. Grabbing both atomically means an arrival that cannot
     * have the whole path simply stays in the pattern, holding nothing.
     */
    public boolean tryClaimArrival(UUID airportId, UUID planeId, long now) {
        // Arrivals always mean runway 0 - the strip the final leg points at.
        String key = runwayKey(airportId, ARRIVAL_RUNWAY);
        if (!available(trafficClearances, key, planeId, now)) return false;
        if (!available(taxiwayClearances, airportId, planeId, now)) return false;
        trafficClearances.put(key, planeId);
        taxiwayClearances.put(airportId, planeId);
        clearanceSeen.put(planeId, now);
        return true;
    }

    /**
     * Every aircraft with an autopilot engaged, and where it was last seen.
     *
     * Unlike everything else in this class's runtime state, this IS persisted
     * - and it has to be. An aircraft whose chunks are released stops ticking
     * entirely, so it cannot report itself, wake itself, or be found by
     * anything that only looks at loaded chunks. Without a written-down list,
     * a fleet spread across airports nobody is standing in would be invisible
     * and unreachable until a player walked to each one.
     *
     * It covers everything engaged, not only aircraft parked at a gate. An
     * aircraft can stop ticking anywhere - halfway through a leg is the
     * common case, since that is where it is when the last player walks away
     * - and one frozen mid-flight is exactly as lost as one asleep at a gate.
     * Entries leave only when an autopilot disengages or its block is broken.
     */
    private final Map<UUID, KnownAircraft> known = new HashMap<>();

    /**
     * One aircraft: enough to list it, find it again with the world unloaded,
     * and say what it was doing when it went quiet.
     */
    public record KnownAircraft(UUID planeId, String dimension, BlockPos position,
                                String callsign, String destination, String state) { }

    /**
     * When each aircraft last reported in.
     *
     * An aircraft that is still ticking and one whose chunks have been
     * released look identical in the list above, but only the second needs
     * waking, and the tower is where someone would go to find that out.
     * Transient because it means nothing after a restart: nothing has
     * reported yet, so everything is asleep, which is precisely what the
     * absence of an entry says.
     */
    private final transient Map<UUID, Long> knownLastSeen = new HashMap<>();

    /** Longer than the report interval, short enough that an aircraft whose
     *  chunks were just released shows as asleep almost immediately. */
    private static final long AWAKE_WINDOW_TICKS = 40;

    /** Far enough that a cruising aircraft doesn't mark the file dirty on
     *  every single tick, close enough to find it again afterwards. */
    private static final int POSITION_WRITE_THRESHOLD = 16;

    public void remember(UUID planeId, String dimension, BlockPos position,
                         String callsign, String destination, String state, long now) {
        // Always freshen the heartbeat, even when nothing worth persisting
        // changed - "still here" is the whole point of it.
        knownLastSeen.put(planeId, now);

        KnownAircraft existing = known.get(planeId);
        KnownAircraft updated = new KnownAircraft(planeId, dimension, position,
                callsign, destination, state);
        if (existing == null) {
            known.put(planeId, updated);
            setDirty();
            return;
        }

        // Keep the in-memory record current every tick, but only mark the
        // save file dirty when something has actually moved or changed. A
        // cruising aircraft shifts position constantly and none of those
        // intermediate points are worth writing.
        known.put(planeId, updated);
        boolean worthWriting = !existing.state().equals(state)
                || !existing.callsign().equals(callsign)
                || !existing.destination().equals(destination)
                || !existing.dimension().equals(dimension)
                || existing.position().distSqr(position)
                        > (double) POSITION_WRITE_THRESHOLD * POSITION_WRITE_THRESHOLD;
        if (worthWriting) setDirty();
    }

    /** Is this aircraft still ticking, or have its chunks gone? */
    public boolean isAwake(UUID planeId, long now) {
        Long seen = knownLastSeen.get(planeId);
        return seen != null && now - seen <= AWAKE_WINDOW_TICKS;
    }

    /** A parked aircraft by id, for waking one on request. */
    public Optional<KnownAircraft> knownById(UUID planeId) {
        return Optional.ofNullable(known.get(planeId));
    }

    /**
     * Everything the tower should be able to see - the whole fleet, not only
     * what happens to be loaded.
     *
     * Built from the written-down roster rather than from live reports, and
     * live positions are laid over the top of it where they exist. That order
     * matters: an aircraft that stops reporting has NOT gone anywhere, it is
     * frozen exactly where it was, and building the list from live reports
     * alone made aircraft vanish off the map and reappear minutes later when
     * something else happened to load that patch of world.
     */
    public List<TrafficReport> allTraffic(long now) {
        List<TrafficReport> all = new ArrayList<>();
        for (KnownAircraft aircraft : known.values()) {
            TrafficReport live = airborneTraffic.get(aircraft.planeId());
            if (live != null && isAwake(aircraft.planeId(), now)) {
                all.add(live);
                continue;
            }
            // No live report does not mean asleep. An aircraft parked at a
            // gate is ticking perfectly happily and simply has nothing
            // airborne to report - its recorded state is the true one, and
            // calling it asleep would offer to wake something already awake.
            // ASLEEP is specifically the absence of a heartbeat.
            String state = isAwake(aircraft.planeId(), now) ? aircraft.state() : "ASLEEP";
            all.add(new TrafficReport(aircraft.planeId(), aircraft.callsign(), state,
                    Vec3.atCenterOf(aircraft.position()), aircraft.destination(), false));
        }
        return all;
    }

    /** Drop an aircraft from the roster - it disengaged, or its block is gone. */
    public void forget(UUID planeId) {
        knownLastSeen.remove(planeId);
        if (known.remove(planeId) != null) setDirty();
    }

    public Collection<KnownAircraft> known() {
        return known.values();
    }

    /**
     * Where every airborne plane currently is, for separation checks.
     *
     * Transient for the same reason as the clearances: a stale position from
     * before a restart would have live aircraft dodging a ghost.
     */
    private final transient Map<UUID, TrafficReport> airborneTraffic = new HashMap<>();

    /** When each airborne report last arrived - see allTraffic. */
    private final transient Map<UUID, Long> airborneSeen = new HashMap<>();

    public void reportAirborne(TrafficReport report, long now) {
        airborneTraffic.put(report.planeId(), report);
        airborneSeen.put(report.planeId(), now);
    }

    /**
     * Take an aircraft off the board for good - it parked, or disengaged.
     *
     * Deliberately the only way an entry leaves. An aircraft that simply
     * stops reporting is NOT removed: see allTraffic for why.
     */
    public void clearAirborne(UUID planeId) {
        airborneTraffic.remove(planeId);
        airborneSeen.remove(planeId);
    }

    public Map<UUID, TrafficReport> airborneTraffic() {
        return airborneTraffic;
    }

    /**
     * Routes a terrain scan has recently passed, and until when that answer
     * is trusted.
     *
     * The scan runs at every departure, and reaching terrain nobody is near
     * means loading chunks from disk on the server thread - dozens of them on
     * a long route. An aircraft looping between two airports unattended paid
     * that at every gate, for an answer that had not changed since the last
     * lap. Hills do not move; something built across a route since will be
     * found when the entry runs out.
     *
     * Only clear results are kept. A refusal is something the player is
     * meant to act on, and should be re-checked the moment they have.
     * Transient and per world, which is why it lives here: a remembered
     * answer from another save in the same session would be meaningless.
     */
    private final transient Map<Object, Long> clearRoutes = new HashMap<>();
    private static final long CLEAR_ROUTE_TTL_TICKS = 10 * 60 * 20;
    private static final int CLEAR_ROUTE_LIMIT = 1024;

    public boolean routeKnownClear(Object route, long now) {
        Long until = clearRoutes.get(route);
        if (until == null) return false;
        if (now < until) return true;
        clearRoutes.remove(route);
        return false;
    }

    public void rememberClearRoute(Object route, long now) {
        if (clearRoutes.size() >= CLEAR_ROUTE_LIMIT) {
            clearRoutes.values().removeIf(until -> now >= until);
            if (clearRoutes.size() >= CLEAR_ROUTE_LIMIT) clearRoutes.clear();
        }
        clearRoutes.put(route, now + CLEAR_ROUTE_TTL_TICKS);
    }

    @Override
    public CompoundTag save(CompoundTag tag, HolderLookup.Provider registries) {
        ListTag list = new ListTag();
        for (AirportLayout layout : airports.values()) {
            list.add(layout.save());
        }
        tag.put("airports", list);

        ListTag parkedList = new ListTag();
        for (KnownAircraft aircraft : known.values()) {
            CompoundTag entry = new CompoundTag();
            entry.putUUID("planeId", aircraft.planeId());
            entry.putString("dimension", aircraft.dimension());
            entry.putInt("x", aircraft.position().getX());
            entry.putInt("y", aircraft.position().getY());
            entry.putInt("z", aircraft.position().getZ());
            entry.putString("callsign", aircraft.callsign());
            entry.putString("destination", aircraft.destination());
            entry.putString("state", aircraft.state());
            parkedList.add(entry);
        }
        tag.put("parked", parkedList);

        ListTag vorList = new ListTag();
        for (VorBeacon vor : vors.values()) vorList.add(vor.save());
        tag.put("vors", vorList);
        return tag;
    }

    private static AirportRegistry load(CompoundTag tag, HolderLookup.Provider registries) {
        AirportRegistry registry = new AirportRegistry();
        ListTag list = tag.getList("airports", 10); // 10 = CompoundTag id
        for (int i = 0; i < list.size(); i++) {
            AirportLayout layout = AirportLayout.load(list.getCompound(i));
            registry.airports.put(layout.id(), layout);
        }

        ListTag parkedList = tag.getList("parked", 10);
        for (int i = 0; i < parkedList.size(); i++) {
            CompoundTag entry = parkedList.getCompound(i);
            UUID id = entry.getUUID("planeId");
            // Worlds saved before parked aircraft carried a callsign read as
            // empty strings rather than failing to load.
            registry.known.put(id, new KnownAircraft(id, entry.getString("dimension"),
                    new BlockPos(entry.getInt("x"), entry.getInt("y"), entry.getInt("z")),
                    entry.getString("callsign"), entry.getString("destination"),
                    entry.contains("state") ? entry.getString("state") : "WAITING"));
        }

        // Absent from a world saved before VORs existed, which simply reads as
        // an empty list - no VORs, rather than no registry.
        ListTag vorList = tag.getList("vors", 10);
        for (int i = 0; i < vorList.size(); i++) {
            VorBeacon vor = VorBeacon.load(vorList.getCompound(i));
            registry.vors.put(vor.id(), vor);
        }
        return registry;
    }
}
