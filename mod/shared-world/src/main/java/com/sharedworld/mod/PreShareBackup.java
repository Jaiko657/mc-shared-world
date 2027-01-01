package com.sharedworld.mod;

import net.minecraft.client.Minecraft;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Zips the entire save folder to {@code <gameDir>/backups/} before
 * {@link ShareWorkflow} touches it. The share workflow never mutates
 * the live save (it copies into a staging dir first), but a backup
 * still earns its keep:
 *
 * <ul>
 *   <li>If the share succeeds, the user has an at-rest copy of the
 *       pre-share state — useful if a later checkpoint or recovery
 *       goes sideways and they want to recover the original.</li>
 *   <li>If the share fails partway, the marker rollback in
 *       {@code ShareWorkflow}'s catch block restores the unshared
 *       state, but having a separate zip means the user can always
 *       compare or restore even if filesystem damage occurred.</li>
 * </ul>
 *
 * <p>Backups land in {@code <gameDir>/backups/} — the same folder
 * Minecraft's own "Make Backup" button writes to — so they appear in
 * the vanilla world-edit UI alongside any manual backups.
 */
public final class PreShareBackup {

    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss");

    private PreShareBackup() {}

    /**
     * Zip {@code saveDir} to {@code <gameDir>/backups/<name>_<utc>_pre-share.zip}.
     * Returns the backup path. Throws {@link IOException} on any failure —
     * the caller treats that as fatal and aborts the share.
     */
    public static Path run(Path saveDir, java.util.function.Consumer<String> progress) throws IOException {
        if (!Files.isDirectory(saveDir)) {
            throw new IOException("save folder does not exist: " + saveDir);
        }
        Minecraft mc = Minecraft.getInstance();
        Path gameDir = mc == null
                ? saveDir.getParent().getParent()           // tests: <root>/saves/<name>
                : mc.gameDirectory.toPath();
        Path backupsDir = gameDir.resolve("backups");
        Files.createDirectories(backupsDir);

        String name = saveDir.getFileName().toString();
        String stamp = ZonedDateTime.now(ZoneOffset.UTC).format(TS);
        Path zip = backupsDir.resolve(name + "_" + stamp + "_pre-share.zip");

        progress.accept("Backing up to backups/" + zip.getFileName() + "…");

        Path tmp = backupsDir.resolve(zip.getFileName() + ".part");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(tmp))) {
            Files.walkFileTree(saveDir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    String rel = saveDir.relativize(file).toString().replace('\\', '/');
                    // session.lock is exclusively locked by Minecraft when the
                    // world is open; it serves no purpose in a backup zip.
                    if (rel.equals("session.lock")) return FileVisitResult.CONTINUE;
                    ZipEntry entry = new ZipEntry(name + "/" + rel);
                    entry.setTime(attrs.lastModifiedTime().toMillis());
                    zos.putNextEntry(entry);
                    Files.copy(file, zos);
                    zos.closeEntry();
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    // session.lock or a transiently-held file failed to open.
                    // Backups skip these rather than fail the whole share —
                    // they're either unimportant (session.lock) or transient.
                    SharedWorldMod.LOGGER.warn(
                            "Pre-share backup skipping {}: {}", file, exc.getMessage());
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
            throw e;
        }
        Files.move(tmp, zip, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        return zip;
    }
}
