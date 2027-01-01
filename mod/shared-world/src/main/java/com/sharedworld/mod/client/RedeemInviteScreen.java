package com.sharedworld.mod.client;

import com.sharedworld.core.PlayerMessage;
import com.sharedworld.core.SyncClient;
import com.sharedworld.core.SyncException;
import com.sharedworld.core.protocol.Protocol;
import com.sharedworld.mod.Config;
import com.sharedworld.mod.SharedWorldMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * Recipient view: take a 5-digit invite code from another user and ask the
 * server to add the calling user as a player on the corresponding world.
 * The world then appears in the browser list — the recipient still has to
 * click "Get a copy" to download it (deliberately separate, per the design).
 */
public final class RedeemInviteScreen extends SharedScreen {

    private final Screen parent;
    private final Runnable onSuccess; // refreshes the parent list

    private EditBox codeBox;
    private Button submitBtn;
    private volatile String error = null;
    private volatile boolean submitting = false;

    public RedeemInviteScreen(Screen parent, Runnable onSuccess) {
        super(Component.literal("Redeem invite code"));
        this.parent = parent;
        this.onSuccess = onSuccess;
    }

    @Override
    protected void init() {
        int cx = this.width / 2;
        int by = this.height - 36;

        codeBox = new EditBox(this.font, cx - 80, this.height / 2 - 10, 160, 22,
                Component.literal("Code"));
        codeBox.setHint(Component.literal("5-digit code"));
        codeBox.setMaxLength(5);
        codeBox.setResponder(v -> {
            String digits = v.replaceAll("[^0-9]", "");
            if (!digits.equals(v)) {
                codeBox.setValue(digits); // comes back here with only digits
                return;
            }
            if (submitBtn != null) submitBtn.active = v.length() == 5 && !submitting;
        });
        addRenderableWidget(codeBox);
        setInitialFocus(codeBox);

        submitBtn = Button.builder(
                Component.literal("Redeem"),
                b -> submit()
        ).bounds(cx - 160, by, 150, 20).build();
        submitBtn.active = false;
        addRenderableWidget(submitBtn);

        addRenderableWidget(Button.builder(
                Component.literal("Cancel"),
                b -> Minecraft.getInstance().setScreen(parent)
        ).bounds(cx + 10, by, 150, 20).build());
    }

    //? if >=1.21.9 {
    /*@Override
    public boolean keyPressed(net.minecraft.client.input.KeyEvent event) {
        return submitOnEnter(event.key()) || super.keyPressed(event);
    }
    *///?} else {
    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        return submitOnEnter(keyCode) || super.keyPressed(keyCode, scanCode, modifiers);
    }
    //?}

    private boolean submitOnEnter(int keyCode) {
        boolean enter = keyCode == 257 || keyCode == 335;
        if (!enter || submitBtn == null || !submitBtn.active) return false;
        submit();
        return true;
    }

    private void submit() {
        if (submitting) return;
        submitting = true;
        submitBtn.active = false;
        error = null;
        String code = codeBox.getValue();
        Thread t = new Thread(() -> {
            try {
                SyncClient client = Config.syncClient();
                Protocol.InviteRedeemResponse resp = client.redeemInvite(code);
                SharedWorldMod.toast("Shared World — added",
                        "You can now access " + resp.display_name() + ".");
                Minecraft.getInstance().execute(() -> {
                    if (onSuccess != null) onSuccess.run();
                    Minecraft.getInstance().setScreen(parent);
                });
            } catch (Exception e) {
                SharedWorldMod.LOGGER.warn("Redeem failed", e);
                Minecraft.getInstance().execute(() -> {
                    error = e instanceof SyncException sync && sync.statusCode() == 404
                            ? "That code doesn't work. It may have been used or have run out. Ask for a new one."
                            : PlayerMessage.of(e);
                    submitting = false;
                    if (submitBtn != null) submitBtn.active = codeBox.getValue().length() == 5;
                });
            }
        }, "sharedworld-invite-redeem");
        t.setDaemon(true);
        t.start();
    }

    @Override
    protected void draw(GuiGraphics g, int mouseX, int mouseY) {
        int cx = this.width / 2;
        int top = this.height / 2 - 60;
        g.drawCenteredString(this.font, this.title, cx, top, 0xFFFFFFFF);
        g.drawCenteredString(this.font,
                Component.literal("Paste the 5-digit code an owner shared with you."),
                cx, top + 14, 0xFFAAAAAA);

        if (submitting) {
            g.drawCenteredString(this.font,
                    Component.literal("Redeeming…"),
                    cx, this.height / 2 + 20, 0xFFFFEE55);
        } else if (error != null) {
            drawWrapped(g, error, this.height / 2 + 20, 0xFFFF6666);
        }
    }
}
