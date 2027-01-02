/*
 * Xenon Launcher
 * Copyright (C) 2020-2026  Xenon contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package determination.xenon.upgrade;

import javafx.application.Platform;
import determination.xenon.EntryPoint;
import determination.xenon.Main;
import determination.xenon.Metadata;
import determination.xenon.java.JavaRuntime;
import determination.xenon.mindustry.DataLease;
import determination.xenon.task.Task;
import determination.xenon.task.TaskExecutor;
import determination.xenon.ui.Controllers;
import determination.xenon.ui.UpgradeDialog;
import determination.xenon.ui.construct.MessageDialogPane.MessageType;
import determination.xenon.util.FileSaver;
import determination.xenon.util.StringUtils;
import determination.xenon.util.SwingUtils;
import determination.xenon.util.TaskCancellationAction;
import determination.xenon.util.io.FileUtils;
import determination.xenon.util.io.JarUtils;
import determination.xenon.util.platform.LinuxDesktopIntegration;
import determination.xenon.util.platform.OperatingSystem;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.zip.ZipFile;

import static determination.xenon.ui.FXUtils.checkFxUserThread;
import static determination.xenon.util.Lang.thread;
import static determination.xenon.util.i18n.I18n.i18n;
import static determination.xenon.util.logging.Logger.LOG;

public final class UpdateHandler {
    /// Magic footer written by `XenonBootstrap` after the embedded payload.
    private static final byte[] PAYLOAD_MAGIC = "XENONPAYLOADV1!!".getBytes(StandardCharsets.US_ASCII);

    /// Size of the bootstrap footer: magic (16) + payload length (8) + SHA-256 (32).
    private static final int PAYLOAD_FOOTER_SIZE = 16 + 8 + 32;

    /// Name of the bundle directory extracted next to the single-file executable.
    private static final String BOOTSTRAP_BUNDLE_NAME = "Xenon.bundle";

    /// Command-line flag that turns a freshly started launcher into the update
    /// application step: `--apply-to <installed launcher>`.
    static final String APPLY_TO_ARGUMENT = "--apply-to";

    /// How long replacing an installed launcher waits for the previous process
    /// to release the file. The previous process exits right after spawning the
    /// handover, so this only covers a slow shutdown.
    private static final long LOCK_WAIT_MILLIS = 30_000L;

    /// Delay between two attempts while the previous launcher is still exiting.
    private static final long LOCK_RETRY_MILLIS = 200L;

    private UpdateHandler() {
    }

    /**
     * @return whether to exit
     */
    public static boolean processArguments(String[] args) {

        if (isNestedApplication()) {
            // updated from old versions
            try {
                performMigration();
            } catch (IOException e) {
                LOG.warning("Failed to perform migration", e);
                SwingUtils.showErrorDialog(i18n("fatal.apply_update_failure", Metadata.MANUAL_UPDATE_URL) + "\n" + StringUtils.getStackTrace(e));
            }
            return true;
        }

        if (args.length == 2 && args[0].equals(APPLY_TO_ARGUMENT)) {
            if (OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS && !OperatingSystem.isWindows7OrLater()) {
                SwingUtils.showErrorDialog(i18n("fatal.apply_update_need_win7", Metadata.PUBLISH_URL));
                return true;
            }

            try {
                applyUpdate(Paths.get(args[1]));
            } catch (IOException e) {
                LOG.warning("Failed to apply update", e);
                SwingUtils.showErrorDialog(i18n("fatal.apply_update_failure", Metadata.MANUAL_UPDATE_URL) + "\n" + StringUtils.getStackTrace(e));
            }
            return true;
        }

        return false;
    }

    public static void updateFrom(RemoteVersion version) {
        checkFxUserThread();

        if (OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS && !OperatingSystem.isWindows7OrLater()) {
            Controllers.dialog(i18n("fatal.apply_update_need_win7", Metadata.PUBLISH_URL), i18n("message.error"), MessageType.ERROR);
            return;
        }

        // Show the changelog first. The download only starts from the
        // dialog's Update button, which calls startUpdate(); cancelling or
        // closing the dialog must not touch the network.
        Controllers.dialog(new UpgradeDialog(version, () -> startUpdate(version)));
    }

    /// Starts the download and handover of one update.
    ///
    /// The artifact is chosen from what this build can actually start: a
    /// portable jar needs a `java` executable, while the Windows single-file
    /// build has no launcher binary in its runtime image and must update
    /// through the `.exe` asset.
    private static void startUpdate(RemoteVersion version) {
        RemoteVersion.Type type = selectArtifact(version);
        if (type == null || !version.canAutoInstall(type)) {
            Controllers.dialog(i18n("fatal.apply_update_failure", Metadata.MANUAL_UPDATE_URL),
                    i18n("update.failed"), MessageType.ERROR);
            return;
        }
        LOG.info("Updating to " + version + " with the " + type + " artifact");

        Path downloaded;
        try {
            downloaded = Files.createTempFile("xenon-update-", type == RemoteVersion.Type.EXE ? ".exe" : ".jar");
        } catch (IOException e) {
            LOG.warning("Failed to create temp file", e);
            Controllers.dialog(StringUtils.getStackTrace(e), i18n("update.failed"), MessageType.ERROR);
            return;
        }

        Task<?> task = new XenonDownloadTask(version, type, downloaded);

        TaskExecutor executor = task.executor();
        Controllers.taskDialog(executor, i18n("message.downloading"), TaskCancellationAction.NORMAL);
        thread(() -> {
            try {
                boolean success = executor.test();

                if (success) {
                    if (!DataLease.beginLauncherUpdate()) {
                        Platform.runLater(() -> Controllers.dialog(i18n("xenon.update.busy"),
                                i18n("update.failed"), MessageType.WARNING));
                        return;
                    }
                    try {
                        saveWindowStatesAndWait();
                        requestUpdate(version, type, downloaded);
                        EntryPoint.exit(0);
                    } catch (IOException e) {
                        // The handover failed, so the installed launcher is
                        // still the old one: keep this process alive and tell
                        // the user instead of restarting into the old version.
                        LOG.warning("Failed to install the downloaded launcher", e);
                        Platform.runLater(() -> Controllers.dialog(
                                i18n("fatal.apply_update_failure", Metadata.MANUAL_UPDATE_URL) + "\n" + e,
                                i18n("update.failed"), MessageType.ERROR));
                    } finally {
                        // A successful handover terminates the JVM. Every other
                        // exit path must permit future launches and maintenance.
                        DataLease.cancelLauncherUpdate();
                    }
                } else {
                    Exception e = executor.getException();
                    LOG.warning("Failed to update to " + version, e);
                    if (e instanceof CancellationException) {
                        Platform.runLater(() -> Controllers.showToast(i18n("message.cancelled")));
                    } else {
                        String message = e != null ? e.toString() : i18n("update.failed");
                        Platform.runLater(() -> Controllers.dialog(message, i18n("update.failed"), MessageType.ERROR));
                    }
                }
            } catch (Throwable e) {
                // Never let the update thread die silently: a failed handover
                // used to leave the update dialog looking like a no-op.
                LOG.warning("Failed to update to " + version, e);
                Platform.runLater(() -> Controllers.dialog(StringUtils.getStackTrace(e), i18n("update.failed"), MessageType.ERROR));
            }
        });
    }

    /// Chooses the artifact this build is able to start.
    ///
    /// @param version release being installed
    /// @return artifact kind, or `null` when the release cannot be applied automatically
    private static @Nullable RemoteVersion.Type selectArtifact(RemoteVersion version) {
        // The packaged builds name their bundled jar in the launcher
        // configuration, so they must never be updated like a portable jar.
        boolean packaged = isPackagedInstall(Metadata.PROGRAM_DIRECTORY);
        return selectArtifact(version,
                !packaged && JavaRuntime.getDefault() != null,
                OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS);
    }

    /// Chooses the artifact for the given launcher capabilities.
    ///
    /// A jar is preferred whenever a `java` executable exists. The packaged
    /// Windows build has no such executable and must use the self-contained
    /// `.exe` instead of silently failing in the handover.
    ///
    /// @param version     release being installed
    /// @param canStartJar whether this process can launch a jar
    /// @param windows     whether the current platform is Windows
    /// @return artifact kind, or `null` when no artifact can be applied
    static @Nullable RemoteVersion.Type selectArtifact(RemoteVersion version, boolean canStartJar, boolean windows) {
        if (version.jarUrl() != null && canStartJar) {
            return RemoteVersion.Type.JAR;
        }
        if (version.executableUrl() != null && windows) {
            return RemoteVersion.Type.EXE;
        }
        return null;
    }

    /// Saves window state and pending config writes before the process exits.
    private static void saveWindowStatesAndWait() throws IOException {
        CompletableFuture<Void> future = new CompletableFuture<>();

        Platform.runLater(() -> {
            try {
                Controllers.saveWindowStates();
                future.complete(null);
            } catch (Throwable failure) {
                future.completeExceptionally(failure);
            }
        });

        try {
            future.get();
            FileSaver.waitForAllSaves();
        } catch (ExecutionException failure) {
            throw new IOException("Cannot save launcher settings", failure.getCause());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted waiting for launcher settings", interrupted);
        }
    }

    /// Replaces the installed launcher with the running (downloaded) one.
    ///
    /// @param target installed launcher to replace
    /// @throws IOException when the installed launcher cannot be replaced
    private static void applyUpdate(Path target) throws IOException {
        Path self = getCurrentLocation();
        if (OperatingSystem.CURRENT_OS.isLinuxOrBSD()
                && LinuxDesktopIntegration.isLinuxSelfUpdateAsset(target.getFileName().toString())) {
            LinuxDesktopIntegration.replaceAppImage(self, target);
            return;
        }
        target = requireTarget(target);
        if (isPackagedInstall(target.getParent())) throw new IOException("Packaged launchers require a bootstrap update");
        String workspace = System.getenv("XENON_UPDATE_WORK");
        Path work = workspace == null ? null : Path.of(workspace);
        String expected = workspace == null ? null : System.getenv("XENON_UPDATE_SHA");
        if (workspace != null) {
            if (!Metadata.VERSION.equals(System.getenv("XENON_UPDATE_VERSION"))) {
                deleteUpdateWorkspace(work);
                throw new IOException("Downloaded launcher is not the requested version");
            }
            try {
                verifyDownload(self, expected);
            } catch (IOException failure) {
                deleteUpdateWorkspace(work);
                throw failure;
            }
        } else {
            work = Files.createTempDirectory(target.getParent(), ".xenon-update-");
        }
        Path backup = Files.copy(target, work.resolve("previous.jar"), StandardCopyOption.COPY_ATTRIBUTES);
        if (Files.mismatch(target, backup) != -1) throw new IOException("Failed to copy previous launcher");
        if (workspace != null) {
            String parent = System.getenv("XENON_UPDATE_PARENT");
            if (parent == null || !parent.matches("[0-9]+")) throw new IOException("Missing update parent");
            ProcessHandle previous = ProcessHandle.of(Long.parseLong(parent)).orElse(null);
            Files.createFile(work.resolve("waiting"));
            if (previous != null) {
                try {
                    previous.onExit().get(LOCK_WAIT_MILLIS, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted waiting for previous launcher", ex);
                } catch (ExecutionException | java.util.concurrent.TimeoutException ex) {
                    throw new IOException("Previous launcher is still running", ex);
                }
            }
        }

        installAndConfirm(self, target, backup, expected, 120_000L);
    }

    /// On failure, restart the previous installed binary. Do not overwrite another
    /// update that completed while waiting for the old process to release its JAR.
    static void installAndConfirm(Path self, Path target, Path backup, @Nullable String expected, long timeout)
            throws IOException {
        Path work = backup.getParent();
        if (Files.mismatch(target, backup) != -1) throw new IOException("Installed launcher changed during update");
        Process child = null;
        try {
            if (expected != null) verifyDownload(self, expected);
            installJar(self, target);
            if (expected != null && target.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")) {
                verifyDownload(target, expected);
            }
            ProcessBuilder launcher = javaBuilder(target, "--new-instance");
            launcher.environment().put("XENON_UPDATE_READY", work.resolve("ready").toString());
            launcher.environment().put("XENON_UPDATE_VERSION", Metadata.VERSION);
            child = launcher.start();
            awaitSignal(child, work.resolve("ready"), timeout);
            LOG.info("Updated launcher is ready. Previous launcher saved at " + backup);
        } catch (IOException | RuntimeException failure) {
            try {
                if (child != null && child.isAlive()) {
                    child.destroyForcibly();
                    child.onExit().get(LOCK_WAIT_MILLIS, TimeUnit.MILLISECONDS);
                }
                if (!Files.exists(target) || Files.mismatch(backup, target) != -1) moveWithRetry(backup, target);
                startJava(target, "--new-instance");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                failure.addSuppressed(interrupted);
            } catch (IOException | ExecutionException | java.util.concurrent.TimeoutException rollback) {
                failure.addSuppressed(rollback);
            }
            throw failure;
        }
    }

    /// Signal readiness only after the replacement version has displayed its window.
    public static void confirmReady() {
        String path = System.getenv("XENON_UPDATE_READY");
        if (path == null || !Metadata.VERSION.equals(System.getenv("XENON_UPDATE_VERSION"))) return;
        try {
            Path signal = Path.of(path);
            if (signal.getParent() != null && signal.endsWith("ready")
                    && signal.getParent().getFileName().toString().startsWith(".xenon-update-")) {
                Files.createFile(signal);
            }
        } catch (IOException | RuntimeException failure) {
            LOG.warning("Cannot confirm launcher startup", failure);
        }
    }

    static void awaitSignal(Process process, Path signal, long timeout) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
        while (process.isAlive()) {
            if (Files.isRegularFile(signal)) return;
            if (System.nanoTime() >= deadline) break;
            try {
                Thread.sleep(100);
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted waiting for launcher", failure);
            }
        }
        throw new IOException("Launcher did not confirm " + signal.getFileName());
    }

    /// Keep the exact path referenced by shortcuts. Validate staged bytes before replacement.
    static Path installJar(Path self, Path target) throws IOException {
        Path staging = Files.createTempFile(target.toAbsolutePath().getParent(), ".xenon-next-", "-" + target.getFileName());
        try {
            ExecutableHeaderHelper.copyWithHeader(self, staging);
            try (ZipFile jar = new ZipFile(staging.toFile())) {
                if (jar.getEntry("META-INF/MANIFEST.MF") == null) throw new IOException("Missing launcher manifest");
            }
            if (Files.isExecutable(target) && !Files.isExecutable(staging) && !staging.toFile().setExecutable(true))
                throw new IOException("Cannot preserve executable permissions: " + target);
            moveWithRetry(staging, target);
            return target;
        } finally {
            Files.deleteIfExists(staging);
        }
    }

    /// Bundled launchers must hand the complete executable to the native installer.
    static boolean isPackagedInstall(@Nullable Path directory) {
        if (directory == null) {
            return false;
        }
        if (bootstrapBundleOf(directory) != null) {
            return true;
        }
        return "app".equals(FileUtils.getName(directory))
                && Files.isRegularFile(directory.resolve("Xenon.cfg"));
    }

    /// Moves a file over an existing one, retrying while the previous launcher
    /// still holds the destination.
    ///
    /// @param source file to move
    /// @param target destination, replaced when it exists
    /// @throws IOException when the destination is still locked after the wait
    static void moveWithRetry(Path source, Path target) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LOCK_WAIT_MILLIS);
        while (true) {
            try {
                try {
                    Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
                }
                return;
            } catch (IOException e) {
                if (System.nanoTime() >= deadline) {
                    throw e;
                }
                LOG.info("Waiting for " + target + " to be released");
                try {
                    Thread.sleep(LOCK_RETRY_MILLIS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    /// Hands the downloaded artifact over to a fresh launcher process.
    private static void requestUpdate(RemoteVersion version, RemoteVersion.Type type, Path downloaded) throws IOException {
        Path target = requireTarget(type == RemoteVersion.Type.JAR ? JarUtils.thisJarPath() : findBootstrapExecutable());
        String expected = Objects.requireNonNull(version.integrityFor(type)).checksum();
        verifyDownload(downloaded, expected);
        ProcessBuilder builder = switch (type) {
            case JAR -> javaBuilder(downloaded, APPLY_TO_ARGUMENT, target.toString());
            case EXE -> new ProcessBuilder(downloaded.toAbsolutePath().toString(), "--bootstrap-apply-to", target.toString())
                    .directory(target.getParent().toFile());
        };
        Path work = Files.createTempDirectory(target.getParent(), ".xenon-update-");
        builder.environment().put("XENON_UPDATE_WORK", work.toString());
        builder.environment().put("XENON_UPDATE_PARENT", Long.toString(ProcessHandle.current().pid()));
        builder.environment().put("XENON_UPDATE_SHA", expected);
        builder.environment().put("XENON_UPDATE_VERSION", version.version());
        Process assistant = builder.start();
        try {
            awaitSignal(assistant, work.resolve("waiting"), LOCK_WAIT_MILLIS);
        } catch (IOException failure) {
            assistant.destroyForcibly();
            try {
                assistant.onExit().get(LOCK_WAIT_MILLIS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                failure.addSuppressed(interrupted);
            } catch (ExecutionException | java.util.concurrent.TimeoutException ex) {
                failure.addSuppressed(ex);
            }
            deleteUpdateWorkspace(work);
            throw failure;
        }
    }

    /// Removes the temporary workspace of an update that never started installing.
    private static void deleteUpdateWorkspace(@Nullable Path work) {
        if (work == null || work.getFileName() == null
                || !work.getFileName().toString().startsWith(".xenon-update-")) {
            return;
        }
        if (!FileUtils.deleteDirectoryQuietly(work)) {
            LOG.warning("Failed to remove update workspace " + work);
        }
    }

    static Path requireTarget(@Nullable Path path) throws IOException {
        if (path == null || !Files.isRegularFile(path) || Files.isSymbolicLink(path))
            throw new IOException("Cannot identify the installed launcher");
        Path target = path.toAbsolutePath().normalize();
        if (!Files.isWritable(target.getParent())) throw new IOException("Cannot update " + target);
        return target;
    }

    static void verifyDownload(Path file, @Nullable String expected) throws IOException {
        try (var input = Files.newInputStream(file)) {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            byte[] bytes = new byte[64 * 1024];
            int read;
            while ((read = input.read(bytes)) >= 0) sha.update(bytes, 0, read);
            if (!HexFormat.of().formatHex(sha.digest()).equalsIgnoreCase(expected))
                throw new IOException("Launcher download changed before installation");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    /// Locates the single-file bootstrap executable that produced the running
    /// `Xenon.bundle`.
    ///
    /// The bootstrap starts the bundled launcher and exits immediately, so its
    /// path is not part of the process tree. The bundle records the payload
    /// hash, and each bootstrap executable stores the same hash in its footer;
    /// matching them identifies the exact executable even when several Xenon
    /// builds share a directory.
    ///
    /// @return the bootstrap executable, or `null` for other layouts
    private static @Nullable Path findBootstrapExecutable() {
        String explicit = System.getProperty("xenon.bootstrap.exe", System.getenv("XENON_BOOTSTRAP_EXE"));
        if (StringUtils.isNotBlank(explicit)) {
            Path path = Path.of(explicit);
            if (Files.isRegularFile(path)) {
                return path.toAbsolutePath().normalize();
            }
        }

        Path program = Metadata.PROGRAM_DIRECTORY;
        Path bundle = bootstrapBundleOf(program);
        if (bundle == null) {
            return null;
        }
        return findBootstrapExecutableIn(bundle);
    }

    /// Returns the `Xenon.bundle` directory of a single-file layout.
    ///
    /// The packaged launcher lives at
    /// `<outer>/Xenon.bundle/Xenon/app/Xenon-<version>.jar`, so the bundle is
    /// two levels above the jar directory.
    ///
    /// @param programDirectory directory that contains the launcher jar
    /// @return bundle directory, or `null` for other layouts
    static @Nullable Path bootstrapBundleOf(Path programDirectory) {
        Path appRoot = programDirectory.getParent();
        if (appRoot == null) {
            return null;
        }
        Path bundle = appRoot.getParent();
        return bundle != null && BOOTSTRAP_BUNDLE_NAME.equals(FileUtils.getName(bundle)) ? bundle : null;
    }

    /// Locates the bootstrap executable that produced a bundle directory.
    ///
    /// @param bundle `Xenon.bundle` directory extracted next to the executable
    /// @return matching executable, or `null` when none matches the payload hash
    static @Nullable Path findBootstrapExecutableIn(Path bundle) {
        if (!BOOTSTRAP_BUNDLE_NAME.equals(FileUtils.getName(bundle))) {
            return null;
        }

        Path directory = bundle.getParent();
        if (directory == null) {
            return null;
        }

        String expectedHash;
        try {
            expectedHash = Files.readString(bundle.resolve(".payload.sha256")).trim();
        } catch (IOException e) {
            LOG.warning("Failed to read the bootstrap payload hash", e);
            return null;
        }
        if (expectedHash.isEmpty()) {
            return null;
        }

        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory, "*.exe")) {
            Path match = null;
            String expectedName = "Xenon-" + Metadata.VERSION + ".exe";
            for (Path candidate : stream) {
                String hash = readPayloadHash(candidate);
                if (expectedHash.equalsIgnoreCase(hash)) {
                    if (expectedName.equalsIgnoreCase(FileUtils.getName(candidate))) {
                        return candidate.toAbsolutePath().normalize();
                    }
                    if (match == null) {
                        match = candidate;
                    }
                }
            }
            if (match != null) {
                return match.toAbsolutePath().normalize();
            }
        } catch (IOException e) {
            LOG.warning("Failed to scan for the bootstrap executable", e);
        }
        return null;
    }

    /// Reads the payload SHA-256 from a bootstrap executable footer.
    ///
    /// @param executable candidate executable
    /// @return lowercase hex hash, or `null` when the file is not a Xenon bootstrap
    static @Nullable String readPayloadHash(Path executable) {
        try (SeekableByteChannel channel = Files.newByteChannel(executable, StandardOpenOption.READ)) {
            long size = channel.size();
            if (size < PAYLOAD_FOOTER_SIZE) {
                return null;
            }

            ByteBuffer buffer = ByteBuffer.allocate(PAYLOAD_FOOTER_SIZE);
            channel.position(size - PAYLOAD_FOOTER_SIZE);
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) {
                    return null;
                }
            }
            buffer.flip();

            byte[] magic = new byte[PAYLOAD_MAGIC.length];
            buffer.get(magic);
            if (!Arrays.equals(magic, PAYLOAD_MAGIC)) {
                return null;
            }

            buffer.getLong(); // Payload length
            byte[] hash = new byte[32];
            buffer.get(hash);
            return HexFormat.of().formatHex(hash);
        } catch (IOException e) {
            return null;
        }
    }

    /// Directory that contains the user-visible launcher executable.
    /// Relaunch in a new window while retaining normal instance registration.
    public static void startJava(Path jar, String... appArgs) throws IOException {
        javaBuilder(jar, appArgs.length == 0 ? new String[]{"--new-instance"} : appArgs).start();
    }

    private static ProcessBuilder javaBuilder(Path jar, String... appArgs) throws IOException {
        JavaRuntime java = JavaRuntime.getDefault();
        if (java == null) {
            // jpackage runtime images (the Windows single-file build) do not
            // ship a java launcher, so a jar cannot be started from here.
            throw new IOException("No Java executable is available to start " + jar);
        }

        List<String> commandline = new ArrayList<>();
        commandline.add(java.getBinary().toString());

        try {
            for (String inputArgument : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
                if (forwardOption(inputArgument)) {
                    commandline.add(inputArgument);
                }
            }
        } catch (Throwable ignored) {
            // ManagementFactory not available
            for (Map.Entry<Object, Object> entry : System.getProperties().entrySet()) {
                if (entry.getKey() instanceof String key && key.startsWith("xenon.")
                        && forwardOption("-D" + key + "=" + entry.getValue())) {
                    commandline.add("-D" + key + "=" + entry.getValue());
                }
            }
        }

        commandline.add("-jar");
        commandline.add(jar.toAbsolutePath().toString());
        commandline.addAll(Arrays.asList(appArgs));
        ProcessBuilder builder = new ProcessBuilder(commandline)
                .directory(Paths.get("").toAbsolutePath().toFile()).inheritIO();
        builder.environment().keySet().removeIf(name -> name.startsWith("XENON_UPDATE_"));
        if ("skip".equalsIgnoreCase(builder.environment().getOrDefault("XENON_SINGLE_INSTANCE", "").trim())) {
            builder.environment().remove("XENON_SINGLE_INSTANCE");
        }
        return builder;
    }

    static boolean forwardOption(String argument) {
        return (argument.startsWith("-D") || argument.startsWith("-X"))
                && !(argument.startsWith("-Dxenon.single_instance=")
                && argument.substring("-Dxenon.single_instance=".length()).trim().equalsIgnoreCase("skip"))
                && !argument.startsWith("-Dxenon.version.override=");
    }

    private static Path getCurrentLocation() throws IOException {
        Path path = JarUtils.thisJarPath();
        if (path == null) {
            throw new IOException("Failed to find current Xenon location");
        }
        return path;
    }

    // ==== support for old versions ===
    private static void performMigration() throws IOException {
        LOG.info("Migrating from old versions");

        startJava(getCurrentLocation());
    }

    /**
     * This method must be called from the main thread.
     */
    private static boolean isNestedApplication() {
        StackTraceElement[] stacktrace = Thread.currentThread().getStackTrace();
        for (int i = 0; i < stacktrace.length; i++) {
            StackTraceElement element = stacktrace[i];
            if (Main.class.getName().equals(element.getClassName()) && "main".equals(element.getMethodName())) {
                // we've reached the main method
                return i + 1 != stacktrace.length;
            }
        }
        return false;
    }
}
