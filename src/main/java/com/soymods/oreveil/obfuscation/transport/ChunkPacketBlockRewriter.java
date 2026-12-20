package com.soymods.oreveil.obfuscation.transport;

import com.comphenix.protocol.utility.MinecraftReflection;
import com.comphenix.protocol.wrappers.WrappedBlockData;
import com.soymods.oreveil.config.OreveilConfig;
import com.soymods.oreveil.obfuscation.HostBlockResolver;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;

/**
 * Rewrites the block-state data of an outgoing chunk packet so that it never
 * carries a protected ore.
 *
 * <p>Hiding is driven by what the packet actually contains: every block state
 * whose material is a protected ore is replaced by its host block, whether or
 * not Oreveil's ore index knows about it. Salt (fake ore) is only placed on
 * positions that really hold a salt host block, so a stale index entry can
 * never overwrite a chest or a stair. Sections without anything to change are
 * copied byte for byte.
 *
 * <p>A result is {@linkplain RewriteResult#clean() clean} only when every ore
 * and salt position in the chunk was handled. Anything less (a host block or
 * fake ore with no resolvable state id, or an unparseable buffer) tells the
 * transport to fall back to per-block correction for that chunk.
 */
final class ChunkPacketBlockRewriter {
    private static final int BLOCKS_PER_SECTION = 4096;
    private static final int BIOMES_PER_SECTION = 64;
    private static final int BLOCK_MIN_INDIRECT_BITS = 4;
    private static final int BLOCK_MAX_INDIRECT_BITS = 8;
    private static final int BIOME_MIN_INDIRECT_BITS = 1;
    private static final int BIOME_MAX_INDIRECT_BITS = 3;

    private static final byte KIND_UNKNOWN = 0;
    private static final byte KIND_KEEP = 1;
    private static final byte KIND_HIDE = 2;
    private static final byte KIND_SALT_HOST = 3;
    private static final byte KIND_HIDE_UNRESOLVED = 4;

    private final HostBlockResolver hostBlockResolver = new HostBlockResolver();
    private final StateIdResolver stateIds;
    private final PacketFormat packetFormat;
    private final Set<Material> saltHosts;
    private final Map<World.Environment, StateTable> stateTables = new ConcurrentHashMap<>();
    private volatile OreveilConfig stateTablesConfig;

    ChunkPacketBlockRewriter(Set<Material> saltHosts) {
        this(new ProtocolLibStateIdResolver(), PacketFormat.current(), saltHosts);
    }

    ChunkPacketBlockRewriter(StateIdResolver stateIds, PacketFormat packetFormat, Set<Material> saltHosts) {
        this.stateIds = stateIds;
        this.packetFormat = packetFormat;
        this.saltHosts = saltHosts;
    }

    /**
     * @param salt packed local position (see {@link #packLocal}) to fake ore material,
     *             for salt that should currently be shown as ore
     * @throws StateIdsUnavailableException when this runtime does not expose block-state ids
     */
    RewriteResult rewrite(
        byte[] input,
        World.Environment environment,
        int minHeight,
        int maxHeight,
        OreveilConfig config,
        Map<Integer, Material> salt
    ) {
        StateTable table = stateTable(config, environment);
        int sectionCount = Math.max(0, (maxHeight - minHeight) / 16);
        int minSection = minHeight >> 4;
        boolean complete = true;

        int[][] saltBySection = new int[sectionCount][];
        for (Map.Entry<Integer, Material> entry : salt.entrySet()) {
            int packed = entry.getKey();
            int section = (unpackY(packed) >> 4) - minSection;
            if (section < 0 || section >= sectionCount) {
                continue;
            }
            Integer fakeId = stateIds.idFor(entry.getValue());
            if (fakeId == null) {
                complete = false;
                continue;
            }
            int[] list = saltBySection[section];
            int length = list == null ? 0 : list[0];
            if (list == null || length + 2 >= list.length) {
                list = list == null ? new int[9] : Arrays.copyOf(list, list.length * 2 - 1);
            }
            list[1 + length] = sectionIndex(packed);
            list[2 + length] = fakeId;
            list[0] = length + 2;
            saltBySection[section] = list;
        }

        Reader reader = new Reader(input);
        Writer output = null;
        HiddenOres hidden = new HiddenOres();
        int rewritten = 0;
        int copiedUpTo = 0;
        try {
            for (int section = 0; section < sectionCount; section++) {
                reader.skip(packetFormat.sectionHeaderBytes());
                int containerStart = reader.position();
                PalettedContainer blocks = readContainer(
                    reader,
                    BLOCKS_PER_SECTION,
                    BLOCK_MIN_INDIRECT_BITS,
                    BLOCK_MAX_INDIRECT_BITS,
                    packetFormat.blockDirectBits()
                );
                int containerEnd = reader.position();
                skipContainer(reader, BIOMES_PER_SECTION, BIOME_MIN_INDIRECT_BITS, BIOME_MAX_INDIRECT_BITS, packetFormat.biomeDirectBits());

                int[] sectionSalt = saltBySection[section];
                if (sectionSalt == null && !blocks.mayContain(table, KIND_HIDE, KIND_HIDE_UNRESOLVED)) {
                    continue;
                }

                int[] values = blocks.expand(BLOCKS_PER_SECTION);
                int changes = 0;
                int sectionY = (minSection + section) << 4;
                for (int index = 0; index < BLOCKS_PER_SECTION; index++) {
                    int id = values[index];
                    byte kind = table.kind(id);
                    if (kind == KIND_HIDE) {
                        values[index] = table.hostId(id);
                        hidden.add(packLocal(index & 0xF, sectionY + (index >> 8), (index >> 4) & 0xF));
                        changes++;
                    } else if (kind == KIND_HIDE_UNRESOLVED) {
                        complete = false;
                    }
                }
                if (sectionSalt != null) {
                    for (int i = 1; i < sectionSalt[0] + 1; i += 2) {
                        int index = sectionSalt[i];
                        int fakeId = sectionSalt[i + 1];
                        if (table.kind(values[index]) == KIND_SALT_HOST && values[index] != fakeId) {
                            values[index] = fakeId;
                            changes++;
                        }
                    }
                }
                if (changes == 0) {
                    continue;
                }

                if (output == null) {
                    output = new Writer(input.length + 1024);
                }
                output.write(input, copiedUpTo, containerStart - copiedUpTo);
                writeContainer(output, PalettedContainer.fromValues(
                    values,
                    BLOCK_MIN_INDIRECT_BITS,
                    BLOCK_MAX_INDIRECT_BITS,
                    packetFormat.blockDirectBits()
                ));
                copiedUpTo = containerEnd;
                rewritten += changes;
            }
        } catch (StateIdsUnavailableException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            return RewriteResult.failed(new IllegalStateException(
                "Chunk buffer parse failed at byte " + reader.position()
                    + " of " + input.length
                    + " (next bytes: " + reader.preview(16) + ").",
                exception
            ));
        }

        if (output == null) {
            return RewriteResult.unchanged(complete, hidden);
        }
        output.write(input, copiedUpTo, input.length - copiedUpTo);
        return RewriteResult.rewritten(output.toByteArray(), rewritten, complete, hidden);
    }

    private StateTable stateTable(OreveilConfig config, World.Environment environment) {
        if (stateTablesConfig != config) {
            synchronized (stateTables) {
                if (stateTablesConfig != config) {
                    stateTables.clear();
                    stateTablesConfig = config;
                }
            }
        }
        return stateTables.computeIfAbsent(environment, ignored -> new StateTable(config, environment));
    }

    /**
     * Lazily classifies global block-state ids for one config and dimension.
     * Safe to share between packet threads: an entry packs the kind and the
     * host id into one int, so a reader sees either nothing or all of it.
     */
    private final class StateTable {
        private final OreveilConfig config;
        private final World.Environment environment;
        private volatile int[] entries = new int[4096];

        StateTable(OreveilConfig config, World.Environment environment) {
            this.config = config;
            this.environment = environment;
        }

        byte kind(int id) {
            return (byte) (entry(id) & 0x7);
        }

        int hostId(int id) {
            return entry(id) >>> 3;
        }

        private int entry(int id) {
            if (id < 0) {
                return KIND_KEEP;
            }
            int[] current = entries;
            if (id < current.length) {
                int entry = current[id];
                if (entry != 0) {
                    return entry;
                }
            }
            return classifyAndStore(id);
        }

        private synchronized int classifyAndStore(int id) {
            int[] current = entries;
            if (id >= current.length) {
                current = Arrays.copyOf(current, Integer.highestOneBit(id) << 1);
            }
            int entry = current[id];
            if (entry == 0) {
                entry = classify(id);
                current[id] = entry;
            }
            entries = current;
            return entry;
        }

        private int classify(int id) {
            Material material = stateIds.materialOf(id);
            if (material == null) {
                return KIND_KEEP;
            }
            if (config.protectedOres().contains(material)) {
                Integer host = stateIds.idFor(hostBlockResolver.resolve(material, environment, config));
                return host == null ? KIND_HIDE_UNRESOLVED : (host << 3) | KIND_HIDE;
            }
            return saltHosts.contains(material) ? KIND_SALT_HOST : KIND_KEEP;
        }
    }

    private PalettedContainer readContainer(
        Reader reader,
        int entryCount,
        int minIndirectBits,
        int maxIndirectBits,
        int directBits
    ) {
        int bits = reader.readUnsignedByte();
        if (bits == 0) {
            int singleValue = reader.readVarInt();
            if (packetFormat.hasPackedLongArrayLength()) {
                reader.skip(reader.readVarInt() * Long.BYTES);
            }
            return PalettedContainer.single(singleValue);
        }

        int effectiveBits = normalizeBits(bits, minIndirectBits, maxIndirectBits, directBits);
        int[] palette = null;
        if (effectiveBits <= maxIndirectBits) {
            int paletteLength = reader.readVarInt();
            palette = new int[paletteLength];
            for (int i = 0; i < paletteLength; i++) {
                palette[i] = reader.readVarInt();
            }
        }

        int dataLength = packetFormat.hasPackedLongArrayLength()
            ? reader.readVarInt()
            : packedLongCount(entryCount, effectiveBits);
        long[] data = reader.readLongArray(dataLength);
        return new PalettedContainer(effectiveBits, palette, data, -1);
    }

    private void skipContainer(Reader reader, int entryCount, int minIndirectBits, int maxIndirectBits, int directBits) {
        int bits = reader.readUnsignedByte();
        if (bits == 0) {
            reader.readVarInt();
            if (packetFormat.hasPackedLongArrayLength()) {
                reader.skip(reader.readVarInt() * Long.BYTES);
            }
            return;
        }
        int effectiveBits = normalizeBits(bits, minIndirectBits, maxIndirectBits, directBits);
        if (effectiveBits <= maxIndirectBits) {
            int paletteLength = reader.readVarInt();
            for (int i = 0; i < paletteLength; i++) {
                reader.readVarInt();
            }
        }
        int dataLength = packetFormat.hasPackedLongArrayLength()
            ? reader.readVarInt()
            : packedLongCount(entryCount, effectiveBits);
        reader.skip(dataLength * Long.BYTES);
    }

    private void writeContainer(Writer output, PalettedContainer container) {
        int bits = container.bits();
        output.writeByte(bits);
        if (bits == 0) {
            output.writeVarInt(container.singleValue());
            if (packetFormat.hasPackedLongArrayLength()) {
                output.writeVarInt(0);
            }
            return;
        }

        if (container.palette() != null) {
            int[] palette = container.palette();
            output.writeVarInt(palette.length);
            for (int id : palette) {
                output.writeVarInt(id);
            }
        }

        long[] data = container.data();
        if (packetFormat.hasPackedLongArrayLength()) {
            output.writeVarInt(data.length);
        }
        for (long value : data) {
            output.writeLong(value);
        }
    }

    private static int normalizeBits(int bits, int minIndirectBits, int maxIndirectBits, int directBits) {
        if (bits == 0) {
            return 0;
        }
        if (bits > maxIndirectBits) {
            return directBits;
        }
        if (bits < minIndirectBits) {
            return minIndirectBits;
        }
        return bits;
    }

    private static int packedLongCount(int entryCount, int bits) {
        return (entryCount + (64 / bits) - 1) / (64 / bits);
    }

    /** Same packing as the world model: lx/lz in 4 bits each, y offset by 2048. */
    static int packLocal(int lx, int y, int lz) {
        return (lx & 0xF) | ((lz & 0xF) << 4) | ((y + 2048) << 8);
    }

    static int unpackY(int packed) {
        return (packed >> 8) - 2048;
    }

    private static int sectionIndex(int packed) {
        return ((unpackY(packed) & 0xF) << 8) | (((packed >> 4) & 0xF) << 4) | (packed & 0xF);
    }

    /** Packed local positions (see {@link #packLocal}) of the protected ores this rewrite hid. */
    static final class HiddenOres {
        private int[] positions = new int[64];
        private int size;

        void add(int packed) {
            if (size == positions.length) {
                positions = Arrays.copyOf(positions, size * 2);
            }
            positions[size++] = packed;
        }

        int size() {
            return size;
        }

        int position(int i) {
            return positions[i];
        }
    }

    record RewriteResult(byte[] bytes, int rewrittenEntries, boolean complete, HiddenOres hidden, RuntimeException failure) {
        static RewriteResult unchanged(boolean complete, HiddenOres hidden) {
            return new RewriteResult(null, 0, complete, hidden, null);
        }

        static RewriteResult rewritten(byte[] bytes, int rewrittenEntries, boolean complete, HiddenOres hidden) {
            return new RewriteResult(bytes, rewrittenEntries, complete, hidden, null);
        }

        static RewriteResult failed(RuntimeException failure) {
            return new RewriteResult(null, 0, false, new HiddenOres(), failure);
        }

        boolean changed() {
            return bytes != null;
        }

        boolean failed() {
            return failure != null;
        }

        /** True when the packet leaves this method carrying no protected ore and all its salt. */
        boolean clean() {
            return failure == null && complete;
        }
    }

    private record PalettedContainer(int bits, int[] palette, long[] data, int singleValue) {
        static PalettedContainer single(int value) {
            return new PalettedContainer(0, null, new long[0], value);
        }

        boolean mayContain(StateTable table, byte kindA, byte kindB) {
            if (bits == 0) {
                byte kind = table.kind(singleValue);
                return kind == kindA || kind == kindB;
            }
            if (palette != null) {
                for (int id : palette) {
                    byte kind = table.kind(id);
                    if (kind == kindA || kind == kindB) {
                        return true;
                    }
                }
                return false;
            }
            return true;
        }

        int[] expand(int size) {
            int[] values = new int[size];
            if (bits == 0) {
                Arrays.fill(values, singleValue);
                return values;
            }

            int valuesPerLong = 64 / bits;
            long mask = (1L << bits) - 1L;
            int i = 0;
            for (long word : data) {
                for (int j = 0; j < valuesPerLong && i < size; j++, i++) {
                    values[i] = (int) ((word >>> (j * bits)) & mask);
                }
            }
            if (palette != null) {
                for (int k = 0; k < size; k++) {
                    int paletteIndex = values[k];
                    values[k] = paletteIndex < palette.length ? palette[paletteIndex] : 0;
                }
            }
            return values;
        }

        /**
         * Builds the smallest container for these global ids, with the palette in
         * first-appearance order, so the result looks like a freshly encoded
         * section and carries no trace of the states it replaced.
         */
        static PalettedContainer fromValues(int[] values, int minIndirectBits, int maxIndirectBits, int directBits) {
            int[] palette = new int[maxIndirectBits >= 31 ? values.length : Math.min(values.length, (1 << maxIndirectBits) + 1)];
            int paletteSize = 0;
            int[] local = new int[values.length];
            int lastValue = 0;
            int lastIndex = -1;
            boolean direct = false;
            for (int i = 0; i < values.length; i++) {
                int value = values[i];
                if (lastIndex >= 0 && value == lastValue) {
                    local[i] = lastIndex;
                    continue;
                }
                int index = -1;
                for (int p = 0; p < paletteSize; p++) {
                    if (palette[p] == value) {
                        index = p;
                        break;
                    }
                }
                if (index < 0) {
                    if (paletteSize == palette.length) {
                        direct = true;
                        break;
                    }
                    index = paletteSize;
                    palette[paletteSize++] = value;
                }
                local[i] = index;
                lastValue = value;
                lastIndex = index;
            }

            if (!direct && paletteSize == 1) {
                return single(values[0]);
            }
            int bits = direct ? directBits : Math.max(minIndirectBits, bitsFor(paletteSize - 1));
            if (bits <= maxIndirectBits) {
                return new PalettedContainer(bits, Arrays.copyOf(palette, paletteSize), pack(local, bits), -1);
            }
            return new PalettedContainer(directBits, null, pack(values, directBits), -1);
        }

        private static int bitsFor(int maxValue) {
            return Math.max(1, 32 - Integer.numberOfLeadingZeros(maxValue));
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
    }

    private static final class Reader {
        private final byte[] input;
        private int index;

        Reader(byte[] input) {
            this.input = input;
        }

        int position() {
            return index;
        }

        String preview(int maximumBytes) {
            StringBuilder preview = new StringBuilder();
            int end = Math.min(input.length, index + maximumBytes);
            for (int i = index; i < end; i++) {
                if (i > index) {
                    preview.append(' ');
                }
                preview.append(String.format("%02X", input[i] & 0xFF));
            }
            return preview.length() == 0 ? "<end>" : preview.toString();
        }

        int readUnsignedByte() {
            if (index >= input.length) {
                throw new IllegalStateException("Unexpected end of chunk buffer.");
            }
            return input[index++] & 0xFF;
        }

        void skip(int bytes) {
            if (bytes < 0 || input.length - index < bytes) {
                throw new IllegalStateException("Unexpected end of chunk buffer.");
            }
            index += bytes;
        }

        int readVarInt() {
            int value = 0;
            int position = 0;
            while (position < 35) {
                int current = readUnsignedByte();
                value |= (current & 0x7F) << position;
                if ((current & 0x80) == 0) {
                    return value;
                }
                position += 7;
            }
            throw new IllegalStateException("VarInt is too large.");
        }

        long[] readLongArray(int length) {
            if (length < 0 || (input.length - index) / Long.BYTES < length) {
                throw new IllegalStateException("Invalid long array length in chunk buffer.");
            }
            long[] result = new long[length];
            for (int i = 0; i < length; i++) {
                long value = 0L;
                for (int b = 0; b < Long.BYTES; b++) {
                    value = (value << 8) | (input[index++] & 0xFFL);
                }
                result[i] = value;
            }
            return result;
        }
    }

    private static final class Writer {
        private byte[] bytes;
        private int size;

        Writer(int capacity) {
            this.bytes = new byte[capacity];
        }

        private void ensure(int extra) {
            if (size + extra > bytes.length) {
                bytes = Arrays.copyOf(bytes, Math.max(bytes.length * 2, size + extra));
            }
        }

        void write(byte[] source, int offset, int length) {
            ensure(length);
            System.arraycopy(source, offset, bytes, size, length);
            size += length;
        }

        void writeByte(int value) {
            ensure(1);
            bytes[size++] = (byte) value;
        }

        void writeVarInt(int value) {
            ensure(5);
            int current = value;
            do {
                int temp = current & 0x7F;
                current >>>= 7;
                if (current != 0) {
                    temp |= 0x80;
                }
                bytes[size++] = (byte) temp;
            } while (current != 0);
        }

        void writeLong(long value) {
            ensure(Long.BYTES);
            for (int shift = 56; shift >= 0; shift -= 8) {
                bytes[size++] = (byte) (value >>> shift);
            }
        }

        byte[] toByteArray() {
            return Arrays.copyOf(bytes, size);
        }
    }

    enum PacketFormat {
        LEGACY(15, 6, 2, true),
        MODERN_26_2(15, 7, 4, false);

        private final int blockDirectBits;
        private final int biomeDirectBits;
        private final int sectionHeaderBytes;
        private final boolean packedLongArrayLength;

        PacketFormat(int blockDirectBits, int biomeDirectBits, int sectionHeaderBytes, boolean packedLongArrayLength) {
            this.blockDirectBits = blockDirectBits;
            this.biomeDirectBits = biomeDirectBits;
            this.sectionHeaderBytes = sectionHeaderBytes;
            this.packedLongArrayLength = packedLongArrayLength;
        }

        int blockDirectBits() {
            return blockDirectBits;
        }

        int biomeDirectBits() {
            return biomeDirectBits;
        }

        int sectionHeaderBytes() {
            return sectionHeaderBytes;
        }

        boolean hasPackedLongArrayLength() {
            return packedLongArrayLength;
        }

        static PacketFormat current() {
            if (fromMinecraftVersion(Bukkit.getMinecraftVersion()) == MODERN_26_2
                || fromMinecraftVersion(Bukkit.getBukkitVersion()) == MODERN_26_2
                || fromMinecraftVersion(Bukkit.getVersion()) == MODERN_26_2) {
                return MODERN_26_2;
            }
            return LEGACY;
        }

        static PacketFormat fromMinecraftVersion(String version) {
            for (String token : version.split("[^0-9.]+")) {
                if (token.isEmpty()) {
                    continue;
                }
                String[] parts = token.split("\\.");
                try {
                    if (Integer.parseInt(parts[0]) >= 26) {
                        return MODERN_26_2;
                    }
                } catch (NumberFormatException ignored) {
                    // Continue checking the remaining version tokens.
                }
            }
            return LEGACY;
        }
    }

    interface StateIdResolver {
        /** The global id of the material's default state, or null when it has none. */
        Integer idFor(Material material);

        /** The material of a global block-state id, or null for an id the server does not know. */
        Material materialOf(int stateId);
    }

    static final class StateIdsUnavailableException extends RuntimeException {
        StateIdsUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static final class ProtocolLibStateIdResolver implements StateIdResolver {
        private static final int NO_ID = -1;
        private final Map<Material, Integer> cache = new ConcurrentHashMap<>();
        private volatile Method blockStateIdMethod;
        private volatile Method stateByIdMethod;

        @Override
        public Integer idFor(Material material) {
            if (material == null) {
                return null;
            }
            int id = cache.computeIfAbsent(material, key -> {
                Integer resolved = resolve(key);
                return resolved == null ? NO_ID : resolved;
            });
            return id == NO_ID ? null : id;
        }

        @Override
        public Material materialOf(int stateId) {
            try {
                if (stateByIdMethod == null) {
                    stateByIdMethod = MinecraftReflection.getBlockClass().getMethod("stateById", int.class);
                }
                Object state = stateByIdMethod.invoke(null, stateId);
                return state == null ? null : WrappedBlockData.fromHandle(state).getType();
            } catch (ReflectiveOperationException | LinkageError | RuntimeException exception) {
                throw new StateIdsUnavailableException("Block.stateById is not available on this server.", exception);
            }
        }

        private Integer resolve(Material material) {
            if (!material.isBlock()) {
                return null;
            }
            try {
                Object handle = WrappedBlockData.createData(material).getHandle();
                if (blockStateIdMethod == null) {
                    blockStateIdMethod = MinecraftReflection.getBlockClass().getMethod("getId", handle.getClass().getSuperclass() == Object.class ? handle.getClass() : findStateClass(handle.getClass()));
                }
                int id = (Integer) blockStateIdMethod.invoke(null, handle);
                return id < 0 ? null : id;
            } catch (NoSuchMethodException exception) {
                throw new StateIdsUnavailableException("Block.getId is not available on this server.", exception);
            } catch (ReflectiveOperationException | RuntimeException exception) {
                return null;
            }
        }

        private static Class<?> findStateClass(Class<?> type) {
            for (Method method : MinecraftReflection.getBlockClass().getMethods()) {
                if (method.getName().equals("getId")
                    && method.getParameterCount() == 1
                    && method.getParameterTypes()[0].isAssignableFrom(type)
                    && java.lang.reflect.Modifier.isStatic(method.getModifiers())) {
                    return method.getParameterTypes()[0];
                }
            }
            return type;
        }
    }
}
