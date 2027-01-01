package com.sharedworld.mod.mixin;

import net.minecraft.client.gui.components.AbstractSelectionList;
import org.spongepowered.asm.mixin.Mixin;
//? if <1.20.3
/*import org.spongepowered.asm.mixin.gen.Accessor;*/
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(AbstractSelectionList.class)
public interface SelectionListAccessor {

    @Invoker("getRowTop")
    int sharedworld$rowTop(int index);

    //? if <1.20.3 {
    /*@Accessor("y0")
    int sharedworld$top();

    @Accessor("y1")
    int sharedworld$bottom();
    *///?}
}
