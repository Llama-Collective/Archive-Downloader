package com.andrews.archivedownloader.util;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Extracts untrusted world archives with one budget shared by every level of nesting. */
final class WorldArchiveExtractor {
    static final Limits DEFAULT_LIMITS = new Limits(1_000_000_000L, 512L * 1024 * 1024, 20_000, 4);

    record Limits(long totalBytes, long entryBytes, int entries, int depth) {
        Limits {
            if (totalBytes < 0 || entryBytes < 0 || entries < 0 || depth < 0) {
                throw new IllegalArgumentException("Archive limits must not be negative");
            }
        }
    }

    record Result(Path primaryWorldDir, List<String> worldNames) {}
    private record WorldTarget(String root, Path dir) {}

    private WorldArchiveExtractor() {}

    static Result extract(byte[] bytes, Path saves, String defaultWorldName) throws IOException {
        return extract(bytes, saves, defaultWorldName, DEFAULT_LIMITS);
    }

    static Result extract(byte[] bytes, Path saves, String defaultWorldName, Limits limits) throws IOException {
        validatePath(defaultWorldName);
        if (defaultWorldName.contains("/") || defaultWorldName.contains("\\")) {
            throw new IOException("Invalid world directory name");
        }
        Budget budget = new Budget(limits);
        // Include the initial temporary ZIP in the disk-write budget as well.
        budget.charge(bytes.length);
        Files.createDirectories(saves);
        Path staging = Files.createTempDirectory(saves, ".archive-extract-");
        List<Path> published = new ArrayList<>();
        try {
            Path archives = Files.createDirectory(staging.resolve("archives"));
            Path worlds = Files.createDirectory(staging.resolve("worlds"));
            Path input = archives.resolve("input.zip");
            Files.write(input, bytes, StandardOpenOption.CREATE_NEW);
            List<Path> extracted = new ArrayList<>();
            extractZip(input, archives, worlds, defaultWorldName, budget, extracted, 0);
            if (extracted.isEmpty()) {
                throw new IOException("No world (level.dat) found in archive");
            }
            for (Path world : extracted) {
                published.add(moveToUniqueDirectory(world, saves));
            }
            deleteTree(staging);
            return new Result(published.get(0), published.stream()
                    .map(path -> path.getFileName().toString()).toList());
        } catch (IOException | RuntimeException failure) {
            cleanup(staging, failure);
            for (Path world : published) {
                cleanup(world, failure);
            }
            throw failure;
        }
    }

    private static void extractZip(Path input, Path archives, Path worlds, String defaultName,
            Budget budget, List<Path> extracted, int depth) throws IOException {
        try (ZipFile zip = new ZipFile(input.toFile())) {
            // Count directories and ignored entries too, before creating any world directories.
            budget.countEntries(zip.size());
            LinkedHashSet<String> roots = new LinkedHashSet<>();
            long declaredBytes = 0;
            var scan = zip.entries();
            while (scan.hasMoreElements()) {
                ZipEntry entry = scan.nextElement();
                String name = validatePath(entry.getName());
                if (entry.isDirectory() || shouldIgnore(name)) {
                    continue;
                }
                long size = entry.getSize();
                if (size > budget.limits.entryBytes()) {
                    throw new IOException("Archive entry exceeds allowed size");
                }
                if (size >= 0) {
                    // Metadata is an early rejection only; actual bytes are checked while copying.
                    if (size > budget.remaining() - declaredBytes) {
                        throw new IOException("Archive is too large to extract");
                    }
                    declaredBytes += size;
                }
                if (name.equals("level.dat") || name.endsWith("/level.dat")) {
                    roots.add(name.contains("/") ? name.substring(0, name.lastIndexOf('/')) : "");
                }
            }
            if (roots.isEmpty()) {
                if (depth == 0) {
                    throw new IOException("No world (level.dat) found in archive");
                }
                return;
            }
            List<WorldTarget> targets = new ArrayList<>();
            for (String root : roots) {
                String name = root.isEmpty() ? defaultName : root.substring(root.lastIndexOf('/') + 1);
                Path world = createUniqueDirectory(worlds, name, budget);
                targets.add(new WorldTarget(root, world));
                extracted.add(world);
            }
            // A world nested inside another world must receive its own files.
            targets.sort(Comparator.comparingInt((WorldTarget target) -> target.root().length()).reversed());
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = validatePath(entry.getName());
                if (entry.isDirectory() || shouldIgnore(name)) {
                    continue;
                }
                if (name.toLowerCase(Locale.ROOT).endsWith(".zip")) {
                    // Reject before inflating or writing a ZIP that cannot be recursed into.
                    if (depth >= budget.limits.depth()) {
                        throw new IOException("Archive nesting too deep");
                    }
                    Path nested = Files.createTempFile(archives, "nested-", ".zip");
                    try {
                        try (OutputStream output = Files.newOutputStream(nested)) {
                            copyEntry(zip, entry, output, budget);
                        }
                        String nestedName = name.substring(name.lastIndexOf('/') + 1);
                        nestedName = nestedName.substring(0, nestedName.length() - 4);
                        extractZip(nested, archives, worlds, nestedName.isEmpty() ? "world" : nestedName,
                                budget, extracted, depth + 1);
                    } finally {
                        Files.deleteIfExists(nested);
                    }
                    continue;
                }
                for (WorldTarget target : targets) {
                    if (!target.root().isEmpty() && !name.startsWith(target.root() + "/")) {
                        continue;
                    }
                    String relative = target.root().isEmpty() ? name : name.substring(target.root().length() + 1);
                    Path destination = target.dir().resolve(relative).normalize();
                    if (!destination.startsWith(target.dir()) || destination.equals(target.dir())) {
                        throw new IOException("Archive entry escapes world directory");
                    }
                    createParentDirectories(target.dir(), destination.getParent(), budget);
                    // Refuse aliases/duplicate entries instead of overwriting earlier output.
                    try (OutputStream output = Files.newOutputStream(destination,
                            StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                        copyEntry(zip, entry, output, budget);
                    }
                    break;
                }
            }
        }
    }

    private static void copyEntry(ZipFile zip, ZipEntry entry, OutputStream output, Budget budget) throws IOException {
        byte[] buffer = new byte[8192];
        long written = 0;
        CRC32 crc = new CRC32();
        try (var input = zip.getInputStream(entry)) {
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (count > budget.limits.entryBytes() - written) {
                    throw new IOException("Archive entry exceeds allowed size");
                }
                // Charge every chunk BEFORE writing, including nested ZIP payloads. Never refund
                // bytes when temporary files are deleted: the disk has already been written.
                budget.charge(count);
                output.write(buffer, 0, count);
                written += count;
                crc.update(buffer, 0, count);
            }
        }
        if ((entry.getSize() >= 0 && written != entry.getSize())
                || (entry.getCrc() >= 0 && crc.getValue() != entry.getCrc())) {
            throw new IOException("Archive entry size or checksum is invalid");
        }
    }

    private static String validatePath(String raw) throws IOException {
        String name = raw.replace('\\', '/');
        // Bound directory amplification as well as blocking absolute paths and traversal.
        if (name.isEmpty() || name.startsWith("/") || name.contains(":") || name.length() > 4096
                || name.chars().anyMatch(c -> c < 32 || c == 127)) {
            throw new IOException("Unsafe archive path");
        }
        String[] parts = name.split("/");
        if (parts.length > 64) {
            throw new IOException("Archive path is too deep");
        }
        for (String part : parts) {
            // Windows can alias trailing dots/spaces to a different directory name.
            if (part.isEmpty() || part.endsWith(".") || part.endsWith(" ")) {
                throw new IOException("Unsafe archive path");
            }
        }
        return name;
    }

    private static boolean shouldIgnore(String name) {
        return name.startsWith("__MACOSX/") || name.equals("__MACOSX") || name.contains("/__MACOSX/");
    }

    private static Path createUniqueDirectory(Path base, String name, Budget budget) throws IOException {
        for (int suffix = 0; ; suffix++) {
            Path candidate = base.resolve(suffix == 0 ? name : name + "_" + suffix);
            try {
                budget.checkDirectory();
                Files.createDirectory(candidate);
                budget.directories++;
                return candidate;
            } catch (FileAlreadyExistsException ignored) {
                // Includes symlinks; never use an existing world directory as extraction output.
            }
        }
    }

    private static void createParentDirectories(Path root, Path parent, Budget budget) throws IOException {
        Path directory = root;
        for (Path component : root.relativize(parent)) {
            directory = directory.resolve(component);
            if (Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            budget.checkDirectory();
            Files.createDirectory(directory);
            budget.directories++;
        }
    }

    private static Path moveToUniqueDirectory(Path world, Path saves) throws IOException {
        String name = world.getFileName().toString();
        for (int suffix = 0; ; suffix++) {
            Path destination = saves.resolve(suffix == 0 ? name : name + "_" + suffix);
            if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            try {
                return Files.move(world, destination);
            } catch (FileAlreadyExistsException ignored) {
                // Another extraction may have claimed the name since the existence check.
            }
        }
    }

    private static void cleanup(Path path, Exception failure) {
        try {
            deleteTree(path);
        } catch (IOException cleanupFailure) {
            failure.addSuppressed(cleanupFailure);
        }
    }

    private static void deleteTree(Path root) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException failure) throws IOException {
                if (failure != null) {
                    throw failure;
                }
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static final class Budget {
        final Limits limits;
        long bytes;
        int entries;
        int directories;

        Budget(Limits limits) {
            this.limits = limits;
        }

        long remaining() {
            return limits.totalBytes() - bytes;
        }

        void charge(long count) throws IOException {
            if (count < 0 || count > remaining()) {
                throw new IOException("Archive is too large to extract");
            }
            bytes += count;
        }

        void countEntries(int count) throws IOException {
            if (count > limits.entries() - entries) {
                throw new IOException("Archive has too many entries to extract");
            }
            entries += count;
        }

        void checkDirectory() throws IOException {
            if (directories >= limits.entries()) {
                throw new IOException("Archive has too many directories to extract");
            }
        }
    }
}
