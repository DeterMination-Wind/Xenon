/*
 * Xenon Launcher
 * Copyright (C) 2024-2026  Xenon contributors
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
package determination.xenon.java;

import kala.compress.archivers.ArchiveEntry;
import determination.xenon.task.Task;
import determination.xenon.util.DigestUtils;
import determination.xenon.util.io.FileUtils;
import determination.xenon.util.io.IOUtils;
import determination.xenon.util.tree.ArchiveFileTree;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * @author Glavo
 */
public final class JavaInstallTask extends Task<JavaManifest> {

    private final Path targetDir;
    private final Map<String, Object> update;
    private final Path archiveFile;

    private final Map<String, JavaLocalFiles.Local> files = new LinkedHashMap<>();
    private final ArrayList<String> nameStack = new ArrayList<>();
    private final byte[] buffer = new byte[IOUtils.DEFAULT_BUFFER_SIZE];
    private final MessageDigest messageDigest = DigestUtils.getDigest("SHA-1");

    public JavaInstallTask(Path targetDir, Map<String, Object> update, Path archiveFile) {
        this.targetDir = targetDir;
        this.update = update;
        this.archiveFile = archiveFile;
    }

    @Override
    public void execute() throws Exception {
        setResult(extract());
    }

    /// Extract and describe one JDK in a private staging directory.
    JavaManifest extract() throws IOException {
        JavaInfo info;

        try (ArchiveFileTree<?, ?> tree = ArchiveFileTree.open(archiveFile)) {
            info = JavaInfo.fromArchive(tree);
            copyDirContent(tree, targetDir);
        }

        return new JavaManifest(info, update, files);
    }

    private <F, E extends ArchiveEntry> void copyDirContent(ArchiveFileTree<F, E> tree, Path targetDir) throws IOException {
        Files.createDirectories(targetDir);
        Path root = targetDir.toAbsolutePath().normalize().toRealPath();
        copyDirContent(tree, tree.getRoot().getSubDirs().values().iterator().next(), root, root);
    }

    private <F, E extends ArchiveEntry> void copyDirContent(ArchiveFileTree<F, E> tree, ArchiveFileTree.Dir<E> dir, Path root, Path targetDir) throws IOException {
        Files.createDirectories(targetDir);
        Path realTargetDir = targetDir.toRealPath();
        if (!realTargetDir.startsWith(root)) {
            throw new IOException("Archive directory escapes target root: " + targetDir);
        }

        for (Map.Entry<String, E> pair : dir.getFiles().entrySet()) {
            if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
            String name = pair.getKey();
            if (name.contains("/") || name.contains("\\") || name.equals(".") || name.equals("..")) {
                throw new IOException("Unsafe archive entry name: " + name);
            }
            Path path = realTargetDir.resolve(name).normalize();
            if (!realTargetDir.equals(path.getParent()) || !path.startsWith(root)) {
                throw new IOException("Archive entry escapes target root: " + name);
            }
            E entry = pair.getValue();

            nameStack.add(name);
            if (tree.isLink(entry)) {
                String linkTarget = tree.getLink(entry);
                Path linkTargetPath = Paths.get(linkTarget);
                if (linkTargetPath.isAbsolute() || !realTargetDir.resolve(linkTargetPath).normalize().startsWith(root)) {
                    throw new IOException("Archive symlink escapes target root: " + name + " -> " + linkTarget);
                }
                files.put(String.join("/", nameStack), new JavaLocalFiles.LocalLink(linkTarget));
                Files.createSymbolicLink(path, linkTargetPath);
            } else {
                long size = 0L;

                try (InputStream input = tree.getInputStream(entry);
                     OutputStream output = Files.newOutputStream(path, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
                    messageDigest.reset();

                    int c;
                    while ((c = input.read(buffer)) > 0) {
                        size += c;
                        output.write(buffer, 0, c);
                        messageDigest.update(buffer, 0, c);
                    }
                }

                if (tree.isExecutable(entry))
                    FileUtils.setExecutable(path);

                files.put(String.join("/", nameStack), new JavaLocalFiles.LocalFile(HexFormat.of().formatHex(messageDigest.digest()), size));
            }
            nameStack.remove(nameStack.size() - 1);
        }

        for (Map.Entry<String, ArchiveFileTree.Dir<E>> pair : dir.getSubDirs().entrySet()) {
            String subName = pair.getKey();
            if (subName.contains("/") || subName.contains("\\") || subName.equals(".") || subName.equals("..")) {
                throw new IOException("Unsafe archive subdirectory name: " + subName);
            }
            Path subDir = realTargetDir.resolve(subName).normalize();
            if (!realTargetDir.equals(subDir.getParent()) || !subDir.startsWith(root)) {
                throw new IOException("Archive subdirectory escapes target root: " + subName);
            }
            nameStack.add(subName);
            files.put(String.join("/", nameStack), new JavaLocalFiles.LocalDirectory());
            copyDirContent(tree, pair.getValue(), root, subDir);
            nameStack.remove(nameStack.size() - 1);
        }
    }
}
