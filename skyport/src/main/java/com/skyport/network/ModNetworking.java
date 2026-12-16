package com.skyport.network;

import java.util.UUID;
import net.minecraft.server.level.ServerLevel;
import com.skyport.data.AirportRegistry;
import com.skyport.data.AirportOccupancy;
import com.skyport.Skyport;
import com.skyport.blockentity.AirportStationBlockEntity;
import com.skyport.blockentity.AutopilotBlockEntity;
import com.skyport.client.ClientPayloadHandlers;
import com.skyport.data.AccessControl;
import com.skyport.data.BlockLock;
import com.skyport.data.Lockable;
import com.skyport.data.Waypoint;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

import java.util.List;

/**
 * Registers every custom C2S/S2C payload this addon uses. NeoForge scans
 * for @EventBusSubscriber classes automatically, so this class doesn't
 * need to be referenced anywhere except being imported once (Skyport does
 * this) so the classloader picks it up.
 *
 * The screen-opening half lives in {@link com.skyport.client.ClientPayloadHandlers}
 * and is reached only through the dist guard below. This class used to hold
 * those bodies itself, on the theory that a dedicated server would never
 * execute them and could carry them unused on the classpath. It cannot:
 * @EventBusSubscriber makes FML load this class by name during mod
 * construction, and verifying a body that calls setScreen(ourScreen) forces
 * Screen to load, which a dedicated server refuses. That crashed startup
 * outright until the first server was actually run.
 *
 * Every handler that CHANGES something goes through {@link #authorised},
 * and that is not decoration. These packets are the real interface to the
 * mod - the screens are only a convenient way to produce them, and a
 * modified client can send any of them at any time, for any block in the
 * world, without ever opening anything. A lock enforced in the screen would
 * have guarded nothing at all.
 */
@EventBusSubscriber(modid = Skyport.MOD_ID, bus = EventBusSubscriber.Bus.MOD)
public class ModNetworking {

    /**
     * The version of the messages a client and server exchange - not of the
     * mod.
     *
     * NeoForge compares this, and only this, when a player joins: it never
     * looks at Skyport's own version number. Equal tags let a player in, so a
     * server can run a newer Skyport than its players have as long as nothing
     * here changed - which is what makes a server-only update possible at
     * all. Different tags turn the player away at the door with a message,
     * which is the right answer when the two sides would misread each other.
     *
     * So the one rule: bump this whenever any message's contents change - a
     * field added, removed or reordered, an enum gaining a constant, anything
     * that alters the bytes on the wire. It sat at "1" while messages did
     * change, and a mismatched player got no refusal, only a screen that
     * crashed or showed garbage when opened. NetworkProtocolTest fails the
     * build when the format changes and this does not.
     *
     * History: "1" since the start, though it should have moved before now:
     * 1.0.2 and 1.1.0 both changed messages (the power choice, the airport
     * occupancy view) without bumping it, so a player on an older 1.0.x
     * pack is let in to a 1.1.0 server and then misreads it. Checked against
     * the v1.1.0 tag, nothing on the wire has changed since, so "1" now
     * means the 1.1.0 format, and a 1.1.0 pack can join anything up to here.
     */
    public static final String PROTOCOL_VERSION = "1";

    @SubscribeEvent
    static void register(RegisterPayloadHandlersEvent event) {
        PayloadRegistrar registrar = event.registrar(PROTOCOL_VERSION);

        registrar.playToServer(
                EngageAutopilotPayload.TYPE,
                EngageAutopilotPayload.STREAM_CODEC,
                ModNetworking::handleEngageAutopilot);

        registrar.playToServer(
                DisengageAutopilotPayload.TYPE,
                DisengageAutopilotPayload.STREAM_CODEC,
                ModNetworking::handleDisengageAutopilot);

        registrar.playToServer(
                SaveAirportLayoutPayload.TYPE,
                SaveAirportLayoutPayload.STREAM_CODEC,
                ModNetworking::handleSaveAirportLayout);

        registrar.playToServer(
                SaveSchedulePayload.TYPE,
                SaveSchedulePayload.STREAM_CODEC,
                ModNetworking::handleSaveSchedule);

        registrar.playToServer(
                RequestOccupancyPayload.TYPE,
                RequestOccupancyPayload.STREAM_CODEC,
                ModNetworking::handleRequestOccupancy);

        registrar.playToClient(
                AirportOccupancyPayload.TYPE,
                AirportOccupancyPayload.STREAM_CODEC,
                ModNetworking::handleAirportOccupancy);

        registrar.playToServer(
                WakeAircraftPayload.TYPE,
                WakeAircraftPayload.STREAM_CODEC,
                ModNetworking::handleWakeAircraft);

        registrar.playToServer(
                AtcTrafficPayload.Request.TYPE,
                AtcTrafficPayload.Request.STREAM_CODEC,
                ModNetworking::handleAtcTrafficRequest);

        registrar.playToServer(
                PasscodePayload.TYPE,
                PasscodePayload.STREAM_CODEC,
                ModNetworking::handlePasscode);

        registrar.playToServer(
                LockRequestPayload.TYPE,
                LockRequestPayload.STREAM_CODEC,
                ModNetworking::handleLockRequest);

        registrar.playToServer(
                RenameVorPayload.TYPE,
                RenameVorPayload.STREAM_CODEC,
                ModNetworking::handleRenameVor);

        registrar.playToClient(
                AtcTrafficPayload.TYPE,
                AtcTrafficPayload.STREAM_CODEC,
                ModNetworking::handleAtcTraffic);

        registrar.playToClient(
                OpenAirportMapPayload.TYPE,
                OpenAirportMapPayload.STREAM_CODEC,
                ModNetworking::handleOpenAirportMap);

        registrar.playToClient(
                OpenAutopilotPayload.TYPE,
                OpenAutopilotPayload.STREAM_CODEC,
                ModNetworking::handleOpenAutopilot);

        registrar.playToClient(
                OpenAtcPayload.TYPE,
                OpenAtcPayload.STREAM_CODEC,
                ModNetworking::handleOpenAtc);

        registrar.playToClient(
                OpenPasscodePayload.TYPE,
                OpenPasscodePayload.STREAM_CODEC,
                ModNetworking::handleOpenPasscode);

        registrar.playToClient(
                OpenVorPayload.TYPE,
                OpenVorPayload.STREAM_CODEC,
                ModNetworking::handleOpenVor);
    }

    // ---- access ----

    /**
     * The block entity at a position a client named, if that chunk is
     * already loaded - and null rather than loading it if not.
     *
     * Level#getBlockEntity loads the chunk it is asked about, synchronously
     * on the server thread, generating it if it has never existed. Every
     * position here comes off the network, so a client could name anywhere
     * at all and have the server stop to build it. Nobody legitimately acts
     * on a block in an unloaded chunk - the screen that sends these was
     * opened on a block that was loaded - so refusing costs nothing. Not a
     * distance check, deliberately: a block mounted on a craft lives at
     * plot coordinates nowhere near the player using it.
     */
    @org.jetbrains.annotations.Nullable
    private static BlockEntity loadedBlockEntity(net.minecraft.world.level.Level level, BlockPos pos) {
        return level.isLoaded(pos) ? level.getBlockEntity(pos) : null;
    }

    /**
     * Find the block this packet names and check the sender may act on it.
     * Returns null - and says why in chat - if they may not.
     *
     * The lookup is deliberately made through the sender's own level. A
     * packet naming a position in a level the player is not in finds
     * nothing, and this is what makes that true without a second check.
     */
    private static <T extends Lockable> T authorised(ServerPlayer player, BlockPos pos, Class<T> type) {
        BlockEntity blockEntity = loadedBlockEntity(player.level(), pos);
        if (!type.isInstance(blockEntity)) return null;

        T target = type.cast(blockEntity);
        BlockLock lock = target.skyportLock();
        AccessControl.Result result = AccessControl.check(player, lock);
        if (result == AccessControl.Result.ALLOWED) return target;

        // Say something rather than dropping it on the floor. A refusal that
        // looks exactly like a bug gets reported as a bug.
        player.sendSystemMessage(Component.literal(result == AccessControl.Result.NEEDS_PASSCODE
                ? "[Skyport] Locked by " + lock.ownerName() + ". Right-click it to enter the passcode."
                : "[Skyport] Locked by " + lock.ownerName() + "."));
        return null;
    }

    // ---- C2S: player -> server ----

    private static void handleEngageAutopilot(EngageAutopilotPayload payload, IPayloadContext context) {
        context.enqueueWork(() -> {
            ServerPlayer player = (ServerPlayer) context.player();
            AutopilotBlockEntity autopilot = authorised(player, payload.pos(), AutopilotBlockEntity.class);
            if (autopilot != null) autopilot.engage(payload.schedule(), player);
        });
    }

    private static void handleDisengageAutopilot(DisengageAutopilotPayload payload, IPayloadContext context) {
        context.enqueueWork(() -> {
            ServerPlayer player = (ServerPlayer) context.player();
            // Guarded like the rest. Disengaging someone else's aircraft is
            // not the lesser act it sounds like: mid-flight it stops driving
            // the craft forward and brings it down.
            AutopilotBlockEntity autopilot = authorised(player, payload.pos(), AutopilotBlockEntity.class);
            if (autopilot != null) autopilot.disengage();
        });
    }

    /**
     * Wake one parked aircraft on request from the tower.
     *
     * Left unguarded, unlike its neighbours here, and worth saying why: it
     * changes nothing about the aircraft. It loads the world around one for
     * a few minutes so that aircraft's own schedule can run, the cost is
     * bounded and self-expiring (see FleetWake), and the tower is a public
     * display - restricting it to whoever owns the aeroplane would defeat
     * what the tower is for.
     */
    private static void handleWakeAircraft(WakeAircraftPayload payload, IPayloadContext context) {
        context.enqueueWork(() -> {
            ServerPlayer player = (ServerPlayer) context.player();
            var registry = com.skyport.data.AirportRegistry.get(player.serverLevel());
            String callsign = registry.knownById(payload.planeId())
                    .map(com.skyport.data.AirportRegistry.KnownAircraft::callsign)
                    .orElse("That aircraft");
            boolean woken = com.skyport.world.FleetWake.wake(player.getServer(), payload.planeId());
            if (!woken) {
                player.sendSystemMessage(Component.literal(
                        "[Skyport] Could not wake " + callsign + " - it may have moved already."));
                return;
            }
            player.sendSystemMessage(Component.literal("[Skyport] Loading the world around "
                    + callsign + " for " + com.skyport.SkyportConfig.fleetWakeMinutes + " minutes."));
            // Report back once it has had a chance to tick, rather than
            // leaving "did that do anything" to guesswork.
            com.skyport.world.FleetWake.confirmLater(player.getServer(), payload.planeId(),
                    player.getUUID(), callsign);
        });
    }

    private static void handleAtcTrafficRequest(AtcTrafficPayload.Request payload, IPayloadContext context) {
        context.enqueueWork(() -> {
            ServerPlayer player = (ServerPlayer) context.player();
            var registry = com.skyport.data.AirportRegistry.get(player.serverLevel());
            com.skyport.blockentity.AtcBlockEntity.pruneGhostAirports(player.serverLevel(), registry);
            // Null when the tower has gone - broken, or its chunk unloaded
            // under it. The player's own position is the honest stand-in:
            // they are standing at the tower, or on the aircraft carrying
            // it, so the marker stays somewhere true rather than freezing.
            BlockPos tower = com.skyport.blockentity.AtcBlockEntity.openTowerPosition(player);
            PacketDistributor.sendToPlayer(player, new AtcTrafficPayload(
                    List.copyOf(registry.all()),
                    List.copyOf(registry.allVors()),
                    List.copyOf(registry.allTraffic(player.serverLevel().getGameTime())),
                    tower != null ? tower : player.blockPosition()));
        });
    }

    /**
     * The owner asking for the passcode box, from the button inside the
     * block's own screen.
     *
     * The check is here and not on the button. The button only knows that
     * somebody clicked it; whether that person may set a code on this block
     * is the server's to answer, and answering it anywhere else would mean
     * a modified client could open a lock it does not own - which is the
     * one thing a lock has to refuse.
     */
    private static void handleLockRequest(LockRequestPayload payload, IPayloadContext context) {
        context.enqueueWork(() -> {
            ServerPlayer player = (ServerPlayer) context.player();
            if (!(loadedBlockEntity(player.level(), payload.pos()) instanceof Lockable lockable)) return;
            BlockLock lock = lockable.skyportLock();

            if (!AccessControl.mayAdminister(player, lock)) {
                player.sendSystemMessage(Component.literal(
                        "[Skyport] Only " + lock.ownerName() + " can change this lock."));
                return;
            }
            String label = lockable instanceof AirportStationBlockEntity ? "Airport Station"
                    : lockable instanceof com.skyport.blockentity.VorBlockEntity ? "VOR Beacon" : "Autopilot";
            PacketDistributor.sendToPlayer(player,
                    new OpenPasscodePayload(payload.pos(), true, lock.hasPasscode(), label));
        });
    }

    /**
     * Either an attempt at a block's passcode, or its owner setting one.
     *
     * Both land here rather than in the screen, because the screen runs on
     * the sender's own machine. Note the setting path tests mayAdminister,
     * which is stricter than ordinary access: knowing the code gets you
     * into a block, not into its lock. Otherwise the first guest let in
     * could set a new code and shut the owner out of their own airport.
     */
    private static void handlePasscode(PasscodePayload payload, IPayloadContext context) {
        context.enqueueWork(() -> {
            ServerPlayer player = (ServerPlayer) context.player();
            if (!(loadedBlockEntity(player.level(), payload.pos()) instanceof Lockable lockable)) return;
            BlockLock lock = lockable.skyportLock();

            if (payload.setting()) {
                if (!AccessControl.mayAdminister(player, lock)) {
                    player.sendSystemMessage(Component.literal(
                            "[Skyport] Only " + lock.ownerName() + " can change this lock."));
                    return;
                }
                // Anyone who had proved the OLD code loses that standing.
                // "I changed the code" has to actually turn people out.
                AccessControl.forget(lock);
                lock.setPasscode(payload.code());
                if (lockable instanceof BlockEntity blockEntity) blockEntity.setChanged();
                player.sendSystemMessage(Component.literal(payload.code().isBlank()
                        ? "[Skyport] Passcode cleared. Only you can open this now."
                        : "[Skyport] Passcode set."));
                return;
            }

            if (AccessControl.submit(player, lock, payload.code())) {
                player.sendSystemMessage(Component.literal(
                        "[Skyport] Unlocked. Right-click it again to open it."));
            } else {
                player.sendSystemMessage(Component.literal("[Skyport] Wrong passcode."));
            }
        });
    }

    /**
     * Every screen-opening handler goes through here.
     *
     * The dist check is not belt-and-braces - a dedicated server does load
     * this class (FML resolves @EventBusSubscriber classes by name during mod
     * construction) and would verify these method bodies. Calling into
     * ClientPayloadHandlers by plain invokestatic leaves the reference
     * unresolved until something actually runs it, which on a server is
     * never. Putting a screen type in a signature here instead would load it
     * and crash the server at startup, which is exactly what happened.
     */
    private static boolean onClient() {
        return FMLEnvironment.dist == Dist.CLIENT;
    }

    private static void handleAtcTraffic(AtcTrafficPayload payload, IPayloadContext context) {
        if (!onClient()) return;
        ClientPayloadHandlers.atcTraffic(payload, context);
    }

    private static void handleSaveSchedule(SaveSchedulePayload payload, IPayloadContext context) {
        context.enqueueWork(() -> {
            ServerPlayer player = (ServerPlayer) context.player();
            AutopilotBlockEntity autopilot = authorised(player, payload.pos(), AutopilotBlockEntity.class);
            if (autopilot != null) autopilot.setSchedule(payload.schedule());
        });
    }

    /**
     * Read-only, so it does not go through authorised().
     *
     * Everything that changes something does, and for good reason. This
     * changes nothing: it answers a question about traffic that the ATC
     * block already shows to anybody who walks up to it, and the Create
     * display board already writes on a wall for the whole server to read. A
     * locked station is locked against being edited, not against being
     * looked at - and refusing to say which gate is busy would make the lock
     * hide information its owner is already broadcasting.
     */
    private static void handleRequestOccupancy(RequestOccupancyPayload payload, IPayloadContext context) {
        context.enqueueWork(() -> {
            ServerPlayer player = (ServerPlayer) context.player();
            if (!(player.level() instanceof ServerLevel serverLevel)) return;
            if (!(loadedBlockEntity(serverLevel, payload.stationPos())
                    instanceof AirportStationBlockEntity station)) {
                return;
            }
            UUID airportId = station.airportId();
            if (airportId == null) return;
            AirportRegistry.get(serverLevel).byId(airportId).ifPresent(airport ->
                    PacketDistributor.sendToPlayer(player, new AirportOccupancyPayload(
                            AirportOccupancy.of(serverLevel, airport))));
        });
    }

    private static void handleSaveAirportLayout(SaveAirportLayoutPayload payload, IPayloadContext context) {
        context.enqueueWork(() -> {
            ServerPlayer player = (ServerPlayer) context.player();
            AirportStationBlockEntity station =
                    authorised(player, payload.stationPos(), AirportStationBlockEntity.class);
            if (station == null) return;

            station.saveLayout(payload.layout());
            // Explicit confirmation so "did that actually register" isn't
            // a guessing game - the Autopilot's airport picker only ever
            // sees whatever was last saved here. Reports every element,
            // not just gates: a layout can look drawn but be missing the
            // runway or taxiway the autopilot actually needs.
            var layout = payload.layout();
            player.sendSystemMessage(Component.literal(String.format(
                    "[Skyport] Saved '%s' - runway %d/2, taxiway %d, holding %d, final %d, gates %d.",
                    layout.displayName(),
                    layout.waypoints(Waypoint.Type.RUNWAY).size(),
                    layout.waypoints(Waypoint.Type.TAXIWAY).size(),
                    layout.waypoints(Waypoint.Type.HOLDING_PATTERN).size(),
                    layout.waypoints(Waypoint.Type.FINAL_LEG).size(),
                    layout.gates().size())));
        });
    }

    /** Naming a VOR, guarded like every other handler that changes something:
     *  a rename changes what every schedule routed over that VOR shows. */
    private static void handleRenameVor(RenameVorPayload payload, IPayloadContext context) {
        context.enqueueWork(() -> {
            ServerPlayer player = (ServerPlayer) context.player();
            com.skyport.blockentity.VorBlockEntity vor =
                    authorised(player, payload.pos(), com.skyport.blockentity.VorBlockEntity.class);
            if (vor == null) return;
            com.skyport.data.VorBeacon renamed = vor.rename(payload.name());
            if (renamed == null) return;
            player.sendSystemMessage(Component.literal(String.format("[Skyport] Saved VOR '%s' at %d, %d.",
                    renamed.name(), renamed.pos().getX(), renamed.pos().getZ())));
        });
    }

    // ---- S2C: server -> player ----

    private static void handleOpenAirportMap(OpenAirportMapPayload payload, IPayloadContext context) {
        if (!onClient()) return;
        ClientPayloadHandlers.openAirportMap(payload, context);
    }

    private static void handleOpenAtc(OpenAtcPayload payload, IPayloadContext context) {
        if (!onClient()) return;
        ClientPayloadHandlers.openAtc(payload, context);
    }

    private static void handleAirportOccupancy(AirportOccupancyPayload payload, IPayloadContext context) {
        if (!onClient()) return;
        ClientPayloadHandlers.airportOccupancy(payload, context);
    }

    private static void handleOpenAutopilot(OpenAutopilotPayload payload, IPayloadContext context) {
        if (!onClient()) return;
        ClientPayloadHandlers.openAutopilot(payload, context);
    }

    private static void handleOpenPasscode(OpenPasscodePayload payload, IPayloadContext context) {
        if (!onClient()) return;
        ClientPayloadHandlers.openPasscode(payload, context);
    }

    private static void handleOpenVor(OpenVorPayload payload, IPayloadContext context) {
        if (!onClient()) return;
        ClientPayloadHandlers.openVor(payload, context);
    }
}
