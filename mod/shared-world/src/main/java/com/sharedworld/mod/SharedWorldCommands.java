package com.sharedworld.mod;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.CommandContext;
import com.sharedworld.core.LocalCacheMetadata;
import com.sharedworld.core.SyncClient;
import com.sharedworld.core.protocol.Protocol;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.file.Path;

public final class SharedWorldCommands {

    private SharedWorldCommands() {}

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(
                Commands.literal("sharedworld")
                        .then(Commands.literal("share").executes(SharedWorldCommands::shareWorld))
                        .then(Commands.literal("status").executes(SharedWorldCommands::statusCommand))
        );
    }

    private static int shareWorld(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack src = ctx.getSource();
        MinecraftServer server = src.getServer();
        Path worldDir = server.getWorldPath(LevelResource.ROOT);

        try {
            LocalCacheMetadata existing = LocalCacheMetadata.read(worldDir);
            if (existing != null && existing.managed()) {
                src.sendFailure(Component.literal(
                        "This world is already a Shared World (id " + existing.world_id() + ")."));
                return 0;
            }

            String displayName = server.getWorldData().getLevelName();
            SyncClient client = Config.syncClient();
            Protocol.CreateWorldResponse resp = client.createWorld(displayName);

            LocalCacheMetadata meta = new LocalCacheMetadata(
                    resp.world_id(),
                    Config.SERVER_URL.get(),
                    displayName,
                    0L,
                    "",
                    true
            );
            ExternalMetadata.writeBoth(meta, worldDir);

            // Acquire the lease immediately so the first Save & Quit commits as v1
            // — otherwise the player would have to quit and re-open before the
            // upload pipeline runs.
            String account = Identity.account();
            String display = Identity.display();
            int hb  = Config.HEARTBEAT_INTERVAL_SECONDS.get();
            int lsc = Config.LEASE_SECONDS.get();
            long askedAt = System.nanoTime();
            var grant = client.acquireLeaseWithContract(
                    resp.world_id(), account, display, 0L, hb, lsc, WorldContent.current(), Protocol.API);
            LeaseManager.setActive(client, meta, grant, askedAt);

            src.sendSuccess(() -> Component.literal(
                    "Shared World registered: " + resp.world_id() +
                    ". Save & Quit to upload version 1."), true);
            return 1;
        } catch (IOException e) {
            SharedWorldMod.LOGGER.error("share: I/O error", e);
            src.sendFailure(Component.literal("Shared World share failed (I/O): " + e.getMessage()));
            return 0;
        } catch (Exception e) {
            SharedWorldMod.LOGGER.error("share: server error", e);
            src.sendFailure(Component.literal("Shared World share failed: " + e.getMessage()));
            return 0;
        }
    }

    private static int statusCommand(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack src = ctx.getSource();
        Path worldDir = src.getServer().getWorldPath(LevelResource.ROOT);

        try {
            LocalCacheMetadata meta = LocalCacheMetadata.read(worldDir);
            if (meta == null) {
                src.sendSuccess(() -> Component.literal("Not a Shared World."), false);
                return 0;
            }
            LeaseManager.Active active = LeaseManager.current();
            String leaseLine = active == null
                    ? "lease: none active locally"
                    : "lease: holding token, expires at epoch " + active.lease().expiresAtEpochSec();
            src.sendSuccess(() -> Component.literal(
                    "Shared World " + meta.world_id() +
                    " | local v" + meta.local_version() +
                    " | server: " + meta.server_url() +
                    " | " + leaseLine), false);
            return 1;
        } catch (IOException e) {
            src.sendFailure(Component.literal("Failed to read marker: " + e.getMessage()));
            return 0;
        }
    }
}
