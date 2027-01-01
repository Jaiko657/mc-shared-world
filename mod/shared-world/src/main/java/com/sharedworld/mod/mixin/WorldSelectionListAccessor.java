package com.sharedworld.mod.mixin;

import net.minecraft.client.gui.screens.worldselection.WorldSelectionList;
import net.minecraft.world.level.storage.LevelSummary;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.List;
import java.util.concurrent.CompletableFuture;

@Mixin(WorldSelectionList.class)
public interface WorldSelectionListAccessor {

    @Invoker("reloadWorldList")
    void sharedworld$reloadWorldList();

    /** The scan of the saves folder, which may still be running. */
    @Accessor("pendingLevels")
    CompletableFuture<List<LevelSummary>> sharedworld$pendingLevels();
}
