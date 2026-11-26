package link.sharedworld.worldrelay;

import link.sharedworld.sync.LocalOnlyPaths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Local full copies of a shared world, taken by the departing host right
 * after its final release upload (server stopped, working copy == published
 * snapshot). The backend keeps snapshots too, but thins them out after an
 * hour and cannot pin one; these copies stay until rotated out.
 *
 * <p>Layout: {@code <root>/<worldId>/<yyyyMMdd-HHmmss>/} holds the world
 * files plus {@code worldrelay-backup.properties}; a copy in progress is named
 * {@code *.partial} and is never listed. {@code <root>/<worldId>/restore-pending}
 * names the backup to apply the next time this player hosts the world.
 *
 * <p>The copy runs on a background thread so the next host never waits for
 * it. Anything on this machine that writes the working copy calls
 * {@link #awaitPendingBackup} first.
 */
public final class WorldRelayBackups {
    private static final Logger LOGGER = LoggerFactory.getLogger("worldrelay-backups");
    public static final String METADATA_FILE = "worldrelay-backup.properties";
    static final String RESTORE_MARKER = "restore-pending";
    private static final String PARTIAL_SUFFIX = ".partial";
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final long AWAIT_TIMEOUT_MINUTES = 15;
    public static final int DEFAULT_KEEP = 3;

    private static volatile WorldRelayBackups instance;

    private final Path root;
    private final int keep;
    private final ExecutorService executor;
    private final Map<String, Future<?>> pending = new ConcurrentHashMap<>();

    public record Backup(String worldId, String name, Path directory, String worldName, String snapshotId, String createdAt) {
    }

    public WorldRelayBackups(Path root, int keep, ExecutorService executor) {
        this.root = root;
        this.keep = Math.max(1, keep);
        this.executor = executor;
    }

    /**
     * Creates the game-wide instance ({@code <gameDir>/worldrelay/backups}, rotation
     * from {@code <configDir>/worldrelay.properties}). Called once by the loader
     * entrypoint; until then (and in unit tests) every hook is a no-op.
     */
    public static synchronized void init(Path gameDir, Path configDir) {
        if (instance != null) {
            return;
        }
        int keep = readKeepSetting(configDir.resolve("worldrelay.properties"));
        instance = new WorldRelayBackups(gameDir.resolve("worldrelay").resolve("backups"), keep,
                Executors.newSingleThreadExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "worldrelay-backup");
                    thread.setDaemon(true);
                    return thread;
                }));
    }

    /** Test hook: swaps the game-wide instance (null to reset). */
    public static synchronized void setInstanceForTests(WorldRelayBackups replacement) {
        instance = replacement;
    }

    /** The game-wide instance, or null before {@link #init}. */
    public static WorldRelayBackups instance() {
        return instance;
    }

    /** Hook for every writer of a working copy: waits for this machine's queued backup of the world. */
    public static void awaitPendingBackupIfAny(String worldId) {
        WorldRelayBackups current = instance;
        if (current != null) {
            current.awaitPendingBackup(worldId);
        }
    }

    // ---------------------------------------------------------------- backup

    /** Queues a full copy of {@code worldDirectory}; returns immediately. */
    public void startBackup(String worldId, String worldName, String snapshotId, Path worldDirectory) {
        String name = LocalDateTime.now().format(STAMP);
        Future<?> future = this.executor.submit(() -> {
            try {
                Backup backup = createBackup(worldId, worldName, snapshotId, worldDirectory, name);
                LOGGER.info("WorldRelay backed up world {} to {}", worldId, backup.directory());
            } catch (IOException | RuntimeException exception) {
                LOGGER.error("WorldRelay could not back up world {}", worldId, exception);
            }
        });
        this.pending.put(worldId, future);
    }

    /** Synchronous core of {@link #startBackup}; also used by tests. */
    Backup createBackup(String worldId, String worldName, String snapshotId, Path worldDirectory, String name) throws IOException {
        Path worldRoot = this.root.resolve(worldId);
        Path partial = worldRoot.resolve(name + PARTIAL_SUFFIX);
        Path target = worldRoot.resolve(name);
        deleteRecursively(partial);
        copyWorld(worldDirectory, partial);
        Properties metadata = new Properties();
        metadata.setProperty("worldId", worldId);
        metadata.setProperty("worldName", worldName == null ? "" : worldName);
        metadata.setProperty("snapshotId", snapshotId == null ? "" : snapshotId);
        metadata.setProperty("createdAt", java.time.Instant.now().toString());
        try (OutputStream out = Files.newOutputStream(partial.resolve(METADATA_FILE))) {
            metadata.store(out, "WorldRelay backup");
        }
        deleteRecursively(target);
        Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE);
        prune(worldId);
        return readBackup(worldId, target).orElseThrow();
    }

    /** Blocks until a queued backup of this world is written (bounded wait). */
    public void awaitPendingBackup(String worldId) {
        Future<?> future = this.pending.get(worldId);
        if (future == null) {
            return;
        }
        try {
            future.get(AWAIT_TIMEOUT_MINUTES, TimeUnit.MINUTES);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        } catch (Exception exception) {
            LOGGER.warn("WorldRelay gave up waiting for the backup of {}", worldId, exception);
        } finally {
            this.pending.remove(worldId, future);
        }
    }

    public List<Backup> list(String worldId) {
        Path worldRoot = this.root.resolve(worldId);
        if (!Files.isDirectory(worldRoot)) {
            return List.of();
        }
        List<Backup> backups = new ArrayList<>();
        try (Stream<Path> children = Files.list(worldRoot)) {
            children.filter(Files::isDirectory)
                    .filter(dir -> !dir.getFileName().toString().endsWith(PARTIAL_SUFFIX))
                    .forEach(dir -> readBackup(worldId, dir).ifPresent(backups::add));
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
        backups.sort(Comparator.comparing(Backup::name).reversed());
        return backups;
    }

    public Optional<Backup> latest(String worldId) {
        return list(worldId).stream().findFirst();
    }

    private void prune(String worldId) throws IOException {
        // Copies cut short (game closed mid-copy) never became backups.
        try (Stream<Path> children = Files.list(this.root.resolve(worldId))) {
            for (Path stale : children.filter(dir -> dir.getFileName().toString().endsWith(PARTIAL_SUFFIX)).toList()) {
                deleteRecursively(stale);
            }
        }
        List<Backup> backups = list(worldId);
        for (int i = this.keep; i < backups.size(); i++) {
            deleteRecursively(backups.get(i).directory());
        }
    }

    // --------------------------------------------------------------- restore

    public void requestRestore(Backup backup) throws IOException {
        Path marker = this.root.resolve(backup.worldId()).resolve(RESTORE_MARKER);
        Files.createDirectories(marker.getParent());
        Files.writeString(marker, backup.name(), StandardCharsets.UTF_8);
    }

    public Optional<Backup> pendingRestore(String worldId) {
        Path marker = this.root.resolve(worldId).resolve(RESTORE_MARKER);
        if (!Files.exists(marker)) {
            return Optional.empty();
        }
        try {
            String name = Files.readString(marker, StandardCharsets.UTF_8).trim();
            return readBackup(worldId, this.root.resolve(worldId).resolve(name));
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    public boolean cancelRestore(String worldId) throws IOException {
        return Files.deleteIfExists(this.root.resolve(worldId).resolve(RESTORE_MARKER));
    }

    /**
     * If a restore is pending for this world, replaces the working copy's
     * world files with the backup (local-only caches are kept) and clears the
     * marker. Returns the applied backup. The caller then publishes the
     * working copy as a new snapshot.
     */
    public Optional<Backup> applyPendingRestore(String worldId, Path workingCopy) throws IOException {
        awaitPendingBackup(worldId);
        Optional<Backup> backup = pendingRestore(worldId);
        if (backup.isEmpty()) {
            cancelRestore(worldId); // marker pointing at a rotated-out backup
            return Optional.empty();
        }
        Files.createDirectories(workingCopy);
        clearWorldFiles(workingCopy);
        copyWorld(backup.get().directory(), workingCopy);
        Files.deleteIfExists(workingCopy.resolve(METADATA_FILE));
        cancelRestore(worldId);
        LOGGER.info("WorldRelay restored world {} from backup {}", worldId, backup.get().name());
        return backup;
    }

    // --------------------------------------------------------------- helpers

    private Optional<Backup> readBackup(String worldId, Path directory) {
        Path metadataFile = directory.resolve(METADATA_FILE);
        if (!Files.isRegularFile(metadataFile)) {
            return Optional.empty();
        }
        Properties metadata = new Properties();
        try (InputStream in = Files.newInputStream(metadataFile)) {
            metadata.load(in);
        } catch (IOException exception) {
            return Optional.empty();
        }
        return Optional.of(new Backup(worldId, directory.getFileName().toString(), directory,
                metadata.getProperty("worldName", ""), metadata.getProperty("snapshotId", ""),
                metadata.getProperty("createdAt", "")));
    }

    /** Copies every world file except machine-local caches and the session lock. */
    private static void copyWorld(Path source, Path target) throws IOException {
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (!dir.equals(source) && LocalOnlyPaths.isLocalOnly(source, dir)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                Files.createDirectories(target.resolve(source.relativize(dir).toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (!skipFile(source, file)) {
                    Files.copy(file, target.resolve(source.relativize(file).toString()),
                            StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /** Deletes the working copy's world files, keeping machine-local caches. */
    private static void clearWorldFiles(Path workingCopy) throws IOException {
        Files.walkFileTree(workingCopy, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                return !dir.equals(workingCopy) && LocalOnlyPaths.isLocalOnly(workingCopy, dir)
                        ? FileVisitResult.SKIP_SUBTREE
                        : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (!LocalOnlyPaths.isLocalOnly(workingCopy, file)) {
                    Files.delete(file);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exception) throws IOException {
                if (!dir.equals(workingCopy)) {
                    try (Stream<Path> children = Files.list(dir)) {
                        if (children.findAny().isEmpty()) {
                            Files.delete(dir);
                        }
                    }
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static boolean skipFile(Path worldRoot, Path file) {
        return LocalOnlyPaths.isLocalOnly(worldRoot, file)
                || file.getFileName().toString().equals("session.lock");
    }

    static void deleteRecursively(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(path)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }

    static int readKeepSetting(Path propertiesFile) {
        Properties properties = new Properties();
        try {
            if (!Files.exists(propertiesFile)) {
                Files.createDirectories(propertiesFile.getParent());
                Files.writeString(propertiesFile, """
                        # WorldRelay settings
                        # Number of local world backups kept per world (taken at each host handoff).
                        backupsToKeep=%d
                        """.formatted(DEFAULT_KEEP), StandardCharsets.UTF_8);
            }
            try (InputStream in = Files.newInputStream(propertiesFile)) {
                properties.load(in);
            }
            return Math.max(1, Integer.parseInt(properties.getProperty("backupsToKeep", String.valueOf(DEFAULT_KEEP)).trim()));
        } catch (IOException | NumberFormatException exception) {
            LOGGER.warn("WorldRelay could not read {}; keeping {} backups", propertiesFile, DEFAULT_KEEP, exception);
            return DEFAULT_KEEP;
        }
    }
}
