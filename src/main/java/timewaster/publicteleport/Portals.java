package timewaster.publicteleport;

import static timewaster.publicteleport.Messages.MessageType.ERROR;
import static timewaster.publicteleport.Messages.MessageType.SUCCESS;
import static timewaster.publicteleport.Messages.MessageType.WARNING;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import org.jetbrains.annotations.Nullable;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.common.ClientboundTransferPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import timewaster.publicteleport.records.Portal;
import timewaster.publicteleport.records.Teleport;

public final class Portals {
    private static final Integer MIN = Integer.MIN_VALUE;
    private static final int MAX_PARTICLES = 5000;
    private static final Pattern HOST_PATTERN = Pattern
        .compile("^(\\[[0-9A-Fa-f:]+\\]|[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?(\\.[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*)$");
    private static Map<String, Portal> tempPortalData = new HashMap<String, Portal>();
    private static Map<ServerPlayer, Vec3> playersPosition = new HashMap<ServerPlayer, Vec3>();
    private static Map<ServerPlayer, Boolean> playersInPortal = new HashMap<ServerPlayer, Boolean>();

    private Portals() {
    }

    @Nullable
    private static BlockPos getBlockPositionPlayerLooksAt(ServerPlayer player, String action) {
        if (!"from".equals(action) && !"to".equals(action)) {
            return BlockPos.ZERO;
        }
        Vec3 start = player.getEyePosition(1.0f);
        Vec3 dir = player.getViewVector(1.0f);
        Vec3 end = start.add(dir.scale(player.blockInteractionRange()));
        BlockHitResult blockHitResult = player.level().clip(new ClipContext(
            start,
            end,
            ClipContext.Block.COLLIDER,
            ClipContext.Fluid.NONE,
            player));

        if (blockHitResult.getType() != BlockHitResult.Type.BLOCK) {
            Messages.sendMessage(player, "portal_set_no_block", ERROR);
            return null;
        }

        return blockHitResult.getBlockPos();
    }

    @Nullable
    private static String sanitiseTargetUrl(String url) {
        String[] parts = url.split(":(?=[^:]*$)");
        if (parts.length != 2) {
            return null;
        }
        String host = parts[0];
        String portString = parts[1];
        int port;

        try {
            port = Integer.parseInt(portString);
        } catch (NumberFormatException exception) {
            return null;
        }

        if (host.startsWith("http://")) {
            host = host.substring(7);
        }
        if (host.startsWith("https://")) {
            host = host.substring(8);
        }

        if (port < 1 || port > 65535 || !HOST_PATTERN.matcher(host).matches()) {
            return null;
        }

        return host + ":" + port;
    }

    @Nullable
    private static Teleport createPortalTarget(CommandContext<CommandSourceStack> context, ServerPlayer player, String action, String name) {
        Teleport target = Teleport.create(player, name);

        if ("targetPosition".equals(action) && !TeleportSafety.isPositionToSetTeleportable(player, target, "Portal")) {
            return null;
        }

        if ("targetUrl".equals(action)) {
            String url = StringArgumentType.getString(context, "url");
            String sanitisedUrl = sanitiseTargetUrl(url);

            if (sanitisedUrl == null) {
                Messages.sendMessage(player, "portal_set_url_invalid", ERROR, url);
                return null;
            }

            target = new Teleport(name, 0, 0, 0, 0.0f, 0.0f, "url:" + sanitisedUrl);
        }

        return target;
    }

    private static String getTempPortalKey(ServerPlayer player, String name) {
        return player.getStringUUID() + ":" + name;
    }

    @Nullable
    private static Portal mutateTempPortalData(CommandContext<CommandSourceStack> context, ServerPlayer player, String action) {
        String name = StringArgumentType.getString(context, "name");
        BlockPos blockPosition = getBlockPositionPlayerLooksAt(player, action);
        Teleport teleportTarget = createPortalTarget(context, player, action, name);
        if (blockPosition == null || teleportTarget == null) {
            return null;
        }
        String dimensionIdentifier = Utils.getDimensionNameByLevel(player.level());
        Portal existingPortalData = tempPortalData.getOrDefault(getTempPortalKey(player, name), new Portal("", MIN, MIN, MIN, MIN, MIN, MIN, null));
        boolean otherCornerIsSet = "from".equals(action) ? existingPortalData.bX() > MIN : "to".equals(action) && existingPortalData.aX() > MIN;

        if (otherCornerIsSet && !dimensionIdentifier.equals(existingPortalData.dimension())) {
            Messages.sendMessage(player, "portal_set_other_dimension", ERROR, name);
            return null;
        }

        Portal newPortalData = new Portal(
            ("from".equals(action) || "to".equals(action)) ? dimensionIdentifier : existingPortalData.dimension(),
            "from".equals(action) ? blockPosition.getX() : existingPortalData.aX(),
            "from".equals(action) ? blockPosition.getY() : existingPortalData.aY(),
            "from".equals(action) ? blockPosition.getZ() : existingPortalData.aZ(),
            "to".equals(action) ? blockPosition.getX() : existingPortalData.bX(),
            "to".equals(action) ? blockPosition.getY() : existingPortalData.bY(),
            "to".equals(action) ? blockPosition.getZ() : existingPortalData.bZ(),
            action.startsWith("target") ? teleportTarget : existingPortalData.target());

        tempPortalData.put(getTempPortalKey(player, name), newPortalData);

        return newPortalData;
    }

    private static Portal normalisePortal(Portal portal) {
        return new Portal(
            portal.dimension(),
            Math.min(portal.aX(), portal.bX()),
            Math.min(portal.aY(), portal.bY()),
            Math.min(portal.aZ(), portal.bZ()),
            Math.max(portal.aX(), portal.bX()),
            Math.max(portal.aY(), portal.bY()),
            Math.max(portal.aZ(), portal.bZ()),
            portal.target());
    }

    private static Vec3i getPortalSize(Portal portal) {
        int portalW = portal.bX() - portal.aX() + 1;
        int portalH = portal.bY() - portal.aY() + 1;
        int portalD = portal.bZ() - portal.aZ() + 1;

        return new Vec3i(portalW, portalH, portalD);
    }

    private static boolean setPortal(ServerPlayer player, Portal portalData) {
        Portal portal = normalisePortal(portalData);

        if (PublicTeleport.storage.setPortal(player, portal)) {
            Vec3i size = getPortalSize(portal);

            // only fill portal if smaller than 1000 block³
            if ((long) size.getX() * size.getY() * size.getZ() < 1000) {
                Level level = Utils.getLevelbyDimension(player, portal.dimension());
                Block purplePane = BuiltInRegistries.BLOCK.getValue(Identifier.fromNamespaceAndPath("minecraft", "purple_stained_glass_pane"));
                BlockPos from = new BlockPos(portalData.aX(), portalData.aY(), portalData.aZ());
                BlockPos to = new BlockPos(portalData.bX(), portalData.bY(), portalData.bZ());

                for (int x = portal.aX(); x <= portal.bX(); x++) {
                    for (int y = portal.aY(); y <= portal.bY(); y++) {
                        for (int z = portal.aZ(); z <= portal.bZ(); z++) {
                            BlockPos blockPos = new BlockPos(x, y, z);
                            BlockState blockState = level.getBlockState(blockPos);

                            // only replace air and breakable corner blocks, never existing builds
                            if (blockState.getDestroySpeed(level, blockPos) < 0 || (!blockState.isAir() && !(blockPos.equals(from) || blockPos.equals(to)))) {
                                continue;
                            }

                            BlockState state = Block.updateFromNeighbourShapes(purplePane.defaultBlockState(), Objects.requireNonNull(level), blockPos);

                            level.setBlock(blockPos, state, Block.UPDATE_ALL | Block.UPDATE_SUPPRESS_DROPS);
                        }
                    }
                }
            } else {
                Messages.sendMessage(player, "portal_set_no_glass", WARNING);
            }

            tempPortalData.remove(getTempPortalKey(player, portal.target().name()));
            Messages.sendMessage(player, "portal_set", SUCCESS, portal.target().name());

            return true;
        }

        return false;
    }

    private static void sendSuccess(CommandContext<CommandSourceStack> context, ServerPlayer player, String action) {
        String name = StringArgumentType.getString(context, "name");
        String successIdentifier = switch (action) {
            case "from" -> "portal_set_from";
            case "to" -> "portal_set_to";
            case "targetPosition" -> "portal_set_pos";
            case "targetUrl" -> "portal_set_url";
            default -> "unknown_error";
        };

        Messages.sendMessage(player, successIdentifier, SUCCESS, name);
    }

    private static void teleportOrRedirectPlayer(ServerPlayer player, Teleport target, Vec3 oldPosition) {
        if (target.dimension().startsWith("url:")) {
            String url = target.dimension().substring(4);
            int splitPosition = url.lastIndexOf(":");
            ClientboundTransferPacket packet = new ClientboundTransferPacket(Objects.requireNonNull(url.substring(0, splitPosition)),
                Integer.parseInt(url.substring(splitPosition + 1)), Objects.requireNonNull(Map.of()));
            Entity ride = player.getRootVehicle();

            if (oldPosition != null) {
                ride.teleport(new TeleportTransition(
                    player.level(),
                    oldPosition,
                    Vec3.ZERO,
                    ride.getYRot(),
                    ride.getXRot(),
                    Objects.requireNonNull(Set.of()),
                    TeleportTransition.DO_NOTHING));
            }

            ride.getSelfAndPassengers().forEach(entity -> {
                if (entity instanceof ServerPlayer rider) {
                    rider.connection.send(packet);
                }
            });
        } else {
            Teleports.teleportPlayer(player, target);
        }
    }

    private static boolean playerIsNotInPortal(ServerPlayer player, Portal portal) {
        double blockSize = 1.0; // width of a block to check far edges
        AABB boundingBox = Utils.getPlayerBoundingBox(player, true);

        return !Utils.getDimensionNameByLevel(player.level()).equals(portal.dimension())
            || boundingBox.maxX <= portal.aX() || boundingBox.minX >= portal.bX() + blockSize
            || boundingBox.maxY <= portal.aY() || boundingBox.minY >= portal.bY() + blockSize
            || boundingBox.maxZ <= portal.aZ() || boundingBox.minZ >= portal.bZ() + blockSize;
    }

    /**
     * Sets partial portal data while the user constructs a portal with the
     * {@code /setportal} command, when all three parts are set the portal is
     * automatically saved.
     *
     * @param context the command context
     * @param action  what action the user is performing
     * @return {@code 1} if successful
     */
    public static int setPortalData(CommandContext<CommandSourceStack> context, String action) {
        ServerPlayer player = context.getSource().getPlayer();
        String portalName = StringArgumentType.getString(context, "name");
        if (Teleports.isNameReserved(player, portalName)) {
            return 0;
        }
        if (!PublicTeleport.storage.getPortals().stream().filter(portal -> portal.target().name().equals(portalName)).findFirst().isEmpty()) {
            Messages.sendMessage(player, "portal_exist", ERROR, portalName);
            return 0;
        }
        Portal newPortalData = mutateTempPortalData(context, player, action);

        if (newPortalData == null) {
            return 0;
        }

        if (newPortalData.aX() > MIN && newPortalData.bX() > MIN && newPortalData.target() != null) {
            return setPortal(player, newPortalData) ? 1 : 0;
        }

        sendSuccess(context, player, action);

        return 1;
    }

    /**
     * Emits particles at all portal positions to show they are indeed portals.
     *
     * @param server the server object
     */
    public static void emitParticles(MinecraftServer server) {
        List<Portal> portals = PublicTeleport.storage.getPortals();

        for (Portal portal : portals) {
            for (ServerLevel level : server.getAllLevels()) {
                if (portal.dimension().equals(Utils.getDimensionNameByLevel(level))) {
                    Vec3i size = getPortalSize(portal);
                    long volume = (long) size.getX() * size.getY() * size.getZ();

                    level.sendParticles(
                        ParticleTypes.PORTAL,
                        true,
                        true,
                        size.getX() / 2.0 + portal.aX(),
                        size.getY() / 2.0 + portal.aY() - 0.5,
                        size.getZ() / 2.0 + portal.aZ(),
                        (int) Math.min(MAX_PARTICLES, volume * 2),
                        size.getX() / 5.5, // 5.5 was visually determined to fit
                        size.getY() / 5.5,
                        size.getZ() / 5.5,
                        0.25); // 0.25 was visually determined to fit

                }
            }
        }
    }

    /**
     * Checks if a player (Or the vehicle/mob the player rides) has walked into a
     * portal and teleports the player (And the mount) to the associated target.
     *
     * @param server the server object
     */
    public static void check(MinecraftServer server) {
        List<Portal> portals = PublicTeleport.storage.getPortals();
        if (portals.isEmpty()) {
            return;
        }

        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            Vec3 oldPosition = playersPosition.get(player);
            if (oldPosition != null && player.getRootVehicle().position().equals(oldPosition)) {
                continue;
            }
            Boolean oldInPortal = playersInPortal.get(player);
            boolean newInPortal = false;

            for (Portal portal : portals) {
                if (playerIsNotInPortal(player, portal)) {
                    continue;
                }

                newInPortal = true;

                if (oldInPortal != null && !oldInPortal) {
                    teleportOrRedirectPlayer(player, portal.target(), oldPosition);

                    break;
                }
            }

            playersPosition.put(player, player.getRootVehicle().position());
            playersInPortal.put(player, newInPortal);
        }
    }

    /**
     * Removes the stored portal data of a player, should be called when the
     * player disconnects or respawns (which replaces the player object).
     *
     * @param player the disconnecting player, or the old object of a respawned
     *                   player
     */
    public static void removePlayer(ServerPlayer player) {
        playersPosition.remove(player);
        playersInPortal.remove(player);
    }
}
