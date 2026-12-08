package timewaster.publicteleport;

import java.lang.management.ManagementFactory;
import java.text.DecimalFormat;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import java.util.function.Function;

import org.jetbrains.annotations.NotNull;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;

import net.fabricmc.api.EnvType;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.StringArgument;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.suggestions.ServerOnlyCustomSuggestion;
import net.minecraft.commands.suggestions.SuggestionContext;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionCheck;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import timewaster.publicteleport.commands.Back;
import timewaster.publicteleport.commands.Help;
import timewaster.publicteleport.commands.Homes;
import timewaster.publicteleport.commands.Portals;
import timewaster.publicteleport.commands.Rtp;
import timewaster.publicteleport.commands.Spawn;
import timewaster.publicteleport.commands.Tpa;
import timewaster.publicteleport.commands.Warps;
import timewaster.publicteleport.records.Config;
import timewaster.publicteleport.records.Portal;

/**
 * Registers the mod's Brigadier commands and provides shared helpers used by
 * the individual command classes to build their argument nodes.
 */
public final class Registrar {
    public enum SuggestionType {
        HOMES, NONE, PLAYERS, PORTALS, WARPS
    }

    /**
     * Permission check for commands everyone can use (was Commands.LEVEL_ALL before
     * Minecraft 26.4).
     */
    @NotNull
    public static final PermissionCheck LEVEL_ALL = PermissionCheck.AlwaysPass.INSTANCE;
    /**
     * Permission check for OP-only commands (was Commands.LEVEL_OWNERS before
     * Minecraft 26.4).
     */
    @NotNull
    public static final PermissionCheck LEVEL_OWNERS = new PermissionCheck.Require(Permissions.COMMANDS_OWNER);

    private Registrar() {
    }

    private static CompletableFuture<Suggestions> getSuggestions(MinecraftServer server, CommandContext<? extends SuggestionContext> context,
        SuggestionsBuilder builder, SuggestionType type) {
        if (!(Objects.requireNonNull(context.getSource()).entity() instanceof ServerPlayer player)) {
            return builder.buildFuture();
        }

        if (type != SuggestionType.NONE) {
            if (type == SuggestionType.HOMES || type == SuggestionType.WARPS) {
                List<String> teleportNames = PublicTeleport.storage.getTeleportNames(player, type == SuggestionType.WARPS);

                if (teleportNames != null) {
                    for (String name : teleportNames) {
                        builder.suggest(name);
                    }
                }
            }

            if (type == SuggestionType.PLAYERS) {
                for (ServerPlayer activePlayer : server.getPlayerList().getPlayers()) {
                    if (!player.getUUID().equals(activePlayer.getUUID())) {
                        builder.suggest(activePlayer.getName().getString());
                    }
                }
            }

            if (type == SuggestionType.PORTALS) {
                List<Portal> portals = PublicTeleport.storage.getPortals();

                portals.sort(Comparator.comparing((portal) -> portal.target().name()));

                for (Portal portal : portals) {
                    builder.suggest(portal.target().name());
                }
            }
        }

        return builder.buildFuture();
    }

    private static <S> SuggestionProvider<S> buildSuggestions(SuggestionType suggestionType) {
        ServerOnlyCustomSuggestion suggestion = (server, context, builder) -> Objects.requireNonNull(getSuggestions(server, context, builder, suggestionType));

        return suggestion.toBrigadier();
    }

    /**
     * This is only for internal manual testing together with the mod
     * https://github.com/senseiwells/PuppetPlayers and is only active when the
     * coresponding JVM argument "PuppetMaster" is set.
     * I.e.: "java -Xmx2G -DPuppetMaster=1 -jar server.jar nogui"
     */
    private static void registerPuppets(CommandDispatcher<CommandSourceStack> dispatcher) {
        List<String> args = ManagementFactory.getRuntimeMXBean().getInputArguments();

        if (args.contains("-DPuppetMaster=1")) {
            dispatcher.register(Commands.literal("addpuppets")
                .executes((context) -> contextWrapper(context, (ServerPlayer player) -> {
                    for (int i = 0; i < 5; i++) {
                        Utils.getServerByPlayer(player).getCommands().performPrefixedCommand(player.createCommandSourceStack(),
                            "/puppet " + ((Double) Math.random()).toString().substring(2, 12) + " spawn");
                    }

                    return true;
                })));

            dispatcher.register(Commands.literal("movepuppets")
                .then(buildArgumentString("position", SuggestionType.NONE, (ServerPlayer player, String argValue) -> {
                    String[] parts = argValue.split("p");

                    for (ServerPlayer onePlayer : Utils.getPlayersByLevel(player.level())) {
                        if (onePlayer.getClass().toString().contains("PuppetPlayer")) {
                            Utils.getServerByPlayer(player).getCommands().performPrefixedCommand(player.createCommandSourceStack(),
                                "/puppet " + onePlayer.getName().getString() + " actions run minecraft:move_to position " + parts[0] + " " + parts[1] + " "
                                    + parts[2] + " false true");
                        }
                    }

                    return true;
                })));

            dispatcher.register(Commands.literal("getplayersize")
                .executes((context) -> contextWrapper(context, (ServerPlayer player) -> {
                    DecimalFormat df = new DecimalFormat("#.##");
                    AABB boxAll = Utils.getPlayerBoundingBox(player, true);

                    Messages.MessageBuilder message = new Messages.MessageBuilder().appendRaw("-----------");

                    for (Entity entity : player.getRootVehicle().getSelfAndPassengers().toList()) {
                        AABB box = entity.getBoundingBox();

                        message.appendRaw("\nName: " + entity.getName().getString().toString()
                            + " W: " + df.format(box.getXsize())
                            + " H: " + df.format(box.getYsize())
                            + " D: " + df.format(box.getZsize()));
                    }

                    message.appendRaw("\nALL: "
                        + " W: " + df.format(boxAll.getXsize())
                        + " H: " + df.format(boxAll.getYsize())
                        + " D: " + df.format(boxAll.getZsize()));
                    message.send(player);

                    return true;
                })));

        }
    }

    /**
     * Registers the mod's commands with Fabric's command dispatcher.
     */
    public static void registerCommands() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            Config config = PublicTeleport.storage.getConfig();
            boolean hasCommands = false;

            if (config.enableSpawn()) {
                Spawn.register(dispatcher);
                hasCommands = true;
            }

            if (config.enableWarps()) {
                Warps.register(dispatcher);
                hasCommands = true;
            }

            if (config.enableHomes()) {
                Homes.register(dispatcher);
                hasCommands = true;
            }

            if (config.enableBack()) {
                Back.register(dispatcher);
                hasCommands = true;
            }

            if (config.enableRtp()) {
                Rtp.register(dispatcher);
                hasCommands = true;
            }

            if (config.enablePortals()) {
                Portals.register(dispatcher);
                hasCommands = true;
            }

            if (config.enableTpa() && FabricLoader.getInstance().getEnvironmentType() == EnvType.SERVER) {
                Tpa.register(dispatcher);
                hasCommands = true;
            }

            if (hasCommands) {
                Help.register(dispatcher, config);
            }

            registerPuppets(dispatcher);
        });
    }

    /**
     * Adapts a player-only command callback to Brigadier's expected command
     * execution signature.
     *
     * @param context  the command context Brigadier passes to the executor
     * @param callback the command logic to run for the executing player
     * @return {@code 1} if {@code callback} returned {@code true}, otherwise
     *         {@code 0}
     */
    public static int contextWrapper(CommandContext<CommandSourceStack> context,
        Function<ServerPlayer, Boolean> callback) {
        ServerPlayer player = Utils.getPlayerByContext(context);

        return callback.apply(player) ? 1 : 0;
    }

    /**
     * Builds a {@code String} command argument, complete with tab-completion
     * suggestions and an executor.
     *
     * @param argName        the name of the argument node, and the key used to
     *                           read it back from the command context
     * @param suggestionType the type of tab-completion suggestions to offer for
     *                           this argument
     * @param callback       the command logic to run, given the executing
     *                           player and the argument's string value
     * @return the built argument node, ready to be attached under a literal
     *         command node
     */
    public static RequiredArgumentBuilder<CommandSourceStack, String> buildArgumentString(@NotNull String argName, SuggestionType suggestionType,
        BiFunction<ServerPlayer, String, Boolean> callback) {
        return Commands.argument(argName, StringArgument.word())
            .suggests(buildSuggestions(suggestionType))
            .executes((context) -> {
                ServerPlayer player = Utils.getPlayerByContext(context);
                String argValue = Objects.requireNonNull(StringArgumentType.getString(context, argName));

                return callback.apply(player, argValue) ? 1 : 0;
            });
    }

    /**
     * Builds a player-selector command argument, complete with tab-completion
     * suggestions and an executor.
     *
     * @param argName        the name of the argument node, and the key used to
     *                           read it back from the command context
     * @param suggestionType the type of tab-completion suggestions to offer for
     *                           this argument
     * @param callback       the command logic to run, given the executing
     *                           player and the resolved target player
     * @return the built argument node, ready to be attached under a literal
     *         command node
     */
    public static RequiredArgumentBuilder<CommandSourceStack, EntitySelector> buildArgumentPlayer(@NotNull String argName, SuggestionType suggestionType,
        BiFunction<ServerPlayer, ServerPlayer, Boolean> callback) {
        return Commands.argument(argName, EntityArgument.player())
            .suggests(buildSuggestions(suggestionType))
            .executes((context) -> {
                ServerPlayer player = Utils.getPlayerByContext(context);
                ServerPlayer target = EntityArgument.getPlayer(Objects.requireNonNull(context), argName);

                return callback.apply(player, target) ? 1 : 0;
            });
    }
}
