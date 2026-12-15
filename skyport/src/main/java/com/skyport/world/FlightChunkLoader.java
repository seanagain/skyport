package com.skyport.world;

import com.skyport.Skyport;
import com.skyport.SkyportConfig;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.minecraft.core.BlockPos;
import net.neoforged.neoforge.common.world.chunk.RegisterTicketControllersEvent;
import net.neoforged.neoforge.common.world.chunk.TicketController;
import net.neoforged.neoforge.common.world.chunk.TicketHelper;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Keeps the chunks a plane is flying through loaded.
 *
 * This is the problem the project deferred from the start: a contraption in
 * an unloaded chunk stops being simulated, so planes freeze mid-route, and
 * a queue of them piles up at the same spot waiting to be looked at. Create's
 * trains dodge it by tracking position as lightweight data independent of
 * chunk loading and only reassembling when observed, which is a large piece
 * of engineering. Force-loading a moving bubble around each plane is the
 * blunter answer, and the one that works with a real rigid body.
 *
 * The cost is real: every plane in the air holds a patch of world loaded,
 * which is exactly the server load this addon set out to avoid. It's kept
 * as small as it can be: a configurable radius around the plane (see
 * SkyportConfig), only while a flight is actually engaged, and released the
 * moment it lands or disengages. The tickets ARE ticking ones, because the
 * autopilot block entity has to keep running to fly the aircraft - which
 * also means everything else in those chunks ticks, and is why the radius is
 * worth keeping small.
 */
@EventBusSubscriber(modid = Skyport.MOD_ID, bus = EventBusSubscriber.Bus.MOD)
public final class FlightChunkLoader {



    public static final TicketController CONTROLLER =
            new TicketController(ResourceLocation.fromNamespaceAndPath(Skyport.MOD_ID, "flight"),
                    (level, helper) -> dropRestoredTickets("flight", level, helper));

    private FlightChunkLoader() { }

    @SubscribeEvent
    static void register(RegisterTicketControllersEvent event) {
        event.register(CONTROLLER);
    }

    /**
     * Throw away every ticket NeoForge restored for us from the last session.
     *
     * Tickets issued through a TicketController are persistent: NeoForge
     * writes them into the level's forced-chunk data and puts them all back
     * on the next boot. The autopilot's record of what it holds does NOT
     * survive (it is a transient field), so a restored ticket is one nothing
     * knows about and nothing will ever release. Every restart that caught an
     * aircraft mid-leg left its bubble behind, permanently - a 5x5 patch of
     * ticking world at whatever spot the aircraft happened to be passing when
     * the server went down, long after the aircraft itself had moved on.
     *
     * Dropping them all is safe because nothing depends on them. Aircraft
     * that were airborne are put back in the air by FleetWake.resumeAirborne
     * on server start, from the roster rather than from stale tickets, and
     * from then on each one issues and releases its own bubble as normal.
     * Used by FleetWake's controller too, whose expiry bookkeeping is just as
     * transient.
     */
    static void dropRestoredTickets(String which, ServerLevel level, TicketHelper helper) {
        int owners = 0;
        for (UUID owner : List.copyOf(helper.getEntityTickets().keySet())) {
            helper.removeAllTickets(owner);
            owners++;
        }
        for (BlockPos owner : List.copyOf(helper.getBlockTickets().keySet())) {
            helper.removeAllTickets(owner);
            owners++;
        }
        if (owners > 0) {
            Skyport.LOGGER.info("Dropped leftover {} chunk tickets for {} aircraft in {} from the last session",
                    which, owners, level.dimension().location());
        }
    }

    /**
     * Moves this plane's loaded bubble to sit around `centre`, adding and
     * dropping tickets only where the set actually changed - re-issuing every
     * ticket every tick would churn chunk loading pointlessly.
     *
     * @param held the chunks currently forced for this plane; updated in place
     */
    public static void follow(ServerLevel level, UUID planeId, ChunkPos centre, Set<ChunkPos> held) {
        follow(level, planeId, centre, held, SkyportConfig.chunkRadius);
    }

    /** As above, with an explicit radius - a parked aircraft needs far less
     *  than a flying one. */
    public static void follow(ServerLevel level, UUID planeId, ChunkPos centre, Set<ChunkPos> held, int radius) {
        // Master switch: a server may prefer to handle loading itself, or to
        // accept aircraft freezing when unobserved.
        if (!SkyportConfig.chunkLoading) {
            releaseAll(level, planeId, held);
            return;
        }
        Set<ChunkPos> wanted = new HashSet<>();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                wanted.add(new ChunkPos(centre.x + dx, centre.z + dz));
            }
        }

        for (ChunkPos pos : wanted) {
            if (held.add(pos)) {
                CONTROLLER.forceChunk(level, planeId, pos.x, pos.z, true, true);
            }
        }
        held.removeIf(pos -> {
            if (wanted.contains(pos)) return false;
            CONTROLLER.forceChunk(level, planeId, pos.x, pos.z, false, true);
            return true;
        });
    }

    /** Drops every chunk this plane was holding - on landing, disengaging, or
     *  the block being broken. Leaving these behind would pin the world open. */
    public static void releaseAll(ServerLevel level, UUID planeId, Set<ChunkPos> held) {
        for (ChunkPos pos : held) {
            CONTROLLER.forceChunk(level, planeId, pos.x, pos.z, false, true);
        }
        held.clear();
    }
}
