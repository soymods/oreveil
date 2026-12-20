package com.soymods.oreveil.obfuscation.transport;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.soymods.oreveil.config.OreveilConfig;
import com.soymods.oreveil.config.OreveilWorldGenerationConfig;
import com.soymods.oreveil.config.XrayProfile;
import java.util.EnumMap;
import java.util.EnumSet;
import org.bukkit.Material;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

/**
 * Guards against the follow-up that used to resend every hidden ore of every
 * delivered chunk: about 215,000 block updates for one teleport.
 */
final class ChunkFollowUpTest {
    private static final OreveilConfig DEFAULTS = config(true, 2, 64);

    @Test
    void sendsNothingForACleanChunkOutsideTheRevealRange() {
        // Most of a teleport's chunks: they arrive clean and far from the player.
        assertEquals(ChunkFollowUp.Plan.NONE, ChunkFollowUp.plan(hidden(pack(1, 10, 1)), DEFAULTS, 0, 0, 8, -6));
        assertEquals(ChunkFollowUp.Plan.NONE, ChunkFollowUp.plan(hidden(pack(1, 10, 1)), DEFAULTS, 0, 0, 4, 0));
    }

    @Test
    void sendsNothingForACleanChunkWithoutOres() {
        assertEquals(ChunkFollowUp.Plan.NONE, ChunkFollowUp.plan(hidden(), DEFAULTS, 0, 0, 0, 0));
    }

    @Test
    void sendsNothingWhenExposedOresAreNeverRevealed() {
        assertEquals(
            ChunkFollowUp.Plan.NONE,
            ChunkFollowUp.plan(hidden(pack(1, 10, 1)), config(false, 2, 64), 0, 0, 0, 0)
        );
    }

    @Test
    void revealsExposedOresOfACleanChunkNearThePlayer() {
        assertEquals(ChunkFollowUp.Plan.REVEAL_EXPOSED, ChunkFollowUp.plan(hidden(pack(1, 10, 1)), DEFAULTS, 0, 0, 2, -2));
        // One chunk of slack for a player about to cross a border.
        assertEquals(ChunkFollowUp.Plan.REVEAL_EXPOSED, ChunkFollowUp.plan(hidden(pack(1, 10, 1)), DEFAULTS, 0, 0, 3, 0));
    }

    @Test
    void correctsEveryBlockOfAChunkThatWasNotCleaned() {
        assertEquals(ChunkFollowUp.Plan.CORRECT_EVERY_BLOCK, ChunkFollowUp.plan(null, DEFAULTS, 0, 0, 9, 9));
    }

    @Test
    void checksOnlyOresWithinTheVerticalRevealRange() {
        ChunkPacketBlockRewriter.HiddenOres hidden = hidden(pack(1, -60, 1), pack(2, 20, 2), pack(3, 84, 3), pack(4, 85, 4));

        assertArrayEquals(
            new int[] {pack(2, 20, 2), pack(3, 84, 3)},
            ChunkFollowUp.revealCandidates(hidden, DEFAULTS, 0, 0, 20, 1, 1)
        );
    }

    @Test
    void checksNothingOnceThePlayerHasMovedOutOfRange() {
        ChunkPacketBlockRewriter.HiddenOres hidden = hidden(pack(2, 20, 2));

        assertArrayEquals(new int[0], ChunkFollowUp.revealCandidates(hidden, DEFAULTS, 0, 0, 20, 3, 0));
    }

    private static int pack(int x, int y, int z) {
        return ChunkPacketBlockRewriter.packLocal(x, y, z);
    }

    private static ChunkPacketBlockRewriter.HiddenOres hidden(int... positions) {
        ChunkPacketBlockRewriter.HiddenOres hidden = new ChunkPacketBlockRewriter.HiddenOres();
        for (int position : positions) {
            hidden.add(position);
        }
        return hidden;
    }

    private static OreveilConfig config(boolean revealOnExposure, int chunkRadius, int verticalRadius) {
        EnumMap<World.Environment, Material> defaults = new EnumMap<>(World.Environment.class);
        defaults.put(World.Environment.NORMAL, Material.STONE);
        return new OreveilConfig(
            true,
            revealOnExposure,
            true,
            chunkRadius,
            verticalRadius,
            64,
            0,
            false,
            XrayProfile.BALANCED,
            64,
            0L,
            "AUTO",
            EnumSet.of(Material.DIAMOND_ORE),
            EnumSet.of(Material.AIR),
            EnumSet.noneOf(Material.class),
            defaults,
            new EnumMap<>(Material.class),
            new OreveilWorldGenerationConfig(false, "oreveil", World.Environment.NORMAL, true, true, null, 0L, 18, 8, 0.02D)
        );
    }
}
