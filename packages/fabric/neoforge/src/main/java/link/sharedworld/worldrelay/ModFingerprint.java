package link.sharedworld.worldrelay;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Pure modpack comparison: which mods a guest is missing, has in excess, or
 * runs at a different version than the host. No loader dependency, so it is
 * unit-testable; {@link WorldRelayModCheck} feeds it the live mod lists.
 */
public final class ModFingerprint {
    private ModFingerprint() {
    }

    public record ModEntry(String id, String version) {
    }

    public record VersionMismatch(String id, String hostVersion, String guestVersion) {
    }

    /** Differences seen from the guest's side: "missing" means the host has it and the guest does not. */
    public record Diff(List<ModEntry> missing, List<ModEntry> extra, List<VersionMismatch> versionMismatches) {
        public boolean isEmpty() {
            return missing.isEmpty() && extra.isEmpty() && versionMismatches.isEmpty();
        }
    }

    public static Diff compare(Collection<ModEntry> hostMods, Collection<ModEntry> guestMods, Set<String> ignoredIds) {
        Map<String, String> host = index(hostMods, ignoredIds);
        Map<String, String> guest = index(guestMods, ignoredIds);
        List<ModEntry> missing = new ArrayList<>();
        List<ModEntry> extra = new ArrayList<>();
        List<VersionMismatch> mismatches = new ArrayList<>();
        for (Map.Entry<String, String> entry : host.entrySet()) {
            String guestVersion = guest.get(entry.getKey());
            if (guestVersion == null) {
                missing.add(new ModEntry(entry.getKey(), entry.getValue()));
            } else if (!guestVersion.equals(entry.getValue())) {
                mismatches.add(new VersionMismatch(entry.getKey(), entry.getValue(), guestVersion));
            }
        }
        for (Map.Entry<String, String> entry : guest.entrySet()) {
            if (!host.containsKey(entry.getKey())) {
                extra.add(new ModEntry(entry.getKey(), entry.getValue()));
            }
        }
        return new Diff(List.copyOf(missing), List.copyOf(extra), List.copyOf(mismatches));
    }

    /** SHA-256 over the sorted "id@version" lines, ignored ids excluded. */
    public static String hash(Collection<ModEntry> mods, Set<String> ignoredIds) {
        StringBuilder canonical = new StringBuilder();
        index(mods, ignoredIds).forEach((id, version) -> canonical.append(id).append('@').append(version).append('\n'));
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    /**
     * Human-readable report. {@code maxPerSection} caps each section (the
     * disconnect screen has little room); 0 or less means no cap.
     */
    public static String describe(Diff diff, int maxPerSection) {
        StringBuilder out = new StringBuilder();
        section(out, "Missing on your side (install these)", diff.missing(), maxPerSection,
                mod -> mod.id() + " " + mod.version());
        section(out, "Extra on your side (remove these)", diff.extra(), maxPerSection,
                mod -> mod.id() + " " + mod.version());
        section(out, "Different version (host -> yours)", diff.versionMismatches(), maxPerSection,
                mismatch -> mismatch.id() + " " + mismatch.hostVersion() + " -> " + mismatch.guestVersion());
        return out.toString().stripTrailing();
    }

    private static <T> void section(StringBuilder out, String title, List<T> items, int max, java.util.function.Function<T, String> line) {
        if (items.isEmpty()) {
            return;
        }
        out.append(title).append(" (").append(items.size()).append("):\n");
        int shown = max > 0 ? Math.min(max, items.size()) : items.size();
        for (int i = 0; i < shown; i++) {
            out.append("  ").append(line.apply(items.get(i))).append('\n');
        }
        if (shown < items.size()) {
            out.append("  ... and ").append(items.size() - shown).append(" more\n");
        }
        out.append('\n');
    }

    /** Parses the ignore file: one mod id per line, '#' starts a comment. */
    public static Set<String> parseIgnoreList(List<String> lines) {
        java.util.TreeSet<String> ids = new java.util.TreeSet<>();
        for (String raw : lines) {
            int hash = raw.indexOf('#');
            String id = (hash >= 0 ? raw.substring(0, hash) : raw).trim();
            if (!id.isEmpty()) {
                ids.add(id);
            }
        }
        return ids;
    }

    private static Map<String, String> index(Collection<ModEntry> mods, Set<String> ignoredIds) {
        Map<String, String> sorted = new TreeMap<>();
        mods.stream()
                .filter(mod -> !ignoredIds.contains(mod.id()))
                .sorted(Comparator.comparing(ModEntry::id))
                .forEach(mod -> sorted.putIfAbsent(mod.id(), mod.version()));
        return new LinkedHashMap<>(sorted);
    }
}
