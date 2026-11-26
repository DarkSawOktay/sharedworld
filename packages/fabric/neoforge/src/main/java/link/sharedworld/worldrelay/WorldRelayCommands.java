package link.sharedworld.worldrelay;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.CommandContext;
import link.sharedworld.SharedWorldClient;
import link.sharedworld.SharedWorldPlaySessionTracker;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * Client-side {@code /worldrelay} commands: they act on this computer's backups of
 * the shared world the player is currently in, whether hosting or not.
 */
public final class WorldRelayCommands {
    private WorldRelayCommands() {
    }

    public static void registerClient(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("worldrelay")
                .then(Commands.literal("backups").executes(WorldRelayCommands::listBackups))
                .then(Commands.literal("restore")
                        .executes(WorldRelayCommands::describeRestore)
                        .then(Commands.literal("confirm").executes(WorldRelayCommands::confirmRestore))
                        .then(Commands.literal("cancel").executes(WorldRelayCommands::cancelRestore))));
    }

    private static int listBackups(CommandContext<CommandSourceStack> context) {
        Optional<SharedWorldPlaySessionTracker.ActiveWorldSession> session = currentWorld(context);
        WorldRelayBackups backups = WorldRelayBackups.instance();
        if (session.isEmpty() || backups == null) {
            return 0;
        }
        List<WorldRelayBackups.Backup> list = backups.list(session.get().worldId());
        if (list.isEmpty()) {
            context.getSource().sendSuccess(() -> Component.literal(
                    "No local backup of this world yet. One is taken each time you hand off hosting."), false);
            return 1;
        }
        context.getSource().sendSuccess(() -> Component.literal("Local backups of " + session.get().worldName() + " (newest first):")
                .withStyle(ChatFormatting.GOLD), false);
        for (WorldRelayBackups.Backup backup : list) {
            context.getSource().sendSuccess(() -> Component.literal("  " + backup.name() + "  (" + backup.createdAt() + ")"), false);
        }
        return list.size();
    }

    private static int describeRestore(CommandContext<CommandSourceStack> context) {
        Optional<SharedWorldPlaySessionTracker.ActiveWorldSession> session = currentWorld(context);
        WorldRelayBackups backups = WorldRelayBackups.instance();
        if (session.isEmpty() || backups == null) {
            return 0;
        }
        Optional<WorldRelayBackups.Backup> pending = backups.pendingRestore(session.get().worldId());
        if (pending.isPresent()) {
            context.getSource().sendSuccess(() -> Component.literal("Backup " + pending.get().name()
                    + " will be restored the next time you host this world. Cancel with /worldrelay restore cancel."), false);
            return 1;
        }
        Optional<WorldRelayBackups.Backup> latest = backups.latest(session.get().worldId());
        if (latest.isEmpty()) {
            context.getSource().sendFailure(Component.literal("No local backup of this world on this computer."));
            return 0;
        }
        context.getSource().sendSuccess(() -> Component.literal("Latest backup: " + latest.get().name()
                + " (" + latest.get().createdAt() + "). Everything played since then will be lost. "
                + "Run /worldrelay restore confirm to restore it the next time you host this world.")
                .withStyle(ChatFormatting.YELLOW), false);
        return 1;
    }

    private static int confirmRestore(CommandContext<CommandSourceStack> context) {
        Optional<SharedWorldPlaySessionTracker.ActiveWorldSession> session = currentWorld(context);
        WorldRelayBackups backups = WorldRelayBackups.instance();
        if (session.isEmpty() || backups == null) {
            return 0;
        }
        Optional<WorldRelayBackups.Backup> latest = backups.latest(session.get().worldId());
        if (latest.isEmpty()) {
            context.getSource().sendFailure(Component.literal("No local backup of this world on this computer."));
            return 0;
        }
        try {
            backups.requestRestore(latest.get());
        } catch (IOException exception) {
            context.getSource().sendFailure(Component.literal("Could not schedule the restore: " + exception.getMessage()));
            return 0;
        }
        context.getSource().sendSuccess(() -> Component.literal("Backup " + latest.get().name()
                + " will be restored the next time you host this world: leave it, and host it again once nobody else is hosting.")
                .withStyle(ChatFormatting.GREEN), false);
        return 1;
    }

    private static int cancelRestore(CommandContext<CommandSourceStack> context) {
        Optional<SharedWorldPlaySessionTracker.ActiveWorldSession> session = currentWorld(context);
        WorldRelayBackups backups = WorldRelayBackups.instance();
        if (session.isEmpty() || backups == null) {
            return 0;
        }
        try {
            boolean cancelled = backups.cancelRestore(session.get().worldId());
            context.getSource().sendSuccess(() -> Component.literal(cancelled ? "Restore cancelled." : "No restore was scheduled."), false);
            return 1;
        } catch (IOException exception) {
            context.getSource().sendFailure(Component.literal("Could not cancel the restore: " + exception.getMessage()));
            return 0;
        }
    }

    private static Optional<SharedWorldPlaySessionTracker.ActiveWorldSession> currentWorld(CommandContext<CommandSourceStack> context) {
        SharedWorldPlaySessionTracker.ActiveWorldSession session = SharedWorldClient.playSessionTracker().currentSession();
        if (session == null || session.worldId() == null) {
            context.getSource().sendFailure(Component.literal("You are not in a shared world."));
            return Optional.empty();
        }
        return Optional.of(session);
    }
}
