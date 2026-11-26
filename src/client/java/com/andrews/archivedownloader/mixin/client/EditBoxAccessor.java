package com.andrews.archivedownloader.mixin.client;

import net.minecraft.client.gui.components.EditBox;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(EditBox.class)
public interface EditBoxAccessor {
    @Accessor("highlightPos")
    int getHighlightPos();

    @Accessor("displayPos")
    int getDisplayPos();
}
