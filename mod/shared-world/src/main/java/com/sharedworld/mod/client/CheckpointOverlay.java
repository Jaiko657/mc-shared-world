package com.sharedworld.mod.client;

import com.sharedworld.mod.CheckpointScheduler;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;

/**
 * Bottom-right HUD overlay for checkpoint activity. Renders two brief
 * flashes — one when a checkpoint upload begins, one when it ends — and
 * stays hidden during the upload itself.
 *
 * <p>Previously the overlay rendered a continuously-pulsing
 * "Uploading checkpoint…" label for the full ~3 s upload window, which
 * pulled attention away from gameplay without telling the player
 * anything new. The two-flash pattern preserves the "I know something
 * happened" signal without the persistent visual noise.
 *
 * <p>Three states render here, all read from
 * {@link CheckpointScheduler}'s timestamps:
 * <ul>
 *   <li>Within {@link #FLASH_MILLIS} of a start → "Checkpointing…"</li>
 *   <li>Within {@link #FLASH_MILLIS} of a successful finish →
 *       "Checkpoint saved"</li>
 *   <li>Within {@link #FLASH_MILLIS} of a failure → "Checkpoint failed"
 *       (red)</li>
 * </ul>
 * Otherwise the overlay is invisible.
 */
public final class CheckpointOverlay {

    /** How long each flash stays on screen (with a fade-in/fade-out). */
    private static final long FLASH_MILLIS = 1500L;
    private static final int  MARGIN       = 10;

    private static final Component LABEL_STARTING =
            Component.literal("Checkpointing…");
    private static final Component LABEL_SAVED =
            Component.literal("Checkpoint saved");
    private static final Component LABEL_FAILED =
            Component.literal("Checkpoint failed")
                    .copy().withStyle(ChatFormatting.RED);

    private CheckpointOverlay() {}

    public static void onHudRender(GuiGraphics g) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.options.hideGui) return;

        long now = System.currentTimeMillis();
        long started  = CheckpointScheduler.lastStartAtMillis();
        long finished = CheckpointScheduler.lastFinishAtMillis();
        long failed   = CheckpointScheduler.lastFailureAtMillis();

        // Latest terminal event of the most recent checkpoint cycle —
        // whichever of finish/failure is more recent and is also after
        // the start.
        long terminal = Math.max(finished, failed);

        Component label;
        long age;
        if (terminal > started && terminal > 0 && (age = now - terminal) <= FLASH_MILLIS) {
            label = (failed >= finished) ? LABEL_FAILED : LABEL_SAVED;
        } else if (started > 0 && (age = now - started) <= FLASH_MILLIS && terminal < started) {
            label = LABEL_STARTING;
        } else {
            return;
        }

        // Triangular fade: 0 -> 1 -> 0 across FLASH_MILLIS.
        float t = (float) age / (float) FLASH_MILLIS;
        float alpha = (t < 0.15f) ? (t / 0.15f)
                    : (t > 0.85f) ? ((1f - t) / 0.15f)
                    : 1f;
        if (alpha <= 0f) return;
        int a = Math.max(0, Math.min(255, (int) (alpha * 255))) & 0xFF;
        // White text by default; the LABEL_FAILED component carries its
        // own red style which the font renderer respects.
        int color = (a << 24) | 0x00FFFFFF;

        Font font = mc.font;
        int textWidth = font.width(label);
        int x = g.guiWidth()  - textWidth - MARGIN;
        int y = g.guiHeight() - font.lineHeight - MARGIN;
        g.drawString(font, label, x, y, color, true);
    }
}
