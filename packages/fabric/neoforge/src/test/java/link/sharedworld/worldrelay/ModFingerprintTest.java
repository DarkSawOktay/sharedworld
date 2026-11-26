package link.sharedworld.worldrelay;

import link.sharedworld.worldrelay.ModFingerprint.ModEntry;
import link.sharedworld.worldrelay.ModFingerprint.VersionMismatch;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModFingerprintTest {
    private static final List<ModEntry> HOST = List.of(
            new ModEntry("minecraft", "1.21.1"),
            new ModEntry("neoforge", "21.1.248"),
            new ModEntry("mekanism", "10.7.0"),
            new ModEntry("ae2", "19.0.0"));

    @Test
    void identicalListsInAnyOrderMatch() {
        List<ModEntry> guest = new ArrayList<>(HOST);
        java.util.Collections.reverse(guest);
        assertTrue(ModFingerprint.compare(HOST, guest, Set.of()).isEmpty());
        assertEquals(ModFingerprint.hash(HOST, Set.of()), ModFingerprint.hash(guest, Set.of()));
    }

    @Test
    void reportsMissingExtraAndVersionDifferences() {
        List<ModEntry> guest = List.of(
                new ModEntry("minecraft", "1.21.1"),
                new ModEntry("neoforge", "21.1.200"),
                new ModEntry("ae2", "19.0.0"),
                new ModEntry("oculus", "1.8.0"));
        ModFingerprint.Diff diff = ModFingerprint.compare(HOST, guest, Set.of());
        assertEquals(List.of(new ModEntry("mekanism", "10.7.0")), diff.missing());
        assertEquals(List.of(new ModEntry("oculus", "1.8.0")), diff.extra());
        assertEquals(List.of(new VersionMismatch("neoforge", "21.1.248", "21.1.200")), diff.versionMismatches());
        assertNotEquals(ModFingerprint.hash(HOST, Set.of()), ModFingerprint.hash(guest, Set.of()));
    }

    @Test
    void ignoredIdsAreSkippedOnBothSides() {
        List<ModEntry> guest = new ArrayList<>(HOST);
        guest.add(new ModEntry("oculus", "1.8.0"));
        assertTrue(ModFingerprint.compare(HOST, guest, Set.of("oculus")).isEmpty());
        assertEquals(ModFingerprint.hash(HOST, Set.of("oculus")), ModFingerprint.hash(guest, Set.of("oculus")));
    }

    @Test
    void describeCapsEachSection() {
        List<ModEntry> guest = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
            guest.add(new ModEntry("extra" + (char) ('a' + i), "1"));
        }
        guest.addAll(HOST);
        String text = ModFingerprint.describe(ModFingerprint.compare(HOST, guest, Set.of()), 10);
        assertTrue(text.startsWith("Extra on your side (remove these) (15):"), text);
        assertTrue(text.contains("  extraj 1"), text);
        assertTrue(!text.contains("extrak"), text);
        assertTrue(text.contains("... and 5 more"), text);
    }

    @Test
    void ignoreFileSkipsCommentsAndBlankLines() {
        assertEquals(Set.of("oculus", "xaerominimap"),
                ModFingerprint.parseIgnoreList(List.of("# header", "", "  oculus  ", "xaerominimap # minimap")));
    }
}
