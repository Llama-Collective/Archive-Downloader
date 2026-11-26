package com.andrews.archivedownloader.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class WorldArchiveExtractorTest {
    @TempDir Path temp;
    private static final WorldArchiveExtractor.Limits LIMITS =
            new WorldArchiveExtractor.Limits(1_000_000, 100_000, 100, 4);

    @Test
    void extractsWorldWithoutTouchingExistingWorld() throws Exception {
        Path saves = Files.createDirectory(temp.resolve("saves"));
        Path existing = Files.createDirectory(saves.resolve("world"));
        Files.writeString(existing.resolve("keep.txt"), "existing data");
        byte[] level = {1, 2, 3};
        byte[] region = {4, 5, 6};
        var result = WorldArchiveExtractor.extract(zip(file("level.dat", level),
                file("region/"), file("region/r.0.0.mca", region)), saves, "world", LIMITS);
        assertEquals(List.of("world_1"), result.worldNames());
        assertArrayEquals(level, Files.readAllBytes(result.primaryWorldDir().resolve("level.dat")));
        assertArrayEquals(region, Files.readAllBytes(result.primaryWorldDir().resolve("region/r.0.0.mca")));
        assertEquals("existing data", Files.readString(existing.resolve("keep.txt")));
        assertNoStaging(saves);
    }

    @Test
    void assignsFilesToTheMostSpecificWorldRoot() throws Exception {
        Path saves = temp.resolve("saves");
        var result = WorldArchiveExtractor.extract(zip(file("one/level.dat"),
                file("one/sub/level.dat"), file("one/sub/data.bin", new byte[]{42}),
                file("two/level.dat"), file("unrelated.txt", new byte[]{99})), saves, "world", LIMITS);
        assertEquals(List.of("one", "sub", "two"), result.worldNames());
        assertArrayEquals(new byte[]{42}, Files.readAllBytes(saves.resolve("sub/data.bin")));
        assertFalse(Files.exists(saves.resolve("one/sub/data.bin")));
        assertFalse(Files.exists(saves.resolve("one/unrelated.txt")));
        assertNoStaging(saves);
    }

    @Test
    void sharesExactByteBudgetAcrossSiblingNestedArchives() throws Exception {
        byte[] first = zip(file("level.dat"), file("data", new byte[600]));
        byte[] second = zip(file("level.dat"), file("data", new byte[700]));
        byte[] outer = zip(file("level.dat"), file("first.zip", first), file("second.zip", second));
        long exact = outer.length + first.length + second.length + 600L + 700L;
        var limits = new WorldArchiveExtractor.Limits(exact, 10_000, 100, 4);
        var result = WorldArchiveExtractor.extract(outer, temp.resolve("ok"), "outer", limits);
        assertEquals(List.of("outer", "first", "second"), result.worldNames());
        assertEquals(600, Files.size(temp.resolve("ok/first/data")));
        assertEquals(700, Files.size(temp.resolve("ok/second/data")));

        Path rejected = temp.resolve("rejected");
        IOException failure = assertThrows(IOException.class, () -> WorldArchiveExtractor.extract(
                outer, rejected, "outer", new WorldArchiveExtractor.Limits(exact - 1, 10_000, 100, 4)));
        assertTrue(failure.getMessage().contains("too large"));
        assertEmpty(rejected);
    }

    @Test
    void nestedTemporaryZipBytesCountEvenWhenDeclaredOutputSizeIsForged() throws Exception {
        byte[] nested = declaredSize(zip(file("level.dat"), file("data", new byte[4096])), "data", 0);
        byte[] outer = zip(file("level.dat"), file("nested.zip", nested));
        // Without charging nested ZIP payloads, the data fits and only the size mismatch fails.
        long limit = outer.length + nested.length + 4096L - 128;
        Path saves = temp.resolve("saves");
        IOException failure = assertThrows(IOException.class, () -> WorldArchiveExtractor.extract(
                outer, saves, "outer", new WorldArchiveExtractor.Limits(limit, 10_000, 100, 4)));
        assertEquals("Archive is too large to extract", failure.getMessage());
        assertEmpty(saves);
    }

    @Test
    void rejectsManyNestedArchivesWithoutWorldsAgainstTheSameBudget() throws Exception {
        byte[] leaf = zip(file("padding", new byte[4096]));
        byte[] outer = zip(file("level.dat"), file("a.zip", leaf), file("b.zip", leaf), file("c.zip", leaf));
        Path saves = temp.resolve("saves");
        assertThrows(IOException.class, () -> WorldArchiveExtractor.extract(outer, saves, "outer",
                new WorldArchiveExtractor.Limits(outer.length + leaf.length * 3L - 1, 10_000, 100, 4)));
        assertEmpty(saves);
    }

    @Test
    void enforcesActualEntrySizeWhenZipMetadataUnderstatesIt() throws Exception {
        byte[] archive = declaredSize(zip(file("level.dat"), file("data", new byte[20_000])), "data", 0);
        Path saves = temp.resolve("saves");
        IOException failure = assertThrows(IOException.class, () -> WorldArchiveExtractor.extract(
                archive, saves, "world", new WorldArchiveExtractor.Limits(100_000, 4096, 100, 4)));
        assertEquals("Archive entry exceeds allowed size", failure.getMessage());
        assertEmpty(saves);
    }

    @Test
    void rejectsForgedSizeEvenWhenActualBytesAreWithinBudget() throws Exception {
        byte[] archive = declaredSize(zip(file("level.dat", new byte[]{1, 2, 3})), "level.dat", 0);
        Path saves = temp.resolve("saves");
        IOException failure = assertThrows(IOException.class,
                () -> WorldArchiveExtractor.extract(archive, saves, "world", LIMITS));
        assertTrue(failure.getMessage().contains("size or checksum"));
        assertEmpty(saves);
    }

    @Test
    void rejectsOversizedDeclaredTotalBeforeExtractingFiles() throws Exception {
        byte[] archive = declaredSize(declaredSize(zip(file("level.dat"), file("a"), file("b")),
                "a", 600), "b", 600);
        Path saves = temp.resolve("saves");
        IOException failure = assertThrows(IOException.class, () -> WorldArchiveExtractor.extract(archive,
                saves, "world", new WorldArchiveExtractor.Limits(archive.length + 1000L, 10_000, 100, 4)));
        assertTrue(failure.getMessage().contains("too large"));
        assertEmpty(saves);
    }

    @Test
    void directoriesAndIgnoredEntriesConsumeTheEntryBudget() throws Exception {
        byte[] archive = zip(file("level.dat"), file("empty/"), file("__MACOSX/ignored"));
        Path saves = temp.resolve("saves");
        IOException failure = assertThrows(IOException.class, () -> WorldArchiveExtractor.extract(archive,
                saves, "world", new WorldArchiveExtractor.Limits(100_000, 10_000, 2, 4)));
        assertTrue(failure.getMessage().contains("too many entries"));
        assertEmpty(saves);
    }

    @Test
    void entryBudgetIsSharedAcrossNestedArchives() throws Exception {
        byte[] nested = zip(file("level.dat"), file("data"));
        byte[] archive = zip(file("level.dat"), file("nested.zip", nested));
        Path saves = temp.resolve("saves");
        IOException failure = assertThrows(IOException.class, () -> WorldArchiveExtractor.extract(archive,
                saves, "world", new WorldArchiveExtractor.Limits(100_000, 10_000, 3, 4)));
        assertTrue(failure.getMessage().contains("too many entries"));
        assertEmpty(saves);
    }

    @Test
    void boundsImplicitDirectoriesEvenWhenTheZipHasFewEntries() throws Exception {
        byte[] archive = zip(file("level.dat"), file("a/b/c/data"));
        Path saves = temp.resolve("saves");
        IOException failure = assertThrows(IOException.class, () -> WorldArchiveExtractor.extract(archive,
                saves, "world", new WorldArchiveExtractor.Limits(100_000, 10_000, 3, 4)));
        assertTrue(failure.getMessage().contains("too many directories"));
        assertEmpty(saves);
    }

    @Test
    void nestingLimitIsCheckedBeforeCopyingAnotherArchive() throws Exception {
        byte[] archive = zip(file("level.dat"), file("nested.zip", new byte[100]));
        Path saves = temp.resolve("saves");
        IOException failure = assertThrows(IOException.class, () -> WorldArchiveExtractor.extract(archive,
                saves, "world", new WorldArchiveExtractor.Limits(100_000, 10_000, 100, 0)));
        assertEquals("Archive nesting too deep", failure.getMessage());
        assertEmpty(saves);
    }

    @ParameterizedTest
    @ValueSource(strings = {"../outside/level.dat", "/outside/level.dat", "C:/outside/level.dat",
            "world/../../outside", "..\\outside\\level.dat", "./level.dat", "world/.. /outside",
            "world/dir./level.dat"})
    void rejectsUnsafePaths(String name) throws Exception {
        Path saves = temp.resolve("saves");
        assertThrows(IOException.class, () -> WorldArchiveExtractor.extract(
                zip(file("level.dat"), file(name)), saves, "world", LIMITS));
        assertFalse(Files.exists(temp.resolve("outside")));
        assertEmpty(saves);
    }

    @ParameterizedTest
    @ValueSource(strings = {".", "..", "../outside", "/outside", "C:outside", "a\\b", ""})
    void rejectsUnsafeDefaultWorldNames(String name) throws Exception {
        assertThrows(IOException.class, () -> WorldArchiveExtractor.extract(
                zip(file("level.dat")), temp.resolve("saves"), name, LIMITS));
        assertFalse(Files.exists(temp.resolve("saves")));
    }

    @Test
    void requiresExactLevelDatName() throws Exception {
        Path saves = temp.resolve("saves");
        assertThrows(IOException.class,
                () -> WorldArchiveExtractor.extract(zip(file("notlevel.dat")), saves, "world", LIMITS));
        assertEmpty(saves);
    }

    @Test
    void rollsBackPartialWorldsAfterFilesystemFailure() throws Exception {
        Path saves = Files.createDirectory(temp.resolve("saves"));
        Path existing = Files.createDirectory(saves.resolve("existing"));
        Files.writeString(existing.resolve("keep"), "do not delete");
        byte[] archive = zip(file("level.dat"), file("data", new byte[]{1}), file("data/child"));
        assertThrows(IOException.class, () -> WorldArchiveExtractor.extract(archive, saves, "world", LIMITS));
        assertEquals("do not delete", Files.readString(existing.resolve("keep")));
        try (var children = Files.list(saves)) {
            assertEquals(List.of(existing), children.toList());
        }
    }

    @Test
    void rollsBackWhenNestedArchiveIsCorrupt() throws Exception {
        Path saves = temp.resolve("saves");
        assertThrows(IOException.class, () -> WorldArchiveExtractor.extract(
                zip(file("level.dat"), file("corrupt.zip", new byte[]{1, 2, 3})), saves, "world", LIMITS));
        assertEmpty(saves);
    }

    @Test
    void doesNotFollowExistingWorldSymlink() throws Exception {
        Path saves = Files.createDirectory(temp.resolve("saves"));
        Path outside = Files.createDirectory(temp.resolve("outside"));
        Files.writeString(outside.resolve("level.dat"), "keep");
        try {
            Files.createSymbolicLink(saves.resolve("world"), outside);
        } catch (IOException | UnsupportedOperationException unavailable) {
            assumeTrue(false, "Symbolic links are unavailable: " + unavailable.getMessage());
        }
        var result = WorldArchiveExtractor.extract(zip(file("level.dat", new byte[]{42})), saves, "world", LIMITS);
        assertEquals(List.of("world_1"), result.worldNames());
        assertEquals("keep", Files.readString(outside.resolve("level.dat")));
    }

    @Test
    void productionLimitRemainsOneBillionBytes() {
        assertEquals(1_000_000_000L, WorldArchiveExtractor.DEFAULT_LIMITS.totalBytes());
    }

    private static void assertEmpty(Path directory) throws IOException {
        try (var paths = Files.list(directory)) {
            assertEquals(List.of(), paths.toList());
        }
    }

    private static void assertNoStaging(Path directory) throws IOException {
        try (var paths = Files.list(directory)) {
            assertTrue(paths.noneMatch(path -> path.getFileName().toString().startsWith(".archive-extract-")));
        }
    }

    private record Entry(String name, byte[] bytes) {}

    private static Entry file(String name, byte... bytes) {
        return new Entry(name, bytes);
    }

    private static byte[] zip(Entry... entries) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (Entry entry : entries) {
                zip.putNextEntry(new ZipEntry(entry.name()));
                zip.write(entry.bytes());
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static byte[] declaredSize(byte[] archive, String entry, int size) {
        byte[] forged = Arrays.copyOf(archive, archive.length);
        ByteBuffer view = ByteBuffer.wrap(forged).order(ByteOrder.LITTLE_ENDIAN);
        for (int offset = 0; offset <= forged.length - 46; offset++) {
            if (view.getInt(offset) != 0x02014b50) {
                continue;
            }
            int length = Short.toUnsignedInt(view.getShort(offset + 28));
            if (offset + 46 + length <= forged.length
                    && entry.equals(new String(forged, offset + 46, length, StandardCharsets.UTF_8))) {
                view.putInt(offset + 24, size);
                return forged;
            }
        }
        throw new AssertionError("Missing ZIP entry: " + entry);
    }
}
