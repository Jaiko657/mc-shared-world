package com.sharedworld.mod.mixin;

import net.minecraft.client.gui.screens.worldselection.EditWorldScreen;
import net.minecraft.world.level.storage.LevelStorageSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(EditWorldScreen.class)
public interface EditWorldScreenAccessor {

    @Accessor("levelAccess")
    LevelStorageSource.LevelStorageAccess sharedworld$levelAccess();
}
