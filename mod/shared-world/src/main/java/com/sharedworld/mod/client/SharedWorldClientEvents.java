package com.sharedworld.mod.client;

import com.sharedworld.core.LocalCacheMetadata;
import com.sharedworld.core.PlayerMessage;
import com.sharedworld.mod.Config;
import com.sharedworld.mod.LeaseManager;
import com.sharedworld.mod.ShareWorkflow;
import com.sharedworld.mod.SharedWorldMod;
import com.sharedworld.mod.mixin.EditWorldScreenAccessor;
import com.sharedworld.mod.mixin.SelectWorldScreenAccessor;
import com.sharedworld.mod.mixin.SelectionListAccessor;
import com.sharedworld.mod.mixin.WorldListEntryAccessor;
import com.sharedworld.mod.mixin.WorldSelectionListAccessor;
import com.sharedworld.mod.platform.NbtFiles;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.client.gui.screens.worldselection.EditWorldScreen;
import net.minecraft.client.gui.screens.worldselection.SelectWorldScreen;
import net.minecraft.client.gui.screens.worldselection.WorldSelectionList;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.storage.LevelStorageException;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.LevelSummary;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;

/**
 * Client-only screen integration for SelectWorldScreen:
 *
 * <ul>
 *   <li>The vanilla "Play Selected World" button is <em>wrapped</em>: the
 *       original button is removed and replaced with one of identical bounds
 *       and label whose {@code onPress} routes through
 *       {@link #interceptedPlay}. The wrapper is stashed back in
 *       {@code selectButton} so vanilla's
 *       {@code selectButton.active = …} updates (e.g. enable-on-selection)
 *       keep working — the user sees the same button at the same place doing
 *       what they expect, but every shared-world launch goes through
 *       {@link PreLaunchScreen}'s probe + claim flow first.</li>
 *   <li>Two top-right mod buttons: <b>Mark as Shared World</b> (closed-world
 *       share workflow), <b>Browse Shared Worlds</b> (server-side world
 *       discovery + download).</li>
 *   <li>Per-row state badge (left-edge stripe + right-side label) driven by
 *       {@link WorldStateCache}.</li>
 *   <li>Double-click on a shared-world row is cancelled at the screen event
 *       level so vanilla's {@code WorldListEntry.mouseClicked} can't fire
 *       its own {@code joinWorld()} path. Single-click selection still
 *       works because we perform the {@code setSelected} call manually
 *       before cancelling.</li>
 *   <li>The wrapped Play button is forced inactive while the selected
 *       shared world is auto-updating, so the user can't click it during
 *       an in-flight download.</li>
 * </ul>
 *
 * <p>Called through {@link ClientHooks}, so only on the client.
 */
public final class SharedWorldClientEvents {

    private static final int BADGE_WIDTH = 4;
    private static final int ROW_HEIGHT  = 36; // WorldSelectionList default
    private static final long DOUBLE_CLICK_WINDOW_MS = 250; // vanilla uses the same window

    /** Last click time on a shared-world row (epoch ms), used to detect
     *  our own double-clicks since we cancel the events before vanilla's
     *  WorldListEntry.lastClickTime sees them. */
    private static long lastSharedClickAt = 0;
    private static WorldSelectionList.WorldListEntry lastSharedClickEntry = null;

    private SharedWorldClientEvents() {}

    /** The screen that has the mod's buttons, one of them, and the code that
     *  puts them next to vanilla's. */
    private static Screen placedOn;
    private static AbstractWidget placedButton;
    private static Runnable place = () -> {};

    /** Called again when the player returns to a screen or resizes the window.
     *  Some screens then start afresh and others keep their widgets, which
     *  differs between Minecraft versions. Only add to the first kind. */
    static void onScreenInit(Screen screen, Consumer<AbstractWidget> add,
                             Consumer<AbstractWidget> remove) {
        if (screen == placedOn && screen.children().contains(placedButton)) {
            if (screen instanceof SelectWorldScreen select) refreshWorlds(select);
            return;
        }
        if (screen instanceof TitleScreen) {
            // Minecraft comes here, not to the world list, if it can't open one.
            releaseIfNeverOpened();
            UploadFailedScreen.openIfPending(screen);
        } else if (screen instanceof SelectWorldScreen select) {
            initSelectWorld(select, add, remove);
        } else if (screen instanceof EditWorldScreen edit) {
            initEditWorld(edit, add);
        } else if (screen instanceof CreateWorldScreen create) {
            initCreateWorld(create, add);
        }
    }

    /** Remember how to lay out the buttons, and do it now. It runs again every
     *  frame, since a screen that keeps its widgets moves only its own. */
    private static void place(Screen screen, AbstractWidget button, Runnable layout) {
        placedOn = screen;
        placedButton = button;
        place = layout;
        layout.run();
    }

    private static WorldSelectionList list(SelectWorldScreen screen) {
        return ((SelectWorldScreenAccessor) screen).sharedworld$list();
    }

    private static Button playButton(SelectWorldScreen screen) {
        return ((SelectWorldScreenAccessor) screen).sharedworld$selectButton();
    }

    private static LevelSummary summary(WorldSelectionList.WorldListEntry entry) {
        return ((WorldListEntryAccessor) (Object) entry).sharedworld$summary();
    }

    private static int rowTop(WorldSelectionList list, int index) {
        return ((SelectionListAccessor) list).sharedworld$rowTop(index);
    }

    /** With no local worlds, vanilla skips SelectWorldScreen and opens this
     *  screen instead, so a brand-new player would never see the ↓ button
     *  that leads to the shared-worlds browser and "Redeem code". Offer the
     *  same button here, in that case only. */
    private static void initCreateWorld(CreateWorldScreen screen, Consumer<AbstractWidget> add) {
        try {
            if (!Minecraft.getInstance().getLevelSource().findLevelCandidates().isEmpty()) return;
        } catch (LevelStorageException e) {
            return; // vanilla already reports an unreadable saves folder
        }
        AbstractWidget cancel = findButtonByLabel(screen, CommonComponents.GUI_CANCEL.getString());
        Button button = Button.builder(Component.literal("↓"), btn -> openBrowser(screen))
                .size(20, 20)
                .tooltip(Tooltip.create(
                        Component.literal("Shared Worlds: join with an invite code")))
                .build();
        add.accept(button);
        place(screen, button, () -> placeBeside(screen, button, cancel));
    }

    /** Put a 20-pixel button to the right of {@code anchor}, or in the bottom
     *  right corner if there is none or no room. */
    private static void placeBeside(Screen screen, AbstractWidget button, AbstractWidget anchor) {
        int corner = screen.width - 24;
        if (anchor == null) {
            button.setPosition(corner, screen.height - 28);
        } else {
            button.setPosition(
                    Math.min(anchor.getX() + anchor.getWidth() + 4, corner), anchor.getY());
        }
    }

    private static void openBrowser(Screen parent) {
        String err = Config.validateForOnline();
        if (err != null) {
            SharedWorldMod.toast("Shared World — setup needed", err);
            Minecraft.getInstance().setScreen(new ConfigScreen(parent));
            return;
        }
        Minecraft.getInstance().setScreen(new SharedWorldsBrowserScreen(parent));
    }

    /** Back in the menus without a running world, a lease is left over from a
     *  world that was claimed but never opened. */
    private static void releaseIfNeverOpened() {
        if (!Minecraft.getInstance().hasSingleplayerServer()) LeaseManager.releaseUnused();
    }

    private static void refreshWorlds(SelectWorldScreen screen) {
        releaseIfNeverOpened();

        // Scan the saves folder again. Vanilla scans when it builds the
        // screen and then reuses that result, but a stale session.lock after
        // a share or auto-download makes a scan leave a world out as "in
        // use". Never start a second scan while one is running: they trip
        // over each other's locks, and worlds go missing from the list.
        WorldSelectionList list = list(screen);
        if (list != null) {
            var accessor = (WorldSelectionListAccessor) list;
            if (accessor.sharedworld$pendingLevels().isDone()) accessor.sharedworld$reloadWorldList();
        }
        // Badge states are looked up again too.
        WorldStateCache.invalidateAll();
    }

    private static void initSelectWorld(SelectWorldScreen screen, Consumer<AbstractWidget> add,
                                        Consumer<AbstractWidget> remove) {
        refreshWorlds(screen);

        // Square 20×20 icon button placed immediately to the right of
        // vanilla's 'Create New World' so it sits inline with the
        // existing bottom-row "add a world" affordance. The glyph is a
        // basic-Latin down-arrow rendered as text so we don't need a
        // custom texture.
        AbstractWidget createBtn =
                findButtonByLabel(screen, "Create New World");
        Button downloadButton = Button.builder(
                Component.literal("↓"),
                btn -> openBrowser(screen)
        ).size(20, 20).build();
        // No Button.tooltip(...) — that gets drawn in the widget pass
        // and the bottom of the tooltip box visually clips behind
        // 'Create New World'. We render it ourselves in
        // onScreenRender (a later pass), which lands above everything.
        add.accept(downloadButton);

        Button vanillaPlay = playButton(screen);
        wrapPlayButton(screen, add, remove);
        Button wrappedPlay = playButton(screen);
        place(screen, downloadButton, () -> {
            placeBeside(screen, downloadButton, createBtn);
            if (vanillaPlay != null) {
                wrappedPlay.setPosition(vanillaPlay.getX(), vanillaPlay.getY());
            }
        });
    }

    /** Walk the screen's children looking for a Button whose visible
     *  message matches a target string. Used to anchor mod buttons to
     *  vanilla buttons by position without hard-coding vanilla layout. */
    private static AbstractWidget findButtonByLabel(
            Screen screen, String label) {
        for (var child : screen.children()) {
            if (child instanceof Button b && b.getMessage() != null
                    && label.equals(b.getMessage().getString())) {
                return b;
            }
        }
        return null;
    }

    /** Add a 'Share to Sync Server' button to the per-world Edit screen.
     *  Only visible when the world is local-only (not already shared). */
    private static void initEditWorld(
            EditWorldScreen edit, Consumer<AbstractWidget> add) {
        LevelStorageSource.LevelStorageAccess access =
                ((EditWorldScreenAccessor) edit).sharedworld$levelAccess();
        if (access == null) return;
        String levelId = access.getLevelId();
        Path saveDir = Minecraft.getInstance().getLevelSource().getBaseDir().resolve(levelId);

        boolean alreadySharedTmp = false;
        try {
            LocalCacheMetadata m = LocalCacheMetadata.read(saveDir);
            alreadySharedTmp = (m != null && m.managed());
        } catch (IOException ignored) {}
        final boolean alreadyShared = alreadySharedTmp;

        // Anchor below the last vanilla button in the central column
        // (Optimize World, or the next-to-last if vanilla added one we
        // don't know about). Same x + width as that anchor so it
        // visually continues the stack rather than floating at a fixed
        // absolute y that collides with Save/Cancel on smaller screens.
        AbstractWidget anchor = findLastColumnButton(edit);
        int w = anchor == null ? 200 : anchor.getWidth();
        int h = anchor == null ? 20 : anchor.getHeight();

        Component initialLabel = labelWithStatusDot(alreadyShared, HealthProbe.State.UNKNOWN);
        Button.Builder bb = Button.builder(
                initialLabel,
                btn -> {
                    if (alreadyShared) return;
                    String err = Config.validateForOnline();
                    if (err != null) {
                        SharedWorldMod.toast("Shared World — setup needed", err);
                        return;
                    }
                    String displayName = readDisplayNameFromLevelDat(saveDir, levelId);
                    shareClosedWorldFromEdit(saveDir, displayName, edit);
                }
        ).size(w, h);
        Button shareBtn = bb.build();
        shareBtn.active = !alreadyShared;
        add.accept(shareBtn);
        place(edit, shareBtn, () -> {
            if (anchor != null) {
                shareBtn.setPosition(anchor.getX(), anchor.getY() + h + 4);
            } else {
                // Fallback for unknown vanilla layouts.
                shareBtn.setPosition(edit.width / 2 - w / 2, edit.height - 90);
            }
        });

        // Probe the server asynchronously. On result, update the button
        // label so the user sees green / red based on reachability.
        HealthProbe.probeAsync(state ->
                Minecraft.getInstance().execute(() ->
                        shareBtn.setMessage(labelWithStatusDot(alreadyShared, state))));
    }

    /** Find the last button in the central vertical column of EditWorldScreen
     *  (Reset Icon / Open World Folder / Make Backup / Open Backups Folder /
     *  Optimize World, in that order in 1.21.1). Used as the anchor for our
     *  Share button so the layout stays correct regardless of screen height. */
    private static AbstractWidget findLastColumnButton(
            Screen screen) {
        String[] knownLabels = {
                "Optimize World", "Open Backups Folder", "Make Backup",
                "Open World Folder", "Reset Icon"
        };
        for (String label : knownLabels) {
            var b = findButtonByLabel(screen, label);
            if (b != null) return b;
        }
        return null;
    }

    /** Build the Share button label with a leading colored dot reflecting
     *  the latest server reachability probe. Three states:
     *    OK       → green '●'
     *    ERROR    → red '●'
     *    UNKNOWN  → muted '●' (no probe result yet)
     *  Disabled (already shared) keeps the dot but uses the muted text. */
    private static Component labelWithStatusDot(boolean alreadyShared, HealthProbe.State state) {
        net.minecraft.ChatFormatting dotColor = switch (state) {
            case OK      -> net.minecraft.ChatFormatting.GREEN;
            case ERROR   -> net.minecraft.ChatFormatting.RED;
            case UNKNOWN -> net.minecraft.ChatFormatting.GRAY;
        };
        Component dot = Component.literal("● ").withStyle(dotColor);
        Component text = alreadyShared
                ? Component.literal("Already shared (managed)")
                : Component.literal("Share to Sync Server");
        return Component.empty().append(dot).append(text);
    }

    /** Tiny one-shot health probe with a cached result. Used by the
     *  Edit screen's Share button to colour its status dot. */
    static final class HealthProbe {
        enum State { UNKNOWN, OK, ERROR }
        private static volatile State lastResult = State.UNKNOWN;
        private static volatile long lastProbeAt = 0L;
        private static final long CACHE_MILLIS = 5_000L;

        static void probeAsync(java.util.function.Consumer<State> onResult) {
            long now = System.currentTimeMillis();
            if (lastResult != State.UNKNOWN && now - lastProbeAt < CACHE_MILLIS) {
                onResult.accept(lastResult);
                return;
            }
            Thread t = new Thread(() -> {
                State s;
                try {
                    Config.syncClient().health();
                    s = State.OK;
                } catch (Throwable e) {
                    s = State.ERROR;
                }
                lastResult = s;
                lastProbeAt = System.currentTimeMillis();
                onResult.accept(s);
            }, "sharedworld-edit-health-probe");
            t.setDaemon(true);
            t.start();
        }
    }

    /** Read the world's display name out of level.dat (the user-typed
     *  name when they created the world). Falls back to the folder id
     *  if reading fails for any reason. */
    private static String readDisplayNameFromLevelDat(Path saveDir, String fallback) {
        try {
            Path levelDat = saveDir.resolve("level.dat");
            if (!java.nio.file.Files.isRegularFile(levelDat)) return fallback;
            String name = NbtFiles.string(
                    NbtFiles.compound(NbtFiles.read(levelDat), "Data"), "LevelName");
            if (!name.isBlank()) return name;
        } catch (Exception e) {
            SharedWorldMod.LOGGER.debug("level.dat read for display name failed", e);
        }
        return fallback;
    }

    /** Fire the share workflow from the Edit screen on a background
     *  thread, surface success/failure via toast, and bounce back to the
     *  world list (which the world will now appear in as a managed
     *  shared world). */
    private static void shareClosedWorldFromEdit(Path saveDir, String displayName,
            EditWorldScreen edit) {
        java.util.UUID hostUuid = Minecraft.getInstance().getUser().getProfileId();
        // Vanilla keeps the world locked until its own Save or Cancel button
        // closes this screen. We leave another way, so let go of it here, or
        // the world list can't read the world and leaves it out.
        try {
            ((EditWorldScreenAccessor) edit).sharedworld$levelAccess().close();
        } catch (IOException e) {
            SharedWorldMod.LOGGER.warn("Could not unlock {} after editing", saveDir, e);
        }
        Minecraft.getInstance().setScreen(
                new ShareProgressScreen(saveDir, displayName, hostUuid));
    }

    /**
     * Replace the vanilla "Play Selected World" button with a wrapper that
     * routes shared-world clicks through {@link PreLaunchScreen}. Same
     * bounds, same label — visually indistinguishable. The wrapped button
     * is also written back to {@code selectButton} so vanilla's
     * enable/disable-on-selection logic keeps working.
     */
    private static void wrapPlayButton(SelectWorldScreen screen, Consumer<AbstractWidget> add,
                                       Consumer<AbstractWidget> remove) {
        Button vanilla = playButton(screen);
        if (vanilla == null) return;

        Button wrapped = Button.builder(vanilla.getMessage(), btn -> interceptedPlay(screen))
                .bounds(vanilla.getX(), vanilla.getY(), vanilla.getWidth(), vanilla.getHeight())
                .build();
        wrapped.active = vanilla.active;

        remove.accept(vanilla);
        add.accept(wrapped);
        ((SelectWorldScreenAccessor) screen).sharedworld$setSelectButton(wrapped);
    }

    /**
     * The Play button's click handler. Non-shared worlds get the vanilla
     * fast path ({@code entry.joinWorld()}); shared worlds always detour
     * through {@link PreLaunchScreen} which does the spec §2.5 ordering
     * (probe → maybe download → acquire lease → joinWorld) on a background
     * thread. The wrapped button's {@code active} flag also handles the
     * "currently downloading" gate via {@link #onScreenRender}, so we
     * shouldn't normally see a click in that state — but a tick of slack
     * is possible, so check defensively.
     */
    private static void interceptedPlay(SelectWorldScreen screen) {
        if (!(list(screen).getSelected() instanceof WorldSelectionList.WorldListEntry entry)) {
            return;
        }
        LevelSummary summary = summary(entry);
        if (summary == null) {
            entry.joinWorld();
            return;
        }
        String levelId = summary.getLevelId();
        Path saveDir = Minecraft.getInstance().getLevelSource().getBaseDir().resolve(levelId);

        // Fast local-file check first — no HTTP, no marker parse if it's clearly not shared.
        if (!Files.exists(saveDir.resolve(LocalCacheMetadata.FILENAME))) {
            entry.joinWorld();
            return;
        }

        LocalCacheMetadata meta;
        try {
            meta = LocalCacheMetadata.read(saveDir);
        } catch (IOException e) {
            SharedWorldMod.LOGGER.warn("Play intercept: marker read failed for {}: {}",
                    saveDir, e.getMessage());
            entry.joinWorld();
            return;
        }
        if (meta == null || !meta.managed()) {
            entry.joinWorld();
            return;
        }

        if (WorldStateCache.isDownloading(levelId)) {
            SharedWorldMod.toast("Shared World", "An update is downloading; please wait.");
            return;
        }

        // Route DIRTY-ours through RecoveryScreen instead of PreLaunchScreen.
        // PreLaunchScreen's lease acquire on a DIRTY world would also succeed
        // (same account gets a recovery lease), but it would then call
        // joinWorld() and the user would silently end up playing inside an
        // active recovery session — better to make the choice explicit.
        // DIRTY-theirs is hard-blocked: no Play button path here at all.
        WorldStateCache.Status status = WorldStateCache.lookupOrRefresh(levelId);
        if (status != null && status.state() == WorldStateCache.State.RECOVERY_OURS) {
            Minecraft.getInstance().setScreen(new RecoveryScreen(screen, meta, saveDir, levelId));
            return;
        }
        if (status != null && status.state() == WorldStateCache.State.RECOVERY_LOCKED) {
            SharedWorldMod.toast("Shared World — locked",
                    status.detail() == null ? "Recovery pending" : status.detail());
            return;
        }

        // Always route shared worlds through PreLaunchScreen — no cache shortcut.
        // PreLaunchScreen does a fresh status probe + acquire on every launch,
        // which closes the cache-vs-reality race that produced the earlier
        // freeze-at-100% bug on concurrent clicks.
        Minecraft.getInstance().setScreen(new PreLaunchScreen(screen, entry, meta, saveDir));
    }

    /**
     * Intercept left-clicks on shared-world rows. Vanilla's
     * {@code WorldListEntry.mouseClicked} both selects the entry and, if
     * this is the second click within 250 ms, immediately calls
     * {@code joinWorld()} — bypassing our wrapped Play button.
     *
     * <p>For shared worlds we want:
     * <ul>
     *   <li>single click → select (no launch)</li>
     *   <li>double click → launch through {@link PreLaunchScreen}, same as
     *       clicking the wrapped Play button</li>
     * </ul>
     *
     * <p>We cancel vanilla's mouseClicked so it can't call its own
     * {@code joinWorld()} on the second click, then perform selection +
     * our own click-timing check here. Single-click selection works
     * because we run {@code setSelected} manually before cancelling.
     */
    static boolean onMouseClick(Screen current, double mx, double my, int button) {
        if (!(current instanceof SelectWorldScreen screen)) return false;
        if (button != 0) return false;
        if (list(screen) == null) return false;

        int rowLeft  = list(screen).getRowLeft();
        int rowWidth = list(screen).getRowWidth();
        if (mx < rowLeft || mx > rowLeft + rowWidth) return false;

        var children = list(screen).children();
        for (int i = 0; i < children.size(); i++) {
            if (!(children.get(i) instanceof WorldSelectionList.WorldListEntry entry)) continue;
            if (summary(entry) == null) continue;
            int rowTop = rowTop(list(screen), i);
            if (my < rowTop || my >= rowTop + ROW_HEIGHT) continue;

            if (!isSharedSaveDir(summary(entry).getLevelId())) return false; // not shared — let vanilla through

            list(screen).setSelected(entry);
            long now = System.currentTimeMillis();
            boolean doubleClick = entry == lastSharedClickEntry
                    && (now - lastSharedClickAt) < DOUBLE_CLICK_WINDOW_MS;
            lastSharedClickAt = now;
            lastSharedClickEntry = entry;
            if (doubleClick) {
                // Same path the wrapped Play button takes — PreLaunchScreen
                // does probe + maybe-download + acquire-lease + joinWorld.
                interceptedPlay(screen);
            }
            return true;
        }
        return false;
    }

    static void onScreenRender(Screen current, GuiGraphics g, int mouseX, int mouseY) {
        if (current == placedOn) place.run();
        if (!(current instanceof SelectWorldScreen screen)) return;
        if (list(screen) == null) return;

        // Disable the wrapped Play button while the selected world is
        // mid auto-update OR in a foreign recovery-pending state (DIRTY
        // owned by another account — they need to discard/resume before
        // anyone else plays). DIRTY-ours leaves Play enabled; clicking it
        // routes to RecoveryScreen via interceptedPlay.
        // Recomputed every frame: vanilla only updates `active` when the
        // selection changes, so a one-way disable would leave Play greyed
        // out after the update finishes.
        if (playButton(screen) != null
                && list(screen).getSelected() instanceof WorldSelectionList.WorldListEntry sel
                && summary(sel) != null) {
            String selId = summary(sel).getLevelId();
            boolean blocked = WorldStateCache.isDownloading(selId);
            if (!blocked) {
                WorldStateCache.Status s = WorldStateCache.lookupOrRefresh(selId);
                blocked = s != null && s.state() == WorldStateCache.State.RECOVERY_LOCKED;
            }
            //? if >=1.20.3 {
            boolean playable = summary(sel).primaryActionActive();
            //?} else
            /*boolean playable = !summary(sel).isDisabled();*/
            playButton(screen).active = !blocked && playable;
        }

        Font font = Minecraft.getInstance().font;
        //? if >=1.20.3 {
        int listTop    = list(screen).getY();
        int listBottom = listTop + list(screen).getHeight();
        //?} else {
        /*int listTop    = ((SelectionListAccessor) list(screen)).sharedworld$top();
        int listBottom = ((SelectionListAccessor) list(screen)).sharedworld$bottom();
        *///?}
        int rowLeft    = list(screen).getRowLeft();
        int rowWidth   = list(screen).getRowWidth();

        // Defer tooltip rendering until after the scissor closes, otherwise
        // the tooltip itself gets clipped to the world-list rect.
        java.util.List<net.minecraft.network.chat.Component> hoverTooltip = null;

        g.enableScissor(0, listTop, screen.width, listBottom);
        var children = list(screen).children();
        for (int i = 0; i < children.size(); i++) {
            if (!(children.get(i) instanceof WorldSelectionList.WorldListEntry entry)) continue;
            LevelSummary summary = summary(entry);
            if (summary == null) continue;

            WorldStateCache.Status status = WorldStateCache.lookupOrRefresh(summary.getLevelId());
            if (status == null) continue;

            int rowTop = rowTop(list(screen), i);
            if (rowTop > listBottom || rowTop + ROW_HEIGHT < listTop) continue;

            int color =
                    net.minecraft.network.chat.TextColor.fromLegacyFormat(status.state().color).getValue()
                    | 0xFF000000;
            g.fill(rowLeft - BADGE_WIDTH - 2, rowTop,
                   rowLeft - 2,               rowTop + ROW_HEIGHT,
                   color);

            // The world's name is on the same line, so use what it leaves
            // free. The tooltip always has the full text.
            int nameEnd = 32 + 3 + font.width(summary.getLevelName());
            int room = rowWidth - nameEnd - 12;
            String text = status.displayText();
            if (font.width(text) > room) text = status.state().shortLabel;
            if (font.width(text) > room) text = "";
            int textWidth = font.width(text);
            int textX = rowLeft + rowWidth - textWidth - 4;
            int textY = rowTop + 4;
            g.drawString(font, text, textX, textY, color, /*shadow*/ true);

            // Tooltip on hover over the badge label (right-hand text).
            if (mouseY >= rowTop && mouseY < rowTop + ROW_HEIGHT
                    && mouseX >= Math.min(textX, rowLeft + rowWidth - 60)
                    && mouseX <= rowLeft + rowWidth
                    && mouseY >= listTop && mouseY <= listBottom) {
                hoverTooltip = buildTooltip(summary, status);
            }
        }
        g.disableScissor();

        if (hoverTooltip != null && !hoverTooltip.isEmpty()) {
            drawTooltip(g, font, hoverTooltip, mouseX, mouseY);
        }

        // Tooltip for the download-shared-world icon button. Rendered
        // here (not via Button.tooltip) so it draws above any sibling
        // widgets in the bottom row rather than being half-occluded.
        if (current == placedOn && placedButton.isMouseOver(mouseX, mouseY)) {
            drawTooltip(g, font, java.util.List.of(Component.literal("Download Shared World")),
                    mouseX, mouseY);
        }
    }

    private static void drawTooltip(GuiGraphics g, Font font, java.util.List<Component> lines,
                                    int mouseX, int mouseY) {
        //? if >=1.21.9 {
        /*// Minecraft keeps tooltips for the end of the frame, which has passed.
        g.setComponentTooltipForNextFrame(font, lines, mouseX, mouseY);
        g.renderDeferredElements();
        *///?} else
        g.renderComponentTooltip(font, lines, mouseX, mouseY);
    }

    /** Build a multi-line tooltip describing a shared-world badge.
     *  Uses the cached {@code Protocol.WorldStatus} when available so
     *  the tooltip stays consistent with the badge — no extra network
     *  call. The first line is the world id (handy for the user to
     *  cross-reference with the dashboard URL). */
    private static java.util.List<net.minecraft.network.chat.Component> buildTooltip(
            LevelSummary summary, WorldStateCache.Status status) {
        java.util.List<net.minecraft.network.chat.Component> lines = new java.util.ArrayList<>();
        var raw = status.raw();
        // Display-name + world id (small).
        lines.add(net.minecraft.network.chat.Component.literal(summary.getLevelName())
                .withStyle(net.minecraft.ChatFormatting.WHITE,
                           net.minecraft.ChatFormatting.BOLD));
        if (raw != null) {
            lines.add(net.minecraft.network.chat.Component.literal(raw.world_id())
                    .withStyle(net.minecraft.ChatFormatting.DARK_GRAY));
        }
        // State line.
        lines.add(net.minecraft.network.chat.Component.literal(
                "State: " + status.displayText())
                .withStyle(status.state().color));
        // Per-step progress detail (bytes / object counts) lives here
        // rather than in the inline row label so the world-list row
        // stays a sensible width during downloads.
        if (status.progressDetail() != null && !status.progressDetail().isEmpty()) {
            lines.add(net.minecraft.network.chat.Component.literal(status.progressDetail())
                    .withStyle(net.minecraft.ChatFormatting.AQUA));
        }
        if (raw == null) {
            return lines;
        }
        // Version line.
        lines.add(net.minecraft.network.chat.Component.literal(
                "Version: v" + raw.current_version()).withStyle(net.minecraft.ChatFormatting.GRAY));
        // Lease holder line if leased.
        if ("LEASED".equals(raw.state()) || "UPLOADING".equals(raw.state())
                || "COMMITTING".equals(raw.state())) {
            String holder = raw.lease_owner_display_name() != null
                    ? raw.lease_owner_display_name() : raw.lease_owner_account();
            if (holder != null) {
                lines.add(net.minecraft.network.chat.Component.literal("Held by: " + holder)
                        .withStyle(net.minecraft.ChatFormatting.YELLOW));
            }
            if (raw.lease_expires_at() != null) {
                long secs = raw.lease_expires_at() - (System.currentTimeMillis() / 1000L);
                String when = secs > 0 ? "in " + secs + "s" : "expired";
                lines.add(net.minecraft.network.chat.Component.literal("Lease: " + when)
                        .withStyle(net.minecraft.ChatFormatting.GRAY));
            }
        }
        // Recovery info if DIRTY.
        if ("DIRTY".equals(raw.state())) {
            String owner = raw.recovery_owner_display() != null
                    ? raw.recovery_owner_display() : raw.recovery_owner_account();
            if (owner != null) {
                lines.add(net.minecraft.network.chat.Component.literal("Recovery owner: " + owner)
                        .withStyle(net.minecraft.ChatFormatting.RED));
            }
            if (raw.recovery_started_at() != null) {
                long since = (System.currentTimeMillis() / 1000L) - raw.recovery_started_at();
                lines.add(net.minecraft.network.chat.Component.literal("Dirty for: " + since + "s")
                        .withStyle(net.minecraft.ChatFormatting.GRAY));
            }
        }
        return lines;
    }

    /** Click handler for the "Mark as Shared World" mod button. */
    private static void shareSelected(SelectWorldScreen screen) {
        if (!(list(screen).getSelected() instanceof WorldSelectionList.WorldListEntry selected)) {
            SharedWorldMod.toast("Shared World", "Select a world first.");
            return;
        }
        LevelSummary summary = summary(selected);
        String levelId = summary.getLevelId();
        String displayName = summary.getLevelName();
        Path saveDir = Minecraft.getInstance().getLevelSource().getBaseDir().resolve(levelId);

        try {
            LocalCacheMetadata existing = LocalCacheMetadata.read(saveDir);
            if (existing != null && existing.managed()) {
                SharedWorldMod.toast("Shared World",
                        "\"" + displayName + "\" is already shared.");
                return;
            }
        } catch (Exception e) {
            SharedWorldMod.LOGGER.warn("could not read existing marker for {}: {}",
                    saveDir, e.getMessage());
        }

        SharedWorldMod.toast("Shared World", "Uploading \"" + displayName + "\"...");
        java.util.UUID hostUuid = Minecraft.getInstance().getUser().getProfileId();
        Thread worker = new Thread(() -> {
            try {
                ShareWorkflow.shareClosedWorld(saveDir, displayName, hostUuid);
                WorldStateCache.invalidate(levelId);
                SharedWorldMod.toast("Shared World", "\"" + displayName + "\" is now shared.");
            } catch (Exception e) {
                SharedWorldMod.LOGGER.error("Share failed for {}", displayName, e);
                SharedWorldMod.toast("Shared World — failed",
                        PlayerMessage.of(e));
            }
        }, "sharedworld-init");
        worker.setDaemon(true);
        worker.start();
    }

    /** Fast local-file check for "is this save folder a Shared World cache?". */
    private static boolean isSharedSaveDir(String levelId) {
        try {
            Path saveDir = Minecraft.getInstance().getLevelSource().getBaseDir()
                    .resolve(levelId);
            return Files.exists(saveDir.resolve(LocalCacheMetadata.FILENAME));
        } catch (Exception e) {
            return false;
        }
    }
}
