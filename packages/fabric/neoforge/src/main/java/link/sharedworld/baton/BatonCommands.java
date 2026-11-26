package link.sharedworld.baton;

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
 * Client-side {@code /baton} commands: they act on this computer's backups of
 * the shared world the player is currently in, whether hosting or not.
 */
public final class BatonCommands {
    private BatonCommands() {
    }

    public static void registerClient(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("baton")
                .then(Commands.literal("backups").executes(BatonCommands::listBackups))
                .then(Commands.literal("restore")
                        .executes(BatonCommands::describeRestore)
                        .then(Commands.literal("confirm").executes(BatonCommands::confirmRestore))
                        .then(Commands.literal("cancel").executes(BatonCommands::cancelRestore))));
    }

    private static int listBackups(CommandContext<CommandSourceStack> context) {
        Optional<SharedWorldPlaySessionTracker.ActiveWorldSession> session = currentWorld(context);
        BatonBackups backups = BatonBackups.instance();
        if (session.isEmpty() || backups == null) {
            return 0;
        }
        List<BatonBackups.Backup> list = backups.list(session.get().worldId());
        if (list.isEmpty()) {
            context.getSource().sendSuccess(() -> Component.literal(
                    "No local backup of this world yet. One is taken each time you hand off hosting."), false);
            return 1;
        }
        context.getSource().sendSuccess(() -> Component.literal("Local backups of " + session.get().worldName() + " (newest first):")
                .withStyle(ChatFormatting.GOLD), false);
        for (BatonBackups.Backup backup : list) {
            context.getSource().sendSuccess(() -> Component.literal("  " + backup.name() + "  (" + backup.createdAt() + ")"), false);
        }
        return list.size();
    }

    private static int describeRestore(CommandContext<CommandSourceStack> context) {
        Optional<SharedWorldPlaySessionTracker.ActiveWorldSession> session = currentWorld(context);
        BatonBackups backups = BatonBackups.instance();
        if (session.isEmpty() || backups == null) {
            return 0;
        }
        Optional<BatonBackups.Backup> pending = backups.pendingRestore(session.get().worldId());
        if (pending.isPresent()) {
            context.getSource().sendSuccess(() -> Component.literal("Backup " + pending.get().name()
                    + " will be restored the next time you host this world. Cancel with /baton restore cancel."), false);
            return 1;
        }
        Optional<BatonBackups.Backup> latest = backups.latest(session.get().worldId());
        if (latest.isEmpty()) {
            context.getSource().sendFailure(Component.literal("No local backup of this world on this computer."));
            return 0;
        }
        context.getSource().sendSuccess(() -> Component.literal("Latest backup: " + latest.get().name()
                + " (" + latest.get().createdAt() + "). Everything played since then will be lost. "
                + "Run /baton restore confirm to restore it the next time you host this world.")
                .withStyle(ChatFormatting.YELLOW), false);
        return 1;
    }

    private static int confirmRestore(CommandContext<CommandSourceStack> context) {
        Optional<SharedWorldPlaySessionTracker.ActiveWorldSession> session = currentWorld(context);
        BatonBackups backups = BatonBackups.instance();
        if (session.isEmpty() || backups == null) {
            return 0;
        }
        Optional<BatonBackups.Backup> latest = backups.latest(session.get().worldId());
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
        BatonBackups backups = BatonBackups.instance();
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
