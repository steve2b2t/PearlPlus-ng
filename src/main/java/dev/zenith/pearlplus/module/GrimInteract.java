package dev.zenith.pearlplus.module;

import com.zenith.Proxy;
import com.zenith.feature.pathfinder.Baritone;
import com.zenith.feature.pathfinder.PathingRequestFuture;
import com.zenith.feature.pathfinder.goals.GoalNear;
import com.zenith.feature.player.InputRequest;
import com.zenith.feature.player.InputRequestFuture;
import com.zenith.feature.player.RotationHelper;
import com.zenith.feature.player.World;
import com.zenith.feature.player.raycast.RaycastHelper;
import org.cloudburstmc.math.vector.Vector2f;
import org.geysermc.mcprotocollib.protocol.data.game.entity.player.Hand;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.player.ServerboundPunchPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.player.ServerboundUseItemOnPacket;

import static com.zenith.Globals.BARITONE;
import static com.zenith.Globals.BLOCK_DATA;
import static com.zenith.Globals.BOT;
import static com.zenith.Globals.CACHE;
import static com.zenith.Globals.INPUTS;
import static dev.zenith.pearlplus.PearlPlusPlugin.LOG;
import static dev.zenith.pearlplus.PearlPlusPlugin.PLUGIN_CONFIG;

final class GrimInteract {
    static final int LOOK_TICKS = 5;
    static final int LOOK_LOCK_TIMEOUT_TICKS = 20;

    enum ClickResult {
        WAITING_FOR_LOOK, RAY_MISS, NO_TARGET, DISCONNECTED, FAILED, SENT
    }

    private GrimInteract() {}

    static PathingRequestFuture pathIntoReach(int x, int y, int z) {
        int rangeSq = Math.max(2, (int) Math.pow(BOT.getBlockReachDistance() - 1, 2));
        return BARITONE.pathTo(new GoalNear(x, y, z, rangeSq));
    }

    static InputRequestFuture lookAt(int x, int y, int z) {
        var center = World.blockInteractionCenter(x, y, z);
        Vector2f rot = RotationHelper.rotationTo(center.x(), center.y(), center.z());
        return INPUTS.submit(InputRequest.builder()
                .owner(GrimInteract.class)
                .yaw(rot.getX())
                .pitch(rot.getY())
                .priority(Baritone.getPriority() + 1)
                .build());
    }

    static boolean hasInteractableTarget(int x, int y, int z) {
        var block = World.getBlock(x, y, z);
        if (block.isAir()) {
            return false;
        }
        var boxes = BLOCK_DATA.getInteractionBoxesFromBlockStateId(World.getBlockStateId(x, y, z));
        return boxes != null && !boxes.isEmpty();
    }

    static boolean isLookingAt(int x, int y, int z) {
        var ray = RaycastHelper.playerEyeRaycastThroughToBlockTarget(x, y, z);
        return ray.hit() && ray.x() == x && ray.y() == y && ray.z() == z;
    }

    static ClickResult tickLookClick(int x, int y, int z, int lookTicksRemaining) {
        try {
            lookAt(x, y, z);
            if (lookTicksRemaining > 0) {
                return ClickResult.WAITING_FOR_LOOK;
            }
            if (!hasInteractableTarget(x, y, z)) {
                return ClickResult.NO_TARGET;
            }
            return useItemOnIfLookingAt(x, y, z);
        } catch (RuntimeException | LinkageError e) {
            // UseItemOn may already have been sent. A later tick must not repeat the click.
            LOG.warn("Block interaction failed at [{}, {}, {}]", x, y, z, e);
            return ClickResult.FAILED;
        }
    }

    /**
     * Sends UseItemOn for the target block only if the current look ray hits it.
     * Never sends UseItem, so a held ender pearl cannot be thrown.
     */
    private static ClickResult useItemOnIfLookingAt(int x, int y, int z) {
        var ray = RaycastHelper.playerEyeRaycastThroughToBlockTarget(x, y, z);
        if (!ray.hit() || ray.x() != x || ray.y() != y || ray.z() != z) {
            debug("Not looking at [" + x + ", " + y + ", " + z + "], refusing click"
                    + (ray.hit() ? " (hit [" + ray.x() + ", " + ray.y() + ", " + ray.z() + "])" : " (miss)"));
            return ClickResult.RAY_MISS;
        }
        var client = Proxy.getInstance().getClient();
        if (client == null || !client.isConnected()) {
            return ClickResult.DISCONNECTED;
        }
        try (var prediction = CACHE.getChunkCache().getBlockStatePredictionHandler().startPredicting()) {
            var write = client.send(new ServerboundUseItemOnPacket(
                    x, y, z,
                    ray.direction().mcpl(),
                    Hand.MAIN_HAND,
                    0f, 0f, 0f,
                    false,
                    false,
                    prediction.currentSequence()
            ));
            if (write.isDone() && !write.isSuccess()) {
                throw new IllegalStateException("UseItemOn write failed", write.cause());
            }
        }
        // Match Zenith 26.3's own block right-click sequence.
        client.sendAsync(ServerboundPunchPacket.INSTANCE);
        debug("Sent UseItemOn [" + x + ", " + y + ", " + z + "] face=" + ray.direction());
        return ClickResult.SENT;
    }

    static void debug(String message) {
        if (PLUGIN_CONFIG.debug) {
            LOG.info("[debug] " + message);
        }
    }
}
