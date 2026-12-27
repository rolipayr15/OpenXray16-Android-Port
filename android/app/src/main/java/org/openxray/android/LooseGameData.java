package org.openxray.android;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.*;

// The engine needs seekable files, directory enumeration and mmap. Keep a
// profile-local mirror instead of retaining a descriptor for every asset.
final class LooseGameData {
    static final class Entry {
        final String id;
        final long size, modified;

        Entry(String id, long size, long modified) {
            this.id = id;
            this.size = size;
            this.modified = modified;
        }
    }

    interface Source {
        InputStream open(String id) throws IOException;
        default void checkCancelled() { }
        void progress(int completed, int total);
    }

    static int sync(Path profile, String sourceKey, Map<String, Entry> files, Source source)
            throws IOException {
        Path root = profile.resolve("xr-core-smoke/gamedata");
        Path owner = profile.resolve("loose-source");
        Path temp = profile.resolve("loose-part");
        if (Files.isSymbolicLink(root) || Files.isSymbolicLink(root.getParent()))
            throw new IOException("Invalid cache directory");
        Files.createDirectories(root);
        boolean reuse = Files.isRegularFile(owner) &&
            Arrays.equals(Files.readAllBytes(owner), sourceKey.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Set<Path> wanted = new HashSet<>();
        for (String name : files.keySet()) {
            source.checkCancelled();
            Path path = root.resolve(name).normalize();
            if (!path.startsWith(root) || path.equals(root) || name.contains("\\") ||
                    !path.equals(root.resolve(name)) || name.startsWith("/") || name.isEmpty())
                throw new IOException("Invalid asset path");
            wanted.add(path);
        }
        // Only this mirror belongs to the importer. Saves are in sibling _appdata_.
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                    throws IOException {
                source.checkCancelled();
                if (!attrs.isRegularFile() || (!file.equals(root.resolve("android_smoke.txt")) &&
                        (!reuse || !wanted.contains(file))))
                    Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult postVisitDirectory(Path dir, IOException error)
                    throws IOException {
                if (error != null) throw error;
                if (!dir.equals(root)) {
                    try { Files.delete(dir); } catch (DirectoryNotEmptyException ignored) { }
                }
                return FileVisitResult.CONTINUE;
            }
        });
        Files.deleteIfExists(temp);
        if (!reuse) {
            Files.write(temp, sourceKey.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            Files.move(temp, owner, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }
        int copied = 0, completed = 0;
        byte[] buffer = new byte[256 * 1024];
        for (Map.Entry<String, Entry> item : files.entrySet()) {
            Path path = root.resolve(item.getKey());
            Entry entry = item.getValue();
            source.checkCancelled();
            source.progress(completed, files.size());
            ++completed;
            if (reuse && entry.modified > 0 && entry.size >= 0 && Files.isRegularFile(path) &&
                    Files.size(path) == entry.size &&
                    Files.getLastModifiedTime(path).toMillis() == entry.modified)
                continue;
            Files.createDirectories(path.getParent());
            if (entry.size > profile.toFile().getUsableSpace())
                throw new IOException("Insufficient space for gamedata");
            try {
                try (InputStream in = source.open(entry.id);
                     OutputStream out = Files.newOutputStream(temp, StandardOpenOption.CREATE_NEW)) {
                    if (in == null) throw new IOException("Cannot open asset");
                    int n;
                    while ((n = in.read(buffer)) != -1) {
                        source.checkCancelled();
                        out.write(buffer, 0, n);
                    }
                }
                if (entry.size >= 0 && Files.size(temp) != entry.size)
                    throw new IOException("Incomplete gamedata file: " + item.getKey());
                Files.setLastModifiedTime(temp, FileTime.fromMillis(Math.max(0, entry.modified)));
                Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                ++copied;
            } finally {
                Files.deleteIfExists(temp);
            }
        }
        return copied;
    }
}
