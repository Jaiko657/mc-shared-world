package com.sharedworld.mod.client;

import com.sharedworld.core.LocalCacheMetadata;
import com.sharedworld.core.PlayerMessage;
import com.sharedworld.core.SyncClient;
import com.sharedworld.core.protocol.Protocol;
import com.sharedworld.mod.Config;
import com.sharedworld.mod.SharedWorldMod;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Server-side world catalogue. One row per world on the sync server,
 * with per-state coloring, live-ish auto-refresh, and a search filter.
 *
 * <p>Layout, top-to-bottom:
 * <ol>
 *   <li>Centered title.</li>
 *   <li>Status strip: pulsing dot + last-refresh age + search box.</li>
 *   <li>Scrollable-ish list: rows sized to fit the viewport; when more
 *       worlds exist than fit, a "{@code N more — type to filter}"
 *       hint replaces the last visible row.</li>
 *   <li>Refresh + Back at the bottom.</li>
 * </ol>
 *
 * <p>Each row has a left-edge color bar (state), bold display name,
 * version pill, dim subtitle (state-specific extra info: holder,
 * autosave, dirty owner), and a context-aware right-side button
 * ({@code Get a copy} / {@code Already local} / {@code Downloading…}).
 */
public final class SharedWorldsBrowserScreen extends SharedScreen {

    /** World-ids that have an in-flight download. Static (process-wide)
     *  so closing and reopening this screen, or resizing the window
     *  (which calls init() again), can't race a second download against
     *  the first. */
    private static final Set<String> DOWNLOADS_IN_FLIGHT = ConcurrentHashMap.newKeySet();
    /** Latest progress line per in-flight world download. Written from
     *  the download daemon thread, read from the render thread — a plain
     *  ConcurrentHashMap is enough; the render loop tolerates a stale
     *  read because it repaints every frame. */
    private static final java.util.concurrent.ConcurrentHashMap<String, String> DOWNLOAD_PROGRESS
            = new java.util.concurrent.ConcurrentHashMap<>();

    private static final int ROW_HEIGHT = 38;
    private static final int ROW_GAP    = 2;
    /** Preferred content column width. Clamped at runtime to fit the
     *  current screen so the panel doesn't run off either edge on
     *  smaller GUI scales. Accessed via {@link #colWidth()}. */
    private static final int COL_WIDTH_PREF = 560;
    private static final int COL_MARGIN     = 16;

    // Color palette — kept consistent with the dashboard's state pills.
    private static final int COLOR_BG          = 0xA0000000; // panel scrim
    private static final int COLOR_ROW         = 0x60FFFFFF & 0x40FFFFFF; // 0x40_FFFFFF
    private static final int COLOR_ROW_BG      = 0x60181C24;
    private static final int COLOR_ROW_HOVER   = 0x80303642;
    private static final int COLOR_BAR_LOCAL   = 0xFF4FA3FF; // blue
    private static final int COLOR_BAR_AVAIL   = 0xFF57C187; // green
    private static final int COLOR_BAR_LEASED  = 0xFFD4B85A; // yellow
    private static final int COLOR_BAR_DIRTY   = 0xFFE5736C; // red
    private static final int COLOR_TEXT        = 0xFFFFFFFF;
    private static final int COLOR_DIM         = 0xFFAAAAAA;
    private static final int COLOR_DIM_2       = 0xFF707888;
    private static final int COLOR_ACCENT      = 0xFF4FA3FF;
    private static final int COLOR_WARN        = 0xFFFFEE55;
    private static final int COLOR_ERROR       = 0xFFFF6666;

    private static final long AUTO_REFRESH_MILLIS = 10_000L;

    private final Screen parent;
    private List<Protocol.WorldsListItem> items = List.of();
    private Map<String, Path> localByWorldId = Map.of();
    private boolean loading = true;
    private String error = null;
    private long lastFetchAt = 0L;
    private long lastFetchKickedAt = 0L;
    private EditBox searchBox;
    private final Map<String, Button> rowButtons = new HashMap<>();

    public SharedWorldsBrowserScreen(Screen parent) {
        super(Component.literal("Shared Worlds"));
        this.parent = parent;
    }

    /** Effective content column width. Caps at the preferred width but
     *  always leaves a margin on each side so the panel never runs off
     *  the screen at small GUI scales. */
    private int colWidth() {
        return Math.min(COL_WIDTH_PREF, this.width - COL_MARGIN * 2);
    }

    @Override
    protected void init() {
        // Persist the search query across init() calls (resize, etc.).
        String prevQuery = searchBox == null ? "" : searchBox.getValue();

        this.clearWidgets();
        rowButtons.clear();

        int colLeft = this.width / 2 - colWidth() / 2;

        // Search box, top-right of the column.
        searchBox = new EditBox(this.font, colLeft + colWidth() - 180, 36, 180, 16,
                Component.literal("Search"));
        searchBox.setHint(Component.literal("Filter by name…").withStyle(ChatFormatting.DARK_GRAY));
        searchBox.setMaxLength(64);
        searchBox.setValue(prevQuery);
        searchBox.setResponder(s -> rebuildRowButtons());
        this.addRenderableWidget(searchBox);


        // Bottom action buttons.
        int by = this.height - 28;
        this.addRenderableWidget(Button.builder(
                Component.literal("Refresh"),
                b -> kickFetch(true)
        ).bounds(this.width / 2 - 154, by, 150, 20).build());
        this.addRenderableWidget(Button.builder(
                Component.literal("Back"),
                b -> Minecraft.getInstance().setScreen(parent)
        ).bounds(this.width / 2 + 4, by, 150, 20).build());

        // Redeem code lives top-right — never overlaps the row content or
        // the filter box, and stays visible at narrow GUI scales where the
        // previous bottom-left placement clipped off-screen.
        this.addRenderableWidget(Button.builder(
                Component.literal("Redeem code"),
                b -> Minecraft.getInstance().setScreen(
                        new RedeemInviteScreen(this, () -> kickFetch(true)))
        ).bounds(this.width - 100, 8, 92, 20).build());

        // Top-left. The only way into the settings on Fabric, whose mod list
        // has no config button of its own.
        this.addRenderableWidget(Button.builder(
                Component.literal("Settings"),
                b -> Minecraft.getInstance().setScreen(new ConfigScreen(this))
        ).bounds(8, 8, 70, 20).build());

        // First-time load.
        if (lastFetchAt == 0L && lastFetchKickedAt == 0L) {
            kickFetch(true);
        } else {
            rebuildRowButtons();
        }
    }

    private void kickFetch(boolean userInitiated) {
        long now = System.currentTimeMillis();
        if (now - lastFetchKickedAt < 500L) return; // debounce
        lastFetchKickedAt = now;
        if (userInitiated) {
            loading = true;
            error = null;
        }
        Thread t = new Thread(() -> {
            try {
                SyncClient client = Config.syncClient();
                Protocol.WorldsListResponse resp = client.listWorlds();
                Map<String, Path> local = scanLocal();
                Minecraft.getInstance().execute(() -> {
                    this.items = resp.worlds() == null ? List.of() : resp.worlds();
                    this.localByWorldId = local;
                    this.loading = false;
                    this.error = null;
                    this.lastFetchAt = System.currentTimeMillis();
                    rebuildRowButtons();
                });
            } catch (Exception e) {
                SharedWorldMod.LOGGER.warn("Browse Shared Worlds: list failed", e);
                Minecraft.getInstance().execute(() -> {
                    this.error = PlayerMessage.of(e);
                    this.loading = false;
                    rebuildRowButtons();
                });
            }
        }, "sharedworld-browse");
        t.setDaemon(true);
        t.start();
    }

    private static Map<String, Path> scanLocal() {
        // Single authoritative source: the external index keyed by world id.
        // Handles the lazy migration from the in-save marker on first call
        // after this feature ships — see ExternalMetadata.allLocal().
        return com.sharedworld.mod.ExternalMetadata.allLocal();
    }

    /** Filter+sort applied lazily so we don't store derived state. */
    private List<Protocol.WorldsListItem> visibleItems() {
        String q = searchBox == null ? "" : searchBox.getValue().trim().toLowerCase(Locale.ROOT);
        List<Protocol.WorldsListItem> out = new ArrayList<>();
        for (var it : items) {
            if (q.isEmpty() || it.display_name().toLowerCase(Locale.ROOT).contains(q)) {
                out.add(it);
            }
        }
        out.sort((a, b) -> a.display_name().compareToIgnoreCase(b.display_name()));
        return out;
    }

    /** Recompute the per-row action buttons (called when the list, the
     *  filter, or the in-flight download set changes). Buttons live on
     *  the screen widget tree; their click handlers are stable. */
    private void rebuildRowButtons() {
        for (Button b : rowButtons.values()) this.removeWidget(b);
        rowButtons.clear();

        int colLeft = this.width / 2 - colWidth() / 2;
        int listTop = 64;
        int listBottom = this.height - 36;
        int rowsFit = Math.max(0, (listBottom - listTop) / (ROW_HEIGHT + ROW_GAP));

        List<Protocol.WorldsListItem> vis = visibleItems();
        int rendered = Math.min(rowsFit, vis.size());
        for (int i = 0; i < rendered; i++) {
            Protocol.WorldsListItem item = vis.get(i);
            int y = listTop + i * (ROW_HEIGHT + ROW_GAP);

            boolean isLocal = localByWorldId.containsKey(item.world_id());
            boolean isDownloading = DOWNLOADS_IN_FLIGHT.contains(item.world_id());
            Component label;
            if (isDownloading) label = Component.literal("Downloading…");
            else if (isLocal)  label = Component.literal("Already local");
            else               label = Component.literal("Get a copy");

            boolean canInvite = Boolean.TRUE.equals(item.can_invite());
            int mainBtnWidth = canInvite ? 90 : 120;
            int mainBtnX = colLeft + colWidth() - mainBtnWidth - 4;
            Button b = Button.builder(label, btn -> {
                if (isLocal) {
                    Minecraft.getInstance().setScreen(parent);
                } else if (!DOWNLOADS_IN_FLIGHT.contains(item.world_id())) {
                    startDownload(item);
                }
            }).bounds(mainBtnX, y + (ROW_HEIGHT - 20) / 2, mainBtnWidth, 20).build();
            b.active = !isDownloading;
            this.addRenderableWidget(b);
            rowButtons.put(item.world_id(), b);

            if (canInvite) {
                Button inv = Button.builder(
                        Component.literal("Invite"),
                        btn -> Minecraft.getInstance().setScreen(
                                new GenerateInviteScreen(this, item.world_id(), item.display_name()))
                ).bounds(mainBtnX - 64, y + (ROW_HEIGHT - 20) / 2, 60, 20).build();
                this.addRenderableWidget(inv);
                rowButtons.put(item.world_id() + "#invite", inv);
            }
        }
    }

    @Override
    protected void draw(GuiGraphics g, int mouseX, int mouseY) {
        // Auto-refresh: kick a background fetch on a timer. The screen
        // doesn't block during this; the existing list keeps rendering
        // and gets swapped in atomically on the main thread.
        if (!loading && lastFetchAt > 0L
                && System.currentTimeMillis() - lastFetchAt > AUTO_REFRESH_MILLIS) {
            kickFetch(false);
        }

        Font font = this.font;
        int colLeft = this.width / 2 - colWidth() / 2;

        // Title.
        g.drawCenteredString(font, this.title, this.width / 2, 14, COLOR_TEXT);
        String serverLine = "on " + Config.SERVER_URL.get();
        g.drawCenteredString(font, Component.literal(serverLine), this.width / 2, 26, COLOR_DIM_2);

        // Status strip: live dot + age, left of the search box.
        drawStatusStrip(g, colLeft, 40);

        // Search box label.
        g.drawString(font, "Filter:", colLeft + colWidth() - 180 - 36, 40, COLOR_DIM, false);

        // List background panel.
        int listTop = 64;
        int listBottom = this.height - 36;
        g.fill(colLeft - 4, listTop - 4, colLeft + colWidth() + 4, listBottom + 4, 0x60000000);

        // Loading / error / empty states.
        if (loading && items.isEmpty()) {
            g.drawCenteredString(font,
                    Component.literal("Loading…"),
                    this.width / 2, listTop + 40, COLOR_WARN);
            return;
        }
        if (error != null) {
            g.drawCenteredString(font,
                    Component.literal("Couldn't load the list").withStyle(ChatFormatting.RED),
                    this.width / 2, listTop + 40, COLOR_ERROR);
            int y = drawWrapped(g, error, listTop + 54, COLOR_DIM);
            g.drawCenteredString(font,
                    Component.literal("The server's address and your token are under Settings."),
                    this.width / 2, y + 5, COLOR_DIM_2);
            return;
        }
        List<Protocol.WorldsListItem> vis = visibleItems();
        if (items.isEmpty()) {
            g.drawCenteredString(font,
                    Component.literal("No shared worlds on the server yet."),
                    this.width / 2, listTop + 40, COLOR_DIM);
            g.drawCenteredString(font, Component.literal("Mark a local world as shared "
                            + "to create one."),
                    this.width / 2, listTop + 54, COLOR_DIM_2);
            return;
        }
        if (vis.isEmpty()) {
            g.drawCenteredString(font,
                    Component.literal("No matches for \"" + searchBox.getValue() + "\""),
                    this.width / 2, listTop + 40, COLOR_DIM);
            return;
        }

        // Render rows.
        int rowsFit = (listBottom - listTop) / (ROW_HEIGHT + ROW_GAP);
        int rendered = Math.min(rowsFit, vis.size());
        for (int i = 0; i < rendered; i++) {
            Protocol.WorldsListItem item = vis.get(i);
            int y = listTop + i * (ROW_HEIGHT + ROW_GAP);
            drawRow(g, font, colLeft, y, item, mouseX, mouseY);
        }
        if (vis.size() > rendered) {
            int y = listTop + rendered * (ROW_HEIGHT + ROW_GAP) - 6;
            g.drawCenteredString(font,
                    Component.literal((vis.size() - rendered) + " more — type to filter"),
                    this.width / 2, y, COLOR_DIM_2);
        }
    }

    private void drawStatusStrip(GuiGraphics g, int x, int y) {
        // Pulsing accent dot.
        boolean alive = error == null;
        int color = alive ? COLOR_BAR_AVAIL : COLOR_BAR_DIRTY;
        float t = (System.currentTimeMillis() % 1600L) / 1600f;
        float alpha = 0.55f + 0.45f * (float) Math.sin(t * Math.PI * 2);
        int aColor = ((int) (alpha * 255) << 24) | (color & 0x00FFFFFF);
        g.fill(x, y + 5, x + 6, y + 11, aColor);

        // Age label.
        String when;
        if (loading) when = "refreshing…";
        else if (lastFetchAt == 0L) when = "—";
        else {
            long age = (System.currentTimeMillis() - lastFetchAt) / 1000L;
            when = age <= 1 ? "just now" : age + "s ago";
        }
        g.drawString(this.font, "Updated " + when, x + 10, y + 4,
                alive ? COLOR_DIM : COLOR_ERROR, false);
    }

    private void drawRow(GuiGraphics g, Font font, int x, int y,
                         Protocol.WorldsListItem item, int mouseX, int mouseY) {
        boolean isLocal = localByWorldId.containsKey(item.world_id());
        boolean isDownloading = DOWNLOADS_IN_FLIGHT.contains(item.world_id());
        boolean hovered = mouseX >= x && mouseX <= x + colWidth()
                && mouseY >= y && mouseY <= y + ROW_HEIGHT;

        // Row background.
        g.fill(x, y, x + colWidth(), y + ROW_HEIGHT, hovered ? COLOR_ROW_HOVER : COLOR_ROW_BG);

        // State color bar on the left edge.
        int barColor = COLOR_BAR_AVAIL;
        if (isLocal) barColor = COLOR_BAR_LOCAL;
        else if ("DIRTY".equals(item.state())) barColor = COLOR_BAR_DIRTY;
        else if ("LEASED".equals(item.state()) || "UPLOADING".equals(item.state())
                 || "COMMITTING".equals(item.state())) barColor = COLOR_BAR_LEASED;
        g.fill(x, y, x + 3, y + ROW_HEIGHT, barColor);

        // Title line: display name (bold-ish via shadow) + version pill.
        g.drawString(font, item.display_name(),
                x + 10, y + 6, COLOR_TEXT, true);
        String vPill = "v" + item.current_version();
        int pillW = font.width(vPill) + 8;
        int pillX = x + 10 + font.width(item.display_name()) + 8;
        int pillY = y + 5;
        g.fill(pillX, pillY, pillX + pillW, pillY + 11, 0x80303642);
        g.drawString(font, vPill, pillX + 4, pillY + 2, COLOR_DIM, false);

        // World ID, far right of title row, dimmed. Shifted further left
        // when an Invite button takes up the right-hand action strip.
        String wid = item.world_id();
        int widW = font.width(wid);
        int widRight = Boolean.TRUE.equals(item.can_invite()) ? 168 : 130;
        g.drawString(font, wid, x + colWidth() - widRight - widW, y + 6, COLOR_DIM_2, false);

        // Subtitle line: state-specific extra info.
        Component sub = subtitleFor(item, isLocal, isDownloading,
                isDownloading ? DOWNLOAD_PROGRESS.get(item.world_id()) : null);
        g.drawString(font, sub, x + 10, y + 22, COLOR_DIM, false);
    }

    private static Component subtitleFor(Protocol.WorldsListItem item, boolean isLocal,
                                         boolean isDownloading, String progressMsg) {
        if (isDownloading) {
            // Surface the live byte-progress message from WorldSync so the
            // user can see the download is making headway (not just frozen
            // on the world-list screen). Falls back to a generic label
            // until the first progress event arrives.
            String text = progressMsg == null || progressMsg.isBlank()
                    ? "Downloading…"
                    : progressMsg;
            return Component.literal(text).withStyle(ChatFormatting.AQUA);
        }
        if (isLocal) {
            return Component.literal("Local copy present · click to open the world list")
                    .withStyle(ChatFormatting.GRAY);
        }
        String state = item.state();
        if ("DIRTY".equals(state)) {
            String owner = item.recovery_owner_display();
            String text = owner == null
                    ? "Recovery pending — locked"
                    : "Recovery pending — " + owner + " has unsaved changes";
            return Component.literal(text).withStyle(ChatFormatting.RED);
        }
        if ("LEASED".equals(state) || "UPLOADING".equals(state) || "COMMITTING".equals(state)) {
            String holder = item.lease_owner_display_name();
            String text = holder == null
                    ? "Currently being played"
                    : holder + " is playing";
            return Component.literal(text).withStyle(ChatFormatting.YELLOW);
        }
        if (item.needsNewerMod()) {
            return Component.literal("Update the Shared World mod to play")
                    .withStyle(ChatFormatting.RED);
        }
        return Component.literal("Available · ready to download")
                .withStyle(ChatFormatting.GREEN);
    }

    private void startDownload(Protocol.WorldsListItem item) {
        if (item.needsNewerMod()) {
            Minecraft.getInstance().setScreen(new ModTooOldScreen(this, item.api_mod()));
            return;
        }
        if (!DOWNLOADS_IN_FLIGHT.add(item.world_id())) return;
        DOWNLOAD_PROGRESS.put(item.world_id(), "Starting…");
        rebuildRowButtons();
        SharedWorldMod.toast("Shared World — downloading",
                item.display_name() + " · v" + item.current_version());
        Thread t = new Thread(() -> {
            try {
                Path savesRoot = Minecraft.getInstance().getLevelSource().getBaseDir();
                Path saveDir = LocalUpdater.checkoutFresh(
                        savesRoot, item.world_id(), item.display_name(),
                        item.current_version(),
                        item.current_manifest_hash(),
                        msg -> DOWNLOAD_PROGRESS.put(item.world_id(), msg));

                WorldStateCache.invalidate(saveDir.getFileName().toString());
                SharedWorldMod.LOGGER.info("Downloaded shared world {} to {}",
                        item.world_id(), saveDir);
                SharedWorldMod.toast("Shared World — ready",
                        item.display_name() + " downloaded · v" + item.current_version());

                Minecraft.getInstance().execute(() -> {
                    DOWNLOADS_IN_FLIGHT.remove(item.world_id());
                    DOWNLOAD_PROGRESS.remove(item.world_id());
                    Minecraft mc = Minecraft.getInstance();
                    mc.setScreen(new net.minecraft.client.gui.screens.worldselection.SelectWorldScreen(
                            new net.minecraft.client.gui.screens.TitleScreen()));
                });
            } catch (Exception e) {
                SharedWorldMod.LOGGER.error("download failed for {}", item.world_id(), e);
                SharedWorldMod.toast("Shared World — download failed",
                        item.display_name() + ": " + PlayerMessage.of(e));
                Minecraft.getInstance().execute(() -> {
                    DOWNLOADS_IN_FLIGHT.remove(item.world_id());
                    DOWNLOAD_PROGRESS.remove(item.world_id());
                    error = "Download failed: " + PlayerMessage.of(e);
                    rebuildRowButtons();
                });
            }
        }, "sharedworld-download-" + item.world_id());
        t.setDaemon(true);
        t.start();
    }
}
