package com.sharedworld.mod.client;

import com.sharedworld.core.PlayerMessage;
import com.sharedworld.mod.Config;
import com.sharedworld.mod.SharedWorldMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/** Edits every value in {@link Config}. Each one gets a row with its label on
 *  the left and a text box or an on/off button on the right. */
public final class ConfigScreen extends SharedScreen {

    private static final int TOP = 28;
    private static final int ROW_HEIGHT = 22;
    private static final int FIELD_WIDTH = 160;

    private final Screen parent;
    /** What the player has typed so far. Kept when the window is resized. */
    private final Map<Config.Value<?>, String> edited = new LinkedHashMap<>();
    private Button doneButton;

    public ConfigScreen(Screen parent) {
        super(Component.translatable("sharedworld.config.title"));
        this.parent = parent;
        for (Config.Value<?> value : Config.values()) {
            edited.put(value, String.valueOf(value.get()));
        }
    }

    private int left() { return Math.max(8, this.width / 2 - 200); }

    private int right() { return Math.min(this.width - 8, this.width / 2 + 200); }

    private static Component label(Config.Value<?> value) {
        return Component.translatable("sharedworld.config." + value.key);
    }

    @Override
    protected void init() {
        int x = right() - FIELD_WIDTH;
        int y = TOP;
        for (Config.Value<?> value : Config.values()) {
            if (value.get() instanceof Boolean) {
                addRenderableWidget(Button.builder(onOff(edited.get(value)), button -> {
                    edited.put(value, String.valueOf(!Boolean.parseBoolean(edited.get(value))));
                    button.setMessage(onOff(edited.get(value)));
                }).bounds(x, y, FIELD_WIDTH, 20).build());
            } else {
                EditBox box = new EditBox(this.font, x + 1, y + 1, FIELD_WIDTH - 2, 18, label(value));
                box.setMaxLength(512);
                box.setValue(edited.get(value));
                box.setResponder(text -> {
                    edited.put(value, text);
                    updateDone();
                });
                addRenderableWidget(box);
            }
            y += ROW_HEIGHT;
        }

        int by = this.height - 26;
        doneButton = addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, b -> save())
                .bounds(this.width / 2 - 154, by, 150, 20).build());
        addRenderableWidget(Button.builder(CommonComponents.GUI_CANCEL, b -> onClose())
                .bounds(this.width / 2 + 4, by, 150, 20).build());
        updateDone();
    }

    private static Component onOff(String value) {
        return Boolean.parseBoolean(value) ? CommonComponents.OPTION_ON : CommonComponents.OPTION_OFF;
    }

    private void updateDone() {
        if (doneButton != null) {
            doneButton.active = edited.keySet().stream().allMatch(this::isValid);
        }
    }

    private boolean isValid(Config.Value<?> value) {
        if (!(value.get() instanceof Integer)) return true;
        try {
            int number = Integer.parseInt(edited.get(value).trim());
            return number >= value.min && number <= value.max;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private void save() {
        edited.forEach((value, text) -> {
            if (value.get() instanceof Boolean) {
                ((Config.Value<Boolean>) value).set(Boolean.parseBoolean(text));
            } else if (value.get() instanceof Integer) {
                ((Config.Value<Integer>) value).set(Integer.parseInt(text.trim()));
            } else {
                ((Config.Value<String>) value).set(text.trim());
            }
        });
        try {
            Config.save();
        } catch (IOException e) {
            SharedWorldMod.LOGGER.error("Could not save the settings", e);
            SharedWorldMod.toast("Shared World — settings not saved",
                    PlayerMessage.of(e));
        }
        SharedWorldMod.probeServer();
        onClose();
    }

    @Override
    public void onClose() {
        Minecraft.getInstance().setScreen(parent);
    }

    @Override
    protected void draw(GuiGraphics g, int mouseX, int mouseY) {
        g.drawCenteredString(this.font, this.title, this.width / 2, 12, 0xFFFFFFFF);
        int y = TOP + 6;
        for (Config.Value<?> value : Config.values()) {
            g.drawString(this.font, label(value), left(), y,
                    isValid(value) ? 0xFFCCCCCC : 0xFFFF5555, true);
            y += ROW_HEIGHT;
        }
    }
}
