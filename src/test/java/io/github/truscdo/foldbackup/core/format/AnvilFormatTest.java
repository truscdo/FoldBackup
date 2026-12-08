package io.github.truscdo.foldbackup.core.format;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AnvilFormatTest {

    @Test
    void tryParseRegionFileNameAcceptsCanonicalInRangeCoords() throws Exception {
        AnvilFormat.RegionCoords origin = AnvilFormat.tryParseRegionFileName("r.0.0.mca");
        assertEquals(new AnvilFormat.RegionCoords(0, 0), origin);
        assertEquals("r.0.0.mca", origin.fileName());

        AnvilFormat.RegionCoords negative = AnvilFormat.tryParseRegionFileName("r.-1.3.mca");
        assertEquals(new AnvilFormat.RegionCoords(-1, 3), negative);

        String extremeName = AnvilFormat.regionFileName(AnvilFormat.MIN_REGION_COORD, AnvilFormat.MAX_REGION_COORD);
        AnvilFormat.RegionCoords extreme = AnvilFormat.tryParseRegionFileName(extremeName);
        assertEquals(new AnvilFormat.RegionCoords(AnvilFormat.MIN_REGION_COORD, AnvilFormat.MAX_REGION_COORD), extreme);
        assertEquals(extreme, AnvilFormat.requireRegionFileName(extremeName));

        assertEquals("c.-2147483648.2147483616.mcc",
                AnvilFormat.externalChunkFileName(AnvilFormat.MIN_REGION_COORD, AnvilFormat.MAX_REGION_COORD, 0));
        assertEquals("c.-2147483617.2147483647.mcc",
                AnvilFormat.externalChunkFileName(AnvilFormat.MIN_REGION_COORD, AnvilFormat.MAX_REGION_COORD, 1023));
    }

    @Test
    void tryParseRegionFileNameRejectsOverflowAndNonCanonicalNames() {
        List<String> invalid = List.of(
                "",
                "r.0.0.lrh",
                "r.0.0.extra.mca",
                "r.00.0.mca",
                "r.-0.0.mca",
                "r.+1.0.mca",
                "r.0.01.mca",
                "r.999999999999.0.mca",
                "r.-999999999999.0.mca",
                "r." + (AnvilFormat.MAX_REGION_COORD + 1) + ".0.mca",
                "r." + (AnvilFormat.MIN_REGION_COORD - 1) + ".0.mca",
                "r." + Integer.MAX_VALUE + ".0.mca",
                "R.0.0.mca");
        assertNull(AnvilFormat.tryParseRegionFileName(null));
        assertThrows(IOException.class, () -> AnvilFormat.requireRegionFileName(null));
        for (String name : invalid) {
            assertNull(AnvilFormat.tryParseRegionFileName(name), "must reject: " + name);
            assertThrows(IOException.class, () -> AnvilFormat.requireRegionFileName(name), "must reject: " + name);
        }
    }

    @Test
    void tryParseChunkFileNameHandlesBoundsAndNonCanonicalNames() {
        assertEquals(new AnvilFormat.ChunkCoords(0, 0), AnvilFormat.tryParseChunkFileName("c.0.0.mcc"));
        assertEquals(new AnvilFormat.RegionCoords(-1, -1),
                AnvilFormat.tryParseChunkFileName("c.-1.-1.mcc").region());

        AnvilFormat.ChunkCoords extreme = AnvilFormat.tryParseChunkFileName(
                "c." + Integer.MIN_VALUE + "." + Integer.MAX_VALUE + ".mcc");
        assertNotNull(extreme);
        assertEquals(new AnvilFormat.RegionCoords(AnvilFormat.MIN_REGION_COORD, AnvilFormat.MAX_REGION_COORD),
                extreme.region());

        List<String> invalid = List.of(
                "",
                "c.0.0.mca",
                "c.00.0.mcc",
                "c.-0.0.mcc",
                "c.+1.0.mcc",
                "c.999999999999.0.mcc",
                "c.-999999999999.0.mcc",
                "c.0.0.extra.mcc",
                "chunk.mcc");
        assertNull(AnvilFormat.tryParseChunkFileName(null));
        for (String name : invalid) {
            assertNull(AnvilFormat.tryParseChunkFileName(name), "must reject: " + name);
        }
    }

    @Test
    void parseRegionCoordsPreservesFixtureExtensionCompatibilityAndEnforcesBounds() {
        assertArrayEquals(new int[] { -1, 3 }, AnvilFormat.parseRegionCoords("r.-1.3.lrh"));
        assertArrayEquals(new int[] { 0, 0 }, AnvilFormat.parseRegionCoords("r.0.0.mca"));

        assertThrows(IllegalArgumentException.class, () -> AnvilFormat.parseRegionCoords(null));
        assertThrows(IllegalArgumentException.class, () -> AnvilFormat.parseRegionCoords("r.0.0.extra.txt"));
        assertThrows(IllegalArgumentException.class, () -> AnvilFormat.parseRegionCoords("r.00.0.mca"));
        assertThrows(IllegalArgumentException.class, () -> AnvilFormat.parseRegionCoords("r.-0.0.mca"));
        assertThrows(IllegalArgumentException.class,
                () -> AnvilFormat.parseRegionCoords("r." + (AnvilFormat.MAX_REGION_COORD + 1) + ".0.mca"));
        assertThrows(IllegalArgumentException.class, () -> AnvilFormat.parseRegionCoords("r.999999999999.0.mca"));
        assertThrows(ArithmeticException.class,
                () -> AnvilFormat.externalChunkFileName(AnvilFormat.MAX_REGION_COORD + 1, 0, 0));
    }
}
