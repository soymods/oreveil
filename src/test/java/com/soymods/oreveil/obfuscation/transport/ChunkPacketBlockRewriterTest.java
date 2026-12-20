package com.soymods.oreveil.obfuscation.transport;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.soymods.oreveil.config.OreveilConfig;
import com.soymods.oreveil.config.XrayProfile;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.bukkit.Material;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

final class ChunkPacketBlockRewriterTest {
    private static final int STONE = 1;
    private static final int DIAMOND_ORE = 2;
    private static final int DEEPSLATE_DIAMOND_ORE = 3;
    private static final int DEEPSLATE = 4;
    private static final int GOLD_ORE = 5;
    private static final int STAIRS_NORTH = 100;
    private static final int STAIRS_EAST_INNER = 101;
    private static final int CHEST_WEST = 200;
    private static final Set<Material> SALT_HOSTS = Set.of(Material.STONE, Material.DEEPSLATE);

    @Test
    void hidesEveryProtectedOreInThePacket() {
        int[] values = filled(STONE);
        values[index(1, 4, 2)] = DIAMOND_ORE;
        values[index(9, 12, 15)] = GOLD_ORE;

        ChunkPacketBlockRewriter.RewriteResult result = rewrite(rewriter(), chunkBuffer(values), 16, Map.of());

        assertTrue(result.changed());
        assertTrue(result.clean());
        assertEquals(2, result.rewrittenEntries());
        int[] states = readBlockStates(result.bytes());
        assertEquals(STONE, states[index(1, 4, 2)]);
        assertEquals(STONE, states[index(9, 12, 15)]);
    }

    @Test
    void reportsThePositionsOfTheOresItHid() {
        int[] lower = filled(STONE);
        int[] upper = filled(STONE);
        lower[index(1, 4, 2)] = DIAMOND_ORE;
        upper[index(3, 20, 5)] = DIAMOND_ORE;

        ChunkPacketBlockRewriter.RewriteResult result = rewrite(
            rewriter(),
            chunkBuffer(new int[][] {lower, upper}),
            32,
            Map.of()
        );

        Set<Integer> hidden = new HashSet<>();
        for (int i = 0; i < result.hidden().size(); i++) {
            hidden.add(result.hidden().position(i));
        }
        assertEquals(Set.of(pack(1, 4, 2), pack(3, 20, 5)), hidden);
    }

    @Test
    void usesOreOverrideForDeepslateOre() {
        int[] values = filled(STONE);
        values[index(3, 8, 9)] = DEEPSLATE_DIAMOND_ORE;

        ChunkPacketBlockRewriter.RewriteResult result = rewrite(rewriter(), chunkBuffer(values), 16, Map.of());

        assertTrue(result.changed());
        assertEquals(DEEPSLATE, readBlockStates(result.bytes())[index(3, 8, 9)]);
    }

    @Test
    void drawsFakeOreOnSaltPositions() {
        ChunkPacketBlockRewriter.RewriteResult result = rewrite(
            rewriter(),
            chunkBuffer(filled(STONE)),
            16,
            Map.of(pack(6, 2, 1), Material.GOLD_ORE)
        );

        assertTrue(result.changed());
        assertTrue(result.clean());
        assertEquals(GOLD_ORE, readBlockStates(result.bytes())[index(6, 2, 1)]);
        assertEquals(0, result.hidden().size());
    }

    @Test
    void neverDrawsFakeOreOverABlockThatIsNotASaltHost() {
        int[] values = filled(STONE);
        values[index(6, 2, 1)] = CHEST_WEST;

        ChunkPacketBlockRewriter.RewriteResult result = rewrite(
            rewriter(),
            chunkBuffer(values),
            16,
            Map.of(pack(6, 2, 1), Material.GOLD_ORE)
        );

        assertFalse(result.changed());
        assertTrue(result.clean());
    }

    @Test
    void keepsEveryOtherBlockStateExactlyAsItWas() {
        int[] values = filled(STONE);
        values[index(0, 0, 0)] = STAIRS_NORTH;
        values[index(1, 0, 0)] = STAIRS_EAST_INNER;
        values[index(2, 0, 0)] = CHEST_WEST;
        values[index(3, 0, 0)] = DIAMOND_ORE;

        ChunkPacketBlockRewriter.RewriteResult result = rewrite(rewriter(), chunkBuffer(values), 16, Map.of());

        int[] expected = values.clone();
        expected[index(3, 0, 0)] = STONE;
        assertArrayEquals(expected, readBlockStates(result.bytes()));
    }

    @Test
    void copiesSectionsWithoutOresByteForByte() {
        int[] withOre = filled(STONE);
        withOre[index(1, 4, 2)] = DIAMOND_ORE;
        int[] withoutOre = filled(STONE);
        withoutOre[index(5, 5, 5)] = STAIRS_NORTH;
        byte[] untouchedSection = chunkBuffer(withoutOre);

        ChunkPacketBlockRewriter.RewriteResult result = rewrite(
            rewriter(),
            chunkBuffer(new int[][] {withOre, withoutOre}),
            32,
            Map.of()
        );

        byte[] output = result.bytes();
        assertArrayEquals(
            untouchedSection,
            Arrays.copyOfRange(output, output.length - untouchedSection.length, output.length)
        );
    }

    @Test
    void leavesAPacketWithoutOresUntouched() {
        int[] values = filled(STONE);
        values[index(5, 5, 5)] = STAIRS_NORTH;

        ChunkPacketBlockRewriter.RewriteResult result = rewrite(rewriter(), chunkBuffer(values), 16, Map.of());

        assertFalse(result.changed());
        assertFalse(result.failed());
        assertTrue(result.clean());
        assertEquals(0, result.hidden().size());
    }

    @Test
    void isNotCleanWhenAHostBlockHasNoStateId() {
        Map<Material, Integer> ids = new HashMap<>(defaultIds());
        ids.remove(Material.STONE);
        ChunkPacketBlockRewriter rewriter = rewriter(new MapStateIds(ids), ChunkPacketBlockRewriter.PacketFormat.LEGACY);
        int[] values = filled(DEEPSLATE);
        values[index(1, 4, 2)] = DIAMOND_ORE;

        ChunkPacketBlockRewriter.RewriteResult result = rewrite(rewriter, chunkBuffer(values), 16, Map.of());

        assertFalse(result.failed());
        assertFalse(result.clean());
    }

    @Test
    void isNotCleanWhenFakeOreHasNoStateId() {
        Map<Material, Integer> ids = new HashMap<>(defaultIds());
        ids.remove(Material.GOLD_ORE);
        ChunkPacketBlockRewriter rewriter = rewriter(new MapStateIds(ids), ChunkPacketBlockRewriter.PacketFormat.LEGACY);

        ChunkPacketBlockRewriter.RewriteResult result = rewrite(
            rewriter,
            chunkBuffer(filled(STONE)),
            16,
            Map.of(pack(6, 2, 1), Material.GOLD_ORE)
        );

        assertFalse(result.clean());
    }

    @Test
    void rewritesModern26ChunkBuffersWithoutPackedLongArrayLengths() {
        ChunkPacketBlockRewriter rewriter = rewriter(new MapStateIds(defaultIds()), ChunkPacketBlockRewriter.PacketFormat.MODERN_26_2);

        byte[] input = new byte[] {
            0, 0, 0, 0, // non-air and fluid counts
            0, DIAMOND_ORE, // single-value block-state palette; no packed-long length
            0, 0 // single-value biome palette; no packed-long length
        };

        ChunkPacketBlockRewriter.RewriteResult result = rewrite(rewriter, input, 16, Map.of());

        assertTrue(result.changed());
        assertTrue(result.clean());
        assertEquals(4096, result.hidden().size());
        // A whole section of one state is written back as a single-value palette:
        // header (4), block palette (2), biome palette (2).
        assertArrayEquals(new byte[] {0, 0, 0, 0, 0, STONE, 0, 0}, result.bytes());
    }

    @Test
    void switchesLargeBlockPalettesToTheGlobalPalette() {
        int[] values = new int[4096];
        for (int i = 0; i < values.length; i++) {
            values[i] = 1000 + i % 257;
        }
        values[index(1, 4, 2)] = DIAMOND_ORE;

        ChunkPacketBlockRewriter.RewriteResult result = rewrite(rewriter(), chunkBuffer(values), 16, Map.of());

        assertTrue(result.changed());
        assertEquals(15, result.bytes()[2] & 0xFF);
        int[] expected = values.clone();
        expected[index(1, 4, 2)] = STONE;
        assertArrayEquals(expected, readBlockStates(result.bytes()));
    }

    @Test
    void recognizesThePaper26VersionString() {
        assertEquals(
            ChunkPacketBlockRewriter.PacketFormat.MODERN_26_2,
            ChunkPacketBlockRewriter.PacketFormat.fromMinecraftVersion("git-Paper-26.2-132-19ebc4a (MC: 26.2)")
        );
    }

    @Test
    void returnsFailureForMalformedChunkBuffer() {
        ChunkPacketBlockRewriter.RewriteResult result = rewrite(rewriter(), new byte[] {0, 1, 2}, 16, Map.of());

        assertTrue(result.failed());
        assertFalse(result.clean());
        assertNotNull(result.failure());
    }

    @Test
    void preservesTrailingBytesAfterSectionData() {
        byte[] input = chunkBuffer(filled(DIAMOND_ORE), new byte[] {9, 8, 7, 6});

        ChunkPacketBlockRewriter.RewriteResult result = rewrite(rewriter(), input, 16, Map.of());

        byte[] output = result.bytes();
        byte[] trailing = Arrays.copyOfRange(output, output.length - 4, output.length);
        assertArrayEquals(new byte[] {9, 8, 7, 6}, trailing);
    }

    private static ChunkPacketBlockRewriter.RewriteResult rewrite(
        ChunkPacketBlockRewriter rewriter,
        byte[] input,
        int maxHeight,
        Map<Integer, Material> salt
    ) {
        return rewriter.rewrite(input, World.Environment.NORMAL, 0, maxHeight, config(), salt);
    }

    private static ChunkPacketBlockRewriter rewriter() {
        return rewriter(new MapStateIds(defaultIds()), ChunkPacketBlockRewriter.PacketFormat.LEGACY);
    }

    private static ChunkPacketBlockRewriter rewriter(
        ChunkPacketBlockRewriter.StateIdResolver stateIds,
        ChunkPacketBlockRewriter.PacketFormat packetFormat
    ) {
        return new ChunkPacketBlockRewriter(stateIds, packetFormat, SALT_HOSTS);
    }

    private static Map<Material, Integer> defaultIds() {
        return Map.of(
            Material.STONE, STONE,
            Material.DIAMOND_ORE, DIAMOND_ORE,
            Material.DEEPSLATE_DIAMOND_ORE, DEEPSLATE_DIAMOND_ORE,
            Material.DEEPSLATE, DEEPSLATE,
            Material.GOLD_ORE, GOLD_ORE
        );
    }

    /** Default-state ids from a map; extra stair and chest states for blocks with properties. */
    private record MapStateIds(Map<Material, Integer> ids) implements ChunkPacketBlockRewriter.StateIdResolver {
        @Override
        public Integer idFor(Material material) {
            return ids.get(material);
        }

        @Override
        public Material materialOf(int stateId) {
            if (stateId == STAIRS_NORTH || stateId == STAIRS_EAST_INNER) {
                return Material.OAK_STAIRS;
            }
            if (stateId == CHEST_WEST) {
                return Material.CHEST;
            }
            return switch (stateId) {
                case STONE -> Material.STONE;
                case DIAMOND_ORE -> Material.DIAMOND_ORE;
                case DEEPSLATE_DIAMOND_ORE -> Material.DEEPSLATE_DIAMOND_ORE;
                case DEEPSLATE -> Material.DEEPSLATE;
                case GOLD_ORE -> Material.GOLD_ORE;
                default -> null;
            };
        }
    }

    private static OreveilConfig config() {
        EnumMap<World.Environment, Material> defaults = new EnumMap<>(World.Environment.class);
        defaults.put(World.Environment.NORMAL, Material.STONE);
        defaults.put(World.Environment.NETHER, Material.NETHERRACK);
        defaults.put(World.Environment.THE_END, Material.END_STONE);
        EnumMap<Material, Material> overrides = new EnumMap<>(Material.class);
        overrides.put(Material.DEEPSLATE_DIAMOND_ORE, Material.DEEPSLATE);
        return new OreveilConfig(
            true,
            true,
            true,
            6,
            64,
            64,
            0,
            false,
            XrayProfile.BALANCED,
            64,
            0L,
            "AUTO",
            EnumSet.of(Material.DIAMOND_ORE, Material.DEEPSLATE_DIAMOND_ORE, Material.GOLD_ORE),
            EnumSet.of(Material.AIR),
            EnumSet.noneOf(Material.class),
            defaults,
            overrides,
            new com.soymods.oreveil.config.OreveilWorldGenerationConfig(
                false,
                "oreveil",
                World.Environment.NORMAL,
                true,
                true,
                null,
                0L,
                18,
                8,
                0.02D
            )
        );
    }

    private static byte[] chunkBuffer(int[] blockStates) {
        return chunkBuffer(blockStates, new byte[0]);
    }

    private static byte[] chunkBuffer(int[] blockStates, byte[] trailing) {
        return chunkBuffer(new int[][] {blockStates}, trailing);
    }

    private static byte[] chunkBuffer(int[][] blockStateSections) {
        return chunkBuffer(blockStateSections, new byte[0]);
    }

    private static byte[] chunkBuffer(int[][] blockStateSections, byte[] trailing) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int[] blockStates : blockStateSections) {
            out.write(0);
            out.write(0);
            writeContainer(out, blockStates, 4);
            writeContainer(out, filled(0, 64), 1);
        }
        out.writeBytes(trailing);
        return out.toByteArray();
    }

    private static int[] readBlockStates(byte[] bytes) {
        Reader reader = new Reader(bytes);
        reader.readUnsignedByte();
        reader.readUnsignedByte();
        return readContainer(reader, 4096, 15);
    }

    private static int[] readSectionBlockStates(byte[] bytes, int targetSection) {
        Reader reader = new Reader(bytes);
        for (int section = 0; section <= targetSection; section++) {
            reader.readUnsignedByte();
            reader.readUnsignedByte();
            int[] blockStates = readContainer(reader, 4096, 15);
            readContainer(reader, 64, 6);
            if (section == targetSection) {
                return blockStates;
            }
        }
        throw new IllegalArgumentException("Missing section " + targetSection);
    }

    private static void writeContainer(ByteArrayOutputStream out, int[] values, int minBits) {
        Map<Integer, Integer> paletteIndexes = new HashMap<>();
        int[] palette = new int[values.length];
        int[] local = new int[values.length];
        for (int i = 0; i < values.length; i++) {
            int value = values[i];
            Integer existing = paletteIndexes.get(value);
            if (existing == null) {
                existing = paletteIndexes.size();
                paletteIndexes.put(value, existing);
                palette[existing] = value;
            }
            local[i] = existing;
        }

        if (paletteIndexes.size() == 1) {
            out.write(0);
            writeVarInt(out, values[0]);
            writeVarInt(out, 0);
            return;
        }

        int maxIndirectBits = minBits == 4 ? 8 : 3;
        int directBits = minBits == 4 ? 15 : 6;
        int bits = Math.max(minBits, 32 - Integer.numberOfLeadingZeros(paletteIndexes.size() - 1));
        if (bits > maxIndirectBits) {
            out.write(directBits);
            long[] packed = pack(values, directBits);
            writeVarInt(out, packed.length);
            for (long value : packed) {
                writeLong(out, value);
            }
            return;
        }
        out.write(bits);
        writeVarInt(out, paletteIndexes.size());
        for (int i = 0; i < paletteIndexes.size(); i++) {
            writeVarInt(out, palette[i]);
        }
        long[] packed = pack(local, bits);
        writeVarInt(out, packed.length);
        for (long value : packed) {
            writeLong(out, value);
        }
    }

    private static int[] readContainer(Reader reader, int size, int directBits) {
        int bits = reader.readUnsignedByte();
        if (bits == 0) {
            int value = reader.readVarInt();
            reader.readVarInt();
            int[] values = new int[size];
            Arrays.fill(values, value);
            return values;
        }

        int[] palette = null;
        if (bits < directBits) {
            int paletteLength = reader.readVarInt();
            palette = new int[paletteLength];
            for (int i = 0; i < paletteLength; i++) {
                palette[i] = reader.readVarInt();
            }
        }
        int dataLength = reader.readVarInt();
        long[] data = reader.readLongArray(dataLength);
        int[] unpacked = unpack(data, bits, size);
        if (palette == null) {
            return unpacked;
        }
        int[] values = new int[size];
        for (int i = 0; i < size; i++) {
            values[i] = palette[unpacked[i]];
        }
        return values;
    }

    private static int[] filled(int value) {
        return filled(value, 4096);
    }

    private static int[] filled(int value, int size) {
        int[] values = new int[size];
        Arrays.fill(values, value);
        return values;
    }

    private static int index(int x, int y, int z) {
        return ((y & 0xF) << 8) | (z << 4) | x;
    }

    private static int pack(int x, int y, int z) {
        return (x & 0xF) | ((z & 0xF) << 4) | ((y + 2048) << 8);
    }

    private static long[] pack(int[] values, int bits) {
        int valuesPerLong = 64 / bits;
        long mask = (1L << bits) - 1L;
        long[] data = new long[(values.length + valuesPerLong - 1) / valuesPerLong];
        for (int i = 0; i < values.length; i++) {
            data[i / valuesPerLong] |= ((long) values[i] & mask) << ((i % valuesPerLong) * bits);
        }
        return data;
    }

    private static int[] unpack(long[] data, int bits, int size) {
        int valuesPerLong = 64 / bits;
        long mask = (1L << bits) - 1L;
        int[] values = new int[size];
        for (int i = 0; i < size; i++) {
            values[i] = (int) ((data[i / valuesPerLong] >>> ((i % valuesPerLong) * bits)) & mask);
        }
        return values;
    }

    private static void writeVarInt(ByteArrayOutputStream out, int value) {
        int current = value;
        do {
            int temp = current & 0x7F;
            current >>>= 7;
            if (current != 0) {
                temp |= 0x80;
            }
            out.write(temp);
        } while (current != 0);
    }

    private static void writeLong(ByteArrayOutputStream out, long value) {
        for (int shift = 56; shift >= 0; shift -= 8) {
            out.write((int) (value >>> shift) & 0xFF);
        }
    }

    private static final class Reader {
        private final byte[] bytes;
        private int index;

        Reader(byte[] bytes) {
            this.bytes = bytes;
        }

        int readUnsignedByte() {
            return bytes[index++] & 0xFF;
        }

        int readVarInt() {
            int value = 0;
            int position = 0;
            while (true) {
                int current = readUnsignedByte();
                value |= (current & 0x7F) << position;
                if ((current & 0x80) == 0) {
                    return value;
                }
                position += 7;
            }
        }

        long[] readLongArray(int length) {
            long[] result = new long[length];
            for (int i = 0; i < length; i++) {
                long value = 0L;
                for (int b = 0; b < Long.BYTES; b++) {
                    value = (value << 8) | (readUnsignedByte() & 0xFFL);
                }
                result[i] = value;
            }
            return result;
        }
    }
}
