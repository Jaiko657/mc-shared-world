package com.sharedworld.mod.mixin;

import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.worldselection.SelectWorldScreen;
import net.minecraft.client.gui.screens.worldselection.WorldSelectionList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(SelectWorldScreen.class)
public interface SelectWorldScreenAccessor {

    @Accessor("list")
    WorldSelectionList sharedworld$list();

    //? if >=26.1 {
    /*@Accessor("playWorldButton")
    *///?} else
    @Accessor("selectButton")
    Button sharedworld$selectButton();

    //? if >=26.1 {
    /*@Accessor("playWorldButton")
    *///?} else
    @Accessor("selectButton")
    void sharedworld$setSelectButton(Button button);
}
