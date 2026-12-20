package com.soymods.oreveil.obfuscation.transport;

import com.soymods.oreveil.config.OreveilConfig;
import java.util.Arrays;

/**
 * Decides what a player still needs after a chunk packet has gone out.
 *
 * <p>A cleaned packet already shows every ore as its host block, so nothing is
 * sent for it unless it lies within the player's reveal range, and then only
 * for its exposed ores. A packet that could not be cleaned is corrected block
 * by block.
 */
final class ChunkFollowUp {
    enum Plan {
        /** The packet is right as sent. */
        NONE,
        /** Show the real block for the exposed ores within reveal range. */
        REVEAL_EXPOSED,
        /** The packet may still carry ores or lack fake ore: correct every indexed block. */
        CORRECT_EVERY_BLOCK
    }

    private ChunkFollowUp() {
    }

    /**
     * @param hidden the ores the rewrite hid, or null when the packet was not fully cleaned
     */
    static Plan plan(
        ChunkPacketBlockRewriter.HiddenOres hidden,
        OreveilConfig config,
        int playerChunkX,
        int playerChunkZ,
        int chunkX,
        int chunkZ
    ) {
        if (hidden == null) {
            return Plan.CORRECT_EVERY_BLOCK;
        }
        if (hidden.size() == 0 || !config.revealOnExposure() || config.exposedOreRevealChunkRadius() < 0) {
            return Plan.NONE;
        }
        // One chunk of slack: the player may cross a border before the reveal runs.
        int reach = config.exposedOreRevealChunkRadius() + 1;
        return Math.abs(playerChunkX - chunkX) <= reach && Math.abs(playerChunkZ - chunkZ) <= reach
            ? Plan.REVEAL_EXPOSED
            : Plan.NONE;
    }

    /**
     * The hidden ores worth checking for a reveal, for a player standing at the
     * given chunk and height when the reveal runs: none if the chunk is outside
     * the reveal radius, otherwise those within the vertical reveal radius.
     *
     * @return packed local positions (see {@link ChunkPacketBlockRewriter#packLocal})
     */
    static int[] revealCandidates(
        ChunkPacketBlockRewriter.HiddenOres hidden,
        OreveilConfig config,
        int playerChunkX,
        int playerChunkZ,
        int playerY,
        int chunkX,
        int chunkZ
    ) {
        int radius = config.exposedOreRevealChunkRadius();
        if (!config.revealOnExposure()
            || Math.abs(playerChunkX - chunkX) > radius
            || Math.abs(playerChunkZ - chunkZ) > radius) {
            return new int[0];
        }
        int verticalRadius = config.exposedOreRevealVerticalRadiusBlocks();
        int[] candidates = new int[hidden.size()];
        int count = 0;
        for (int i = 0; i < hidden.size(); i++) {
            int packed = hidden.position(i);
            if (Math.abs(ChunkPacketBlockRewriter.unpackY(packed) - playerY) <= verticalRadius) {
                candidates[count++] = packed;
            }
        }
        return Arrays.copyOf(candidates, count);
    }
}
