package com.andrews.archivedownloader.wrapper.gui;

import com.andrews.archivedownloader.wrapper.client.UiMinecraftClient;
import com.andrews.archivedownloader.wrapper.text.UiText;

//? >=26.1 {
import net.minecraft.client.gui.GuiGraphicsExtractor;
//? } else {
 /*import net.minecraft.client.gui.GuiGraphics;
*///? }

import net.minecraft.client.gui.components.EditBox;

public abstract class UiTextFieldBase extends EditBox {
    protected UiTextFieldBase(UiMinecraftClient client, int x, int y, int width, int height, UiText text) {
        super(client.font(), x, y, width, height, text.nativeComponent());
    }

    //? >=26.4 {
    // 26.4 dropped mouse/delta from the extract chain; keep the coordinates passed to render(),
    // which may be adjusted for scrolled panels, and fall back to the extractor's own.
    private boolean hasRenderMouse;
    private int renderMouseX;
    private int renderMouseY;
    private float renderDelta;
    //?}

    public final void render(UiRenderContext context, int mouseX, int mouseY, float delta) {
        //? >=26.4 {
        hasRenderMouse = true;
        renderMouseX = mouseX;
        renderMouseY = mouseY;
        renderDelta = delta;
        try {
            super.extractRenderState(context.graphics());
        } finally {
            hasRenderMouse = false;
        }
        //? } else if >=26.1 {
        /*super.extractRenderState(context.graphics(), mouseX, mouseY, delta);
        *///? } else {
        /*super.render(context.graphics(), mouseX, mouseY, delta);
        *///? }
    }

    //? >=26.4 {
    @Override
    public final void extractWidgetRenderState(GuiGraphicsExtractor context) {
        if (hasRenderMouse) {
            renderWidget(UiRenderContext.from(context), renderMouseX, renderMouseY, renderDelta);
        } else {
            renderWidget(UiRenderContext.from(context), context.mouseX(), context.mouseY(), context.partialTicks());
        }
    }
    //? } else if >=26.1 {
    /*@Override
    public final void extractWidgetRenderState(GuiGraphicsExtractor context, int mouseX, int mouseY, float delta) {
        renderWidget(UiRenderContext.from(context), mouseX, mouseY, delta);
    }
    *///? } else {
     /*@Override
     public final void renderWidget(GuiGraphics context, int mouseX, int mouseY, float delta) {
         renderWidget(UiRenderContext.from(context), mouseX, mouseY, delta);
     }
    *///? }

    protected abstract void renderWidget(UiRenderContext context, int mouseX, int mouseY, float delta);
}
