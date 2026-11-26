package link.sharedworld.worldrelay;

import link.sharedworld.worldrelay.ModFingerprint.ModEntry;
import link.sharedworld.host.SharedWorldServerIdentity;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.network.protocol.configuration.ServerConfigurationPacketListener;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ConfigurationTask;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModList;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.network.configuration.ICustomConfigurationTask;
import net.neoforged.neoforge.network.event.RegisterConfigurationTasksEvent;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.neoforged.neoforge.server.ServerLifecycleHooks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Refuses a guest whose modpack differs from the host's. Runs as a NeoForge
 * configuration task on the host's integrated server, before the guest
 * enters the world:
 * <ol>
 *   <li>host sends its mod list and its ignore list;</li>
 *   <li>guest compares, writes the full difference to
 *       {@code worldrelay/mod-differences.txt} (if any) and replies with its
 *       fingerprint plus a capped summary;</li>
 *   <li>host compares fingerprints and either lets the guest in or
 *       disconnects it with that summary.</li>
 * </ol>
 * The channel is optional so WorldRelay never blocks joining unrelated servers;
 * a guest without WorldRelay is refused by the task itself.
 */
public final class WorldRelayModCheck {
    private static final Logger LOGGER = LoggerFactory.getLogger("worldrelay-modcheck");
    public static final String DISCONNECT_KEY = "worldrelay.modcheck.mismatch";
    private static final String DISCONNECT_FALLBACK =
            "WorldRelay: your modpack does not match the host's.\n\n%s\n\nThe full list is in worldrelay/mod-differences.txt.";
    private static final String MISSING_WORLDRELAY_KEY = "worldrelay.modcheck.missing_worldrelay";
    private static final String MISSING_WORLDRELAY_FALLBACK = "This world is hosted with WorldRelay: install the WorldRelay mod to join.";
    static final String IGNORE_FILE = "worldrelay-mod-ignores.txt";
    private static final int MAX_LINES_PER_SECTION = 10;
    private static final int MAX_SUMMARY_CHARS = 8192;

    private WorldRelayModCheck() {
    }

    public static void register(IEventBus modBus) {
        modBus.addListener(WorldRelayModCheck::onRegisterPayloads);
        modBus.addListener(WorldRelayModCheck::onRegisterTasks);
    }

    // ------------------------------------------------------------ payloads

    public record HostModsPayload(List<ModEntry> mods, List<String> ignoredIds) implements CustomPacketPayload {
        public static final Type<HostModsPayload> TYPE =
                new Type<>(ResourceLocation.fromNamespaceAndPath("worldrelay", "host_mods"));
        public static final StreamCodec<FriendlyByteBuf, HostModsPayload> CODEC = StreamCodec.of(
                (buf, payload) -> {
                    writeMods(buf, payload.mods());
                    buf.writeVarInt(payload.ignoredIds().size());
                    payload.ignoredIds().forEach(buf::writeUtf);
                },
                buf -> {
                    List<ModEntry> mods = readMods(buf);
                    int count = buf.readVarInt();
                    List<String> ignored = new ArrayList<>(count);
                    for (int i = 0; i < count; i++) {
                        ignored.add(buf.readUtf());
                    }
                    return new HostModsPayload(mods, ignored);
                });

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /**
     * The guest's answer: its fingerprint (computed with the host's ignore
     * list) and a capped summary of the differences. The full list is never
     * sent back: serverbound custom payloads are capped at 32767 bytes and a
     * 500-mod pack would overflow it.
     */
    public record GuestVerdictPayload(String fingerprint, String summary) implements CustomPacketPayload {
        public static final Type<GuestVerdictPayload> TYPE =
                new Type<>(ResourceLocation.fromNamespaceAndPath("worldrelay", "guest_verdict"));
        public static final StreamCodec<FriendlyByteBuf, GuestVerdictPayload> CODEC = StreamCodec.of(
                (buf, payload) -> {
                    buf.writeUtf(payload.fingerprint());
                    buf.writeUtf(payload.summary(), MAX_SUMMARY_CHARS);
                },
                buf -> new GuestVerdictPayload(buf.readUtf(), buf.readUtf(MAX_SUMMARY_CHARS)));

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    private static void writeMods(FriendlyByteBuf buf, List<ModEntry> mods) {
        buf.writeVarInt(mods.size());
        for (ModEntry mod : mods) {
            buf.writeUtf(mod.id());
            buf.writeUtf(mod.version());
        }
    }

    private static List<ModEntry> readMods(FriendlyByteBuf buf) {
        int count = buf.readVarInt();
        List<ModEntry> mods = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            mods.add(new ModEntry(buf.readUtf(), buf.readUtf()));
        }
        return mods;
    }

    private static void onRegisterPayloads(RegisterPayloadHandlersEvent event) {
        event.registrar("1")
                .optional()
                .configurationToClient(HostModsPayload.TYPE, HostModsPayload.CODEC, WorldRelayModCheck::onHostMods)
                .configurationToServer(GuestVerdictPayload.TYPE, GuestVerdictPayload.CODEC, WorldRelayModCheck::onGuestVerdict);
    }

    // ------------------------------------------------------- host (server)

    private static void onRegisterTasks(RegisterConfigurationTasksEvent event) {
        ServerConfigurationPacketListener listener = event.getListener();
        if (listener.getConnection().isMemoryConnection()) {
            return; // the host's own client
        }
        MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
        if (server == null || !SharedWorldServerIdentity.isManagedWorldServer(server)) {
            return; // a plain LAN world, not a WorldRelay/SharedWorld one
        }
        event.register(new ModCheckTask(listener));
    }

    private record ModCheckTask(ServerConfigurationPacketListener listener) implements ICustomConfigurationTask {
        static final ConfigurationTask.Type TYPE = new ConfigurationTask.Type(ResourceLocation.fromNamespaceAndPath("worldrelay", "mod_check"));

        @Override
        public void run(Consumer<CustomPacketPayload> sender) {
            if (!this.listener.hasChannel(HostModsPayload.TYPE)) {
                this.listener.disconnect(Component.translatableWithFallback(MISSING_WORLDRELAY_KEY, MISSING_WORLDRELAY_FALLBACK));
                return;
            }
            sender.accept(new HostModsPayload(currentMods(), List.copyOf(loadIgnoredIds())));
        }

        @Override
        public Type type() {
            return TYPE;
        }
    }

    private static void onGuestVerdict(GuestVerdictPayload payload, IPayloadContext context) {
        String hostFingerprint = ModFingerprint.hash(currentMods(), loadIgnoredIds());
        if (hostFingerprint.equals(payload.fingerprint())) {
            context.finishCurrentTask(ModCheckTask.TYPE);
            return;
        }
        String summary = payload.summary().isBlank()
                ? "The mod lists differ (fingerprints " + hostFingerprint + " vs " + payload.fingerprint() + ")."
                : payload.summary();
        LOGGER.warn("WorldRelay refused a guest with a different modpack:\n{}", summary);
        context.disconnect(Component.translatableWithFallback(
                DISCONNECT_KEY,
                DISCONNECT_FALLBACK,
                Component.literal(summary)));
    }

    // ------------------------------------------------------- guest (client)

    private static void onHostMods(HostModsPayload payload, IPayloadContext context) {
        List<ModEntry> mine = currentMods();
        Set<String> ignored = Set.copyOf(payload.ignoredIds());
        ModFingerprint.Diff diff = ModFingerprint.compare(payload.mods(), mine, ignored);
        String myFingerprint = ModFingerprint.hash(mine, ignored);
        String summary = "";
        if (!diff.isEmpty()) {
            writeDifferenceReport(diff, ModFingerprint.hash(payload.mods(), ignored), myFingerprint);
            summary = ModFingerprint.describe(diff, MAX_LINES_PER_SECTION);
            if (summary.length() > MAX_SUMMARY_CHARS) {
                summary = summary.substring(0, MAX_SUMMARY_CHARS - 5) + "\n...";
            }
        }
        context.reply(new GuestVerdictPayload(myFingerprint, summary));
    }

    private static void writeDifferenceReport(ModFingerprint.Diff diff, String hostHash, String guestHash) {
        Path report = FMLPaths.GAMEDIR.get().resolve("worldrelay").resolve("mod-differences.txt");
        try {
            Files.createDirectories(report.getParent());
            Files.writeString(report, "WorldRelay: differences between the host's modpack and yours\n"
                    + "Host fingerprint: " + hostHash + "\n"
                    + "Your fingerprint: " + guestHash + "\n\n"
                    + ModFingerprint.describe(diff, 0) + "\n", StandardCharsets.UTF_8);
        } catch (IOException exception) {
            LOGGER.warn("WorldRelay could not write {}", report, exception);
        }
    }

    // --------------------------------------------------------------- shared

    static List<ModEntry> currentMods() {
        return ModList.get().getMods().stream()
                .map(info -> new ModEntry(info.getModId(), info.getVersion().toString()))
                .toList();
    }

    /** Mod ids both sides skip (shaders, minimaps...). Created with a commented header on first use. */
    static Set<String> loadIgnoredIds() {
        Path file = FMLPaths.CONFIGDIR.get().resolve(IGNORE_FILE);
        try {
            if (!Files.exists(file)) {
                Files.writeString(file, """
                        # WorldRelay: mod ids ignored by the host/guest modpack check.
                        # One mod id per line. Only the HOST's list is used.
                        # Example: oculus
                        """, StandardCharsets.UTF_8);
            }
            return ModFingerprint.parseIgnoreList(Files.readAllLines(file, StandardCharsets.UTF_8));
        } catch (IOException exception) {
            LOGGER.warn("WorldRelay could not read {}; ignoring nothing", file, exception);
            return Set.of();
        }
    }
}
