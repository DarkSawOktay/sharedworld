package link.sharedworld.worldrelay;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import link.sharedworld.host.SharedWorldServerIdentity;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerBossEvent;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.BossEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.util.UUID;

/**
 * {@code /handoff <player> [seconds]}: a planned host change. Everyone on the
 * world sees a countdown (boss bar and chat); at zero the host leaves through
 * the normal "Save and Quit" path, which publishes the final snapshot, takes
 * the local backup, and lets the backend elect the next host among the
 * players still waiting.
 *
 * <p>The public backend cannot be told who hosts next: it prefers the world
 * owner, then the player who has waited longest. With two players the target
 * is the only candidate; with more, the command warns.
 */
public final class WorldRelayHandoff {
    private static Pending pending;

    private record Pending(UUID targetId, String targetName, HandoffCountdown countdown, ServerBossEvent bar) {
    }

    private WorldRelayHandoff() {
    }

    public static void register() {
        NeoForge.EVENT_BUS.addListener(WorldRelayHandoff::onServerTick);
        NeoForge.EVENT_BUS.addListener((ServerStoppingEvent event) -> clear());
    }

    public static void registerCommands(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("handoff")
                .then(Commands.literal("cancel").executes(WorldRelayHandoff::cancel))
                .then(Commands.argument("player", EntityArgument.player())
                        .executes(context -> start(context, HandoffCountdown.DEFAULT_SECONDS))
                        .then(Commands.argument("seconds", IntegerArgumentType.integer(HandoffCountdown.MIN_SECONDS, HandoffCountdown.MAX_SECONDS))
                                .executes(context -> start(context, IntegerArgumentType.getInteger(context, "seconds"))))));
    }

    private static int start(CommandContext<CommandSourceStack> context, int seconds) throws CommandSyntaxException {
        CommandSourceStack source = context.getSource();
        MinecraftServer server = source.getServer();
        if (!SharedWorldServerIdentity.isManagedWorldServer(server)) {
            source.sendFailure(Component.literal("/handoff only works in a shared world."));
            return 0;
        }
        ServerPlayer host = source.getPlayerOrException();
        if (!server.isSingleplayerOwner(host.getGameProfile())) {
            source.sendFailure(Component.literal("Only the current host can hand off hosting."));
            return 0;
        }
        ServerPlayer target = EntityArgument.getPlayer(context, "player");
        if (target.getUUID().equals(host.getUUID())) {
            source.sendFailure(Component.literal("You are already the host."));
            return 0;
        }
        if (pending != null) {
            source.sendFailure(Component.literal("A handoff to " + pending.targetName()
                    + " is already counting down. Use /handoff cancel first."));
            return 0;
        }
        String targetName = target.getGameProfile().getName();
        ServerBossEvent bar = new ServerBossEvent(barTitle(targetName, seconds),
                BossEvent.BossBarColor.YELLOW, BossEvent.BossBarOverlay.PROGRESS);
        bar.setProgress(1f);
        server.getPlayerList().getPlayers().forEach(bar::addPlayer);
        pending = new Pending(target.getUUID(), targetName, new HandoffCountdown(seconds), bar);

        broadcast(server, Component.literal(host.getGameProfile().getName() + " is handing hosting to " + targetName
                + " in " + seconds + " seconds. The world will pause for about 30 seconds while it moves.")
                .withStyle(ChatFormatting.GOLD));
        if (server.getPlayerList().getPlayerCount() > 2) {
            source.sendSuccess(() -> Component.literal("Warning: with more than two players, the server picks the next host "
                    + "(world owner first, then whoever has waited longest); it may not be " + targetName + ".")
                    .withStyle(ChatFormatting.YELLOW), false);
        }
        return 1;
    }

    private static int cancel(CommandContext<CommandSourceStack> context) {
        CommandSourceStack source = context.getSource();
        if (pending == null) {
            source.sendFailure(Component.literal("No handoff is counting down."));
            return 0;
        }
        ServerPlayer player = source.getPlayer();
        if (player == null || !source.getServer().isSingleplayerOwner(player.getGameProfile())) {
            source.sendFailure(Component.literal("Only the current host can cancel the handoff."));
            return 0;
        }
        clear();
        broadcast(source.getServer(), Component.literal("Handoff cancelled.").withStyle(ChatFormatting.GREEN));
        return 1;
    }

    private static void onServerTick(ServerTickEvent.Post event) {
        Pending current = pending;
        if (current == null) {
            return;
        }
        MinecraftServer server = event.getServer();
        if (server.getPlayerList().getPlayer(current.targetId()) == null) {
            clear();
            broadcast(server, Component.literal("Handoff cancelled: " + current.targetName() + " left.")
                    .withStyle(ChatFormatting.RED));
            return;
        }
        // Players who join mid-countdown see the bar too.
        server.getPlayerList().getPlayers().forEach(current.bar()::addPlayer);

        HandoffCountdown.Step step = current.countdown().tick();
        current.bar().setProgress(step.progress());
        current.bar().setName(barTitle(current.targetName(), step.secondsLeft()));
        if (step.announce()) {
            broadcast(server, Component.literal("Handoff to " + current.targetName() + " in " + step.secondsLeft() + "...")
                    .withStyle(ChatFormatting.GOLD));
        }
        if (step.fire()) {
            clear();
            broadcast(server, Component.literal("Handing hosting to " + current.targetName() + " now. Saving the world...")
                    .withStyle(ChatFormatting.GOLD));
            // Same path as the pause menu's "Save and Quit": the disconnect
            // hook turns it into the coordinated release.
            Minecraft minecraft = Minecraft.getInstance();
            minecraft.execute(() -> link.sharedworld.versioned.ClientCompat.disconnectFromWorld(minecraft));
        }
    }

    private static Component barTitle(String targetName, int secondsLeft) {
        return Component.literal("Handing hosting to " + targetName + " in " + secondsLeft + "s");
    }

    private static void clear() {
        Pending current = pending;
        pending = null;
        if (current != null) {
            current.bar().removeAllPlayers();
        }
    }

    private static void broadcast(MinecraftServer server, Component message) {
        server.getPlayerList().broadcastSystemMessage(message, false);
    }
}
