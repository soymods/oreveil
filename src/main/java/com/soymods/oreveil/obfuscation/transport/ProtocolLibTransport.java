package com.soymods.oreveil.obfuscation.transport;

import com.soymods.oreveil.compat.ServerCompatibility;
import com.comphenix.protocol.PacketType;
import com.comphenix.protocol.ProtocolLibrary;
import com.comphenix.protocol.ProtocolManager;
import com.comphenix.protocol.events.ListenerPriority;
import com.comphenix.protocol.events.PacketAdapter;
import com.comphenix.protocol.events.PacketContainer;
import com.comphenix.protocol.events.PacketEvent;
import com.comphenix.protocol.wrappers.BlockPosition;
import com.comphenix.protocol.wrappers.MultiBlockChangeInfo;
import com.comphenix.protocol.wrappers.WrappedLevelChunkData;
import com.comphenix.protocol.wrappers.WrappedBlockData;
import com.soymods.oreveil.config.OreveilConfig;
import com.soymods.oreveil.obfuscation.ObfuscationMetrics;
import com.soymods.oreveil.util.OreveilScheduler;
import com.soymods.oreveil.world.AuthoritativeWorldModel;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.logging.Logger;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/**
 * ProtocolLib-backed transport. Chunk packets leave with every protected ore
 * replaced by its host block, so the only follow-up a clean chunk needs is to
 * reveal the exposed ores within the viewer's reveal range. Chunks that could
 * not be cleaned fall back to per-block correction. Direct and multi-block
 * updates are rewritten as they are sent.
 */
public final class ProtocolLibTransport implements ObfuscationTransport {
    private final BlockUpdateSyncTransport fallback;
    private final Plugin plugin;
    private final Logger logger;
    private final AuthoritativeWorldModel worldModel;
    private final ObfuscationMetrics metrics;
    private final ServerCompatibility compatibility;
    private final OreveilScheduler scheduler;
    private final ChunkPacketBlockRewriter chunkRewriter;
    private ProtocolManager protocolManager;
    private OreveilConfig config;
    private BiFunction<Block, Player, Material> materialResolver;
    private PacketAdapter packetAdapter;
    private boolean warnedMultiBlockRewriteFailure;
    private boolean warnedChunkRewriteFailure;
    private boolean warnedChunkParseFailure;
    private boolean chunkPacketRewriteDisabled;
    private String chunkPacketRewriteDisabledReason;

    public ProtocolLibTransport(
        Plugin plugin,
        Logger logger,
        AuthoritativeWorldModel worldModel,
        ObfuscationMetrics metrics,
        ServerCompatibility compatibility
    ) {
        this.plugin = plugin;
        this.fallback = new BlockUpdateSyncTransport(plugin, logger, metrics, compatibility);
        this.logger = logger;
        this.worldModel = worldModel;
        this.metrics = metrics;
        this.compatibility = compatibility;
        this.scheduler = plugin instanceof com.soymods.oreveil.bootstrap.OreveilPlugin oreveilPlugin
            ? oreveilPlugin.scheduler()
            : new OreveilScheduler(plugin, plugin.getLogger());
        this.chunkRewriter = new ChunkPacketBlockRewriter(AuthoritativeWorldModel.saltHosts());
    }

    @Override
    public void start(OreveilConfig config, BiFunction<Block, Player, Material> materialResolver) {
        this.config = config;
        this.materialResolver = materialResolver;
        this.protocolManager = ProtocolLibrary.getProtocolManager();
        this.chunkPacketRewriteDisabled = false;
        this.chunkPacketRewriteDisabledReason = null;
        fallback.start(config, materialResolver);
        if (!compatibility.supportsChunkPacketRewrite()) {
            disableChunkPacketRewrite("The " + compatibility.adapterName() + " compatibility adapter does not support this server's MAP_CHUNK format.");
        } else if (!supportsLevelChunkDataAccess()) {
            disableChunkPacketRewrite("ProtocolLib does not expose MAP_CHUNK buffer access on this version.");
        }
        registerPacketListener();
        logger.info("ProtocolLib transport selected. Rewriting outbound chunks and block updates.");
    }

    @Override
    public void stop() {
        unregisterPacketListener();
        fallback.stop();
        this.config = null;
        this.materialResolver = null;
        this.protocolManager = null;
    }

    @Override
    public void reload(OreveilConfig config, BiFunction<Block, Player, Material> materialResolver) {
        this.config = config;
        this.materialResolver = materialResolver;
        fallback.reload(config, materialResolver);
    }

    @Override
    public void syncBlock(Block block, BiFunction<Block, Player, Material> materialResolver, int radiusBlocks) {
        fallback.syncBlock(block, materialResolver, radiusBlocks);
    }

    @Override
    public void syncBlockToPlayer(Player player, Block block, BiFunction<Block, Player, Material> materialResolver) {
        fallback.syncBlockToPlayer(player, block, materialResolver);
    }

    @Override
    public boolean handlesChunkDelivery() {
        return true;
    }

    @Override
    public ChunkRewriteStatus chunkRewriteStatus() {
        if (chunkPacketRewriteDisabled) {
            return ChunkRewriteStatus.disabled(chunkPacketRewriteDisabledReason == null
                ? "Chunk packet rewrite was disabled for this runtime."
                : chunkPacketRewriteDisabledReason);
        }
        return ChunkRewriteStatus.active("ProtocolLib MAP_CHUNK rewrite probe passed.");
    }

    @Override
    public String name() {
        return "PROTOCOLLIB";
    }

    private void registerPacketListener() {
        if (protocolManager == null) {
            return;
        }

        packetAdapter = new PacketAdapter(
            plugin,
            ListenerPriority.NORMAL,
            PacketType.Play.Server.BLOCK_CHANGE,
            PacketType.Play.Server.MULTI_BLOCK_CHANGE,
            PacketType.Play.Server.MAP_CHUNK
        ) {
            @Override
            public void onPacketSending(PacketEvent event) {
                if (config == null || materialResolver == null) {
                    return;
                }

                PacketType packetType = event.getPacketType();
                if (packetType == PacketType.Play.Server.BLOCK_CHANGE) {
                    rewriteBlockChange(event);
                    return;
                }

                if (packetType == PacketType.Play.Server.MULTI_BLOCK_CHANGE) {
                    rewriteMultiBlockChange(event);
                    return;
                }

                if (packetType == PacketType.Play.Server.MAP_CHUNK) {
                    handleChunkPacket(event);
                }
            }
        };

        protocolManager.addPacketListener(packetAdapter);
    }

    private void unregisterPacketListener() {
        if (protocolManager != null && packetAdapter != null) {
            protocolManager.removePacketListener(packetAdapter);
        }
        packetAdapter = null;
    }

    private void rewriteBlockChange(PacketEvent event) {
        PacketContainer packet = event.getPacket();
        Player player = event.getPlayer();
        BlockPosition position = packet.getBlockPositionModifier().read(0);
        Block block = player.getWorld().getBlockAt(position.getX(), position.getY(), position.getZ());
        Material visibleMaterial = materialResolver.apply(block, player);
        // A Material alone has no properties such as a stair's facing/shape or a
        // chest's facing/type. Replacing an unchanged block with createData()
        // would therefore send the default state and desynchronise client-side
        // collision from the server. Only replace blocks that Oreveil masks.
        if (visibleMaterial != block.getType()) {
            packet.getBlockData().write(0, WrappedBlockData.createData(visibleMaterial));
            metrics.recordBlockChangePacketRewrite();
        }
    }

    private void rewriteMultiBlockChange(PacketEvent event) {
        try {
            if (rewriteModernMultiBlockChange(event)) {
                return;
            }
            rewriteLegacyMultiBlockChange(event);
        } catch (RuntimeException exception) {
            metrics.recordMultiBlockRewriteFailure();
            if (!warnedMultiBlockRewriteFailure) {
                warnedMultiBlockRewriteFailure = true;
                logger.warning("Could not rewrite a multi-block change packet: " + exception.getMessage());
            }
        }
    }

    private boolean rewriteModernMultiBlockChange(PacketEvent event) {
        PacketContainer packet = event.getPacket();
        if (packet.getSectionPositions().size() <= 0
            || packet.getShortArrays().size() <= 0
            || packet.getBlockDataArrays().size() <= 0) {
            return false;
        }

        BlockPosition sectionPosition = packet.getSectionPositions().read(0);
        short[] positions = packet.getShortArrays().read(0);
        WrappedBlockData[] states = packet.getBlockDataArrays().read(0);
        if (sectionPosition == null || positions == null || states == null || positions.length == 0) {
            return true;
        }

        Player player = event.getPlayer();
        World world = player.getWorld();
        int rewrittenEntries = 0;
        int count = Math.min(positions.length, states.length);
        for (int i = 0; i < count; i++) {
            int packed = positions[i] & 0xFFFF;
            int x = (sectionPosition.getX() << 4) + ((packed >> 8) & 0xF);
            int y = (sectionPosition.getY() << 4) + (packed & 0xF);
            int z = (sectionPosition.getZ() << 4) + ((packed >> 4) & 0xF);
            Block block = world.getBlockAt(x, y, z);
            Material visibleMaterial = materialResolver.apply(block, player);
            if (states[i] == null || visibleMaterial != states[i].getType()) {
                states[i] = WrappedBlockData.createData(visibleMaterial);
                rewrittenEntries++;
            }
        }

        packet.getBlockDataArrays().write(0, states);
        metrics.recordMultiBlockPacketRewrite(rewrittenEntries);
        return true;
    }

    private void rewriteLegacyMultiBlockChange(PacketEvent event) {
        PacketContainer packet = event.getPacket();
        if (packet.getMultiBlockChangeInfoArrays().size() <= 0) {
            return;
        }

        MultiBlockChangeInfo[] changes = packet.getMultiBlockChangeInfoArrays().read(0);
        if (changes == null || changes.length == 0) {
            return;
        }

        Player player = event.getPlayer();
        World world = player.getWorld();
        int rewrittenEntries = 0;
        for (MultiBlockChangeInfo change : changes) {
            if (change == null) {
                continue;
            }

            Block block = change.getLocation(world).getBlock();
            Material visibleMaterial = materialResolver.apply(block, player);
            if (visibleMaterial != change.getData().getType()) {
                change.setData(WrappedBlockData.createData(visibleMaterial));
                rewrittenEntries++;
            }
        }
        packet.getMultiBlockChangeInfoArrays().write(0, changes);
        metrics.recordMultiBlockPacketRewrite(rewrittenEntries);
    }

    private void handleChunkPacket(PacketEvent event) {
        if (!config.obfuscationEnabled()) {
            return;
        }
        PacketContainer packet = event.getPacket();
        if (packet.getIntegers().size() < 2) {
            return;
        }

        int chunkX = packet.getIntegers().read(0);
        int chunkZ = packet.getIntegers().read(1);
        Player player = event.getPlayer();
        ChunkPacketBlockRewriter.HiddenOres hidden = rewriteChunkPacket(event, chunkX, chunkZ);
        Location location = player.getLocation();
        switch (ChunkFollowUp.plan(hidden, config, location.getBlockX() >> 4, location.getBlockZ() >> 4, chunkX, chunkZ)) {
            case CORRECT_EVERY_BLOCK -> {
                scheduleChunkPrime(player, chunkX, chunkZ, 1L);
                scheduleChunkPrime(player, chunkX, chunkZ, 4L);
            }
            case REVEAL_EXPOSED -> scheduleExposedOreReveal(player, player.getWorld(), chunkX, chunkZ, hidden);
            case NONE -> {
            }
        }
    }

    /**
     * Rewrites the chunk packet in place.
     *
     * @return the ores it hid, or null when the packet could not be fully cleaned
     */
    private ChunkPacketBlockRewriter.HiddenOres rewriteChunkPacket(PacketEvent event, int chunkX, int chunkZ) {
        if (chunkPacketRewriteDisabled) {
            return null;
        }

        try {
            PacketContainer packet = event.getPacket();
            if (packet.getLevelChunkData().size() <= 0) {
                disableChunkPacketRewrite("MAP_CHUNK packet shape is not exposed by this ProtocolLib/server version.");
                return null;
            }

            World world = event.getPlayer().getWorld();
            WrappedLevelChunkData.ChunkData chunkData = packet.getLevelChunkData().read(0);
            if (chunkData == null || chunkData.getBuffer() == null) {
                disableChunkPacketRewrite("MAP_CHUNK buffer is not exposed by this ProtocolLib/server version.");
                return null;
            }

            Map<Integer, Material> salt = config.saltedDistributionEnabled()
                ? worldModel.getSaltEntriesInChunk(world.getUID(), chunkX, chunkZ)
                : Map.of();
            ChunkPacketBlockRewriter.RewriteResult result = chunkRewriter.rewrite(
                chunkData.getBuffer(),
                world.getEnvironment(),
                compatibility.minBuildHeight(world),
                compatibility.maxBuildHeight(world),
                config,
                salt
            );

            if (result.failed()) {
                metrics.recordChunkRewriteFailure();
                if (!warnedChunkParseFailure) {
                    warnedChunkParseFailure = true;
                    logger.warning("Skipped one MAP_CHUNK rewrite because the chunk buffer could not be parsed: "
                        + result.failure().getMessage()
                        + " Future chunk packets will still be rewritten; repeated failures indicate an incompatible runtime packet layout.");
                }
                return null;
            }

            if (result.changed()) {
                chunkData.setBuffer(result.bytes());
                packet.getLevelChunkData().write(0, chunkData);
                metrics.recordChunkPacketRewrite(result.rewrittenEntries());
            }
            return result.clean() ? result.hidden() : null;
        } catch (LinkageError | RuntimeException exception) {
            disableChunkPacketRewrite("Runtime packet access failed: " + exception.getMessage());
            return null;
        }
    }

    /**
     * The packet hid every ore in the chunk. One tick later, after the chunk has
     * reached the client, show the real block for those the player may see.
     */
    private void scheduleExposedOreReveal(
        Player player,
        World world,
        int chunkX,
        int chunkZ,
        ChunkPacketBlockRewriter.HiddenOres hidden
    ) {
        scheduler.runForLater(player, () -> {
            OreveilConfig current = config;
            BiFunction<Block, Player, Material> resolver = materialResolver;
            if (current == null
                || resolver == null
                || !player.isOnline()
                || player.getWorld() != world
                || !world.isChunkLoaded(chunkX, chunkZ)) {
                return;
            }

            Location location = player.getLocation();
            int[] candidates = ChunkFollowUp.revealCandidates(
                hidden,
                current,
                location.getBlockX() >> 4,
                location.getBlockZ() >> 4,
                location.getBlockY(),
                chunkX,
                chunkZ
            );
            if (candidates.length == 0) {
                return;
            }

            metrics.recordChunkPacketPrimed();
            int baseX = chunkX << 4;
            int baseZ = chunkZ << 4;
            for (int packed : candidates) {
                int y = ChunkPacketBlockRewriter.unpackY(packed);
                Block block = world.getBlockAt(baseX + (packed & 0xF), y, baseZ + ((packed >> 4) & 0xF));
                Material type = block.getType();
                if (!worldModel.isProtectedOre(type)) {
                    continue;
                }
                Material visible = resolver.apply(block, player);
                if (visible == type) {
                    fallback.syncBlockToPlayer(player, block, (b, p) -> visible);
                    metrics.recordChunkPrimeCorrection();
                }
            }
        }, 1L);
    }

    private boolean supportsLevelChunkDataAccess() {
        try {
            PacketContainer.class.getMethod("getLevelChunkData");
            return true;
        } catch (NoSuchMethodException exception) {
            return false;
        }
    }

    private void disableChunkPacketRewrite(String reason) {
        chunkPacketRewriteDisabled = true;
        chunkPacketRewriteDisabledReason = reason;
        metrics.recordChunkRewriteFailure();
        if (!warnedChunkRewriteFailure) {
            warnedChunkRewriteFailure = true;
            logger.warning("ProtocolLib chunk packet rewrite disabled for this runtime. " + reason
                + " Oreveil will continue using chunk priming and block update sync fallback.");
        }
    }

    private void scheduleChunkPrime(Player player, int chunkX, int chunkZ, long delayTicks) {
        scheduler.runForLater(player, () -> {
            if (!player.isOnline()) {
                return;
            }

            World world = player.getWorld();
            if (!world.isChunkLoaded(chunkX, chunkZ)) {
                return;
            }

            Chunk chunk = world.getChunkAt(chunkX, chunkZ);
            primeChunkToPlayer(player, chunk);
            metrics.recordChunkPacketPrimed();
        }, delayTicks);
    }

    private void primeChunkToPlayer(Player player, Chunk chunk) {
        for (Block block : worldModel.getProtectedOreBlocksInChunk(chunk)) {
            Material visibleMaterial = materialResolver.apply(block, player);
            fallback.syncBlockToPlayer(player, block, (b, p) -> visibleMaterial);
            metrics.recordChunkPrimeCorrection();
        }
        for (Block block : worldModel.getSaltBlocksInChunk(chunk)) {
            Material visibleMaterial = materialResolver.apply(block, player);
            fallback.syncBlockToPlayer(player, block, (b, p) -> visibleMaterial);
            metrics.recordChunkPrimeCorrection();
        }
    }
}
