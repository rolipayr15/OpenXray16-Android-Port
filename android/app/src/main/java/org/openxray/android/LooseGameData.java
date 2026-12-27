package org.openxray.android;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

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
        default boolean deferred() { return false; }
        default int workers() { return 1; }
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
        Set<Path> parents = new HashSet<>();
        Map<Path, Entry> pending = new LinkedHashMap<>();
        for (String name : files.keySet()) {
            source.checkCancelled();
            Path path = root.resolve(name).normalize();
            if (!path.startsWith(root) || path.equals(root) || name.contains("\\") ||
                    !path.equals(root.resolve(name)) || name.startsWith("/") || name.isEmpty())
                throw new IOException("Invalid asset path");
            wanted.add(path);
            pending.put(path, files.get(name));
        }
        // Only this mirror belongs to the importer. Saves are in sibling _appdata_.
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                    throws IOException {
                source.checkCancelled();
                if (!attrs.isRegularFile() || (!file.equals(root.resolve("android_smoke.txt")) &&
                        (!reuse || !wanted.contains(file))))
                    Files.delete(file);
                else {
                    Entry entry = pending.get(file);
                    if (reuse && entry != null && entry.modified > 0 && entry.size == attrs.size() &&
                            entry.modified == attrs.lastModifiedTime().toMillis())
                        pending.remove(file);
                }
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
        // Publish this table before the profile ready marker. Only missing
        // heavy assets need a provider lookup. Previously cached files stay local.
        if (source.deferred()) {
            try (BufferedWriter index = Files.newBufferedWriter(profile.resolve("assets-v1"))) {
                Iterator<Map.Entry<Path, Entry>> it = pending.entrySet().iterator();
                while (it.hasNext()) {
                    source.checkCancelled();
                    Map.Entry<Path, Entry> item = it.next();
                    String name = root.relativize(item.getKey()).toString();
                    Entry entry = item.getValue();
                    // TextureDescrManager opens every texture thumbnail header
                    // at startup. Import these with the parallel bootstrap batch.
                    if (name.startsWith("textures/") && name.endsWith(".thm")) continue;
                    if (!(name.startsWith("textures/") || name.startsWith("sounds/") ||
                            name.startsWith("meshes/") || name.startsWith("levels/")) ||
                            entry.size <= 0 || entry.size > Integer.MAX_VALUE ||
                            !safeField(name) || !safeField(entry.id)) continue;
                    Files.deleteIfExists(item.getKey());
                    index.write(entry.size + "\t" + entry.modified + "\t" + name + "\t" + entry.id);
                    index.newLine();
                    it.remove();
                }
            }
        }
        int skipped = files.size() - pending.size();
        for (int i = 0; i < skipped; i++) source.progress(i, files.size());
        if (pending.isEmpty()) return 0;

        long required = 0;
        for (Map.Entry<Path, Entry> item : pending.entrySet()) {
            source.checkCancelled();
            Path path = item.getKey();
            if (parents.add(path.getParent())) Files.createDirectories(path.getParent());
            required += Math.max(0, item.getValue().size - path.toFile().length());
        }
        if (required > profile.toFile().getUsableSpace())
            throw new IOException("Insufficient space for gamedata: need " + required + " bytes");

        // One reusable buffer and one scratch path per worker. No unbounded
        // per-file futures. Wait for all writers before publishing the index.
        List<Map.Entry<Path, Entry>> queue = new ArrayList<>(pending.entrySet());
        int workers = Math.max(1, Math.min(Math.min(source.workers(), 6), queue.size()));
        AtomicInteger next = new AtomicInteger();
        AtomicInteger completed = new AtomicInteger(skipped);
        AtomicReference<Exception> failure = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(workers);
        for (int i = 0; i < workers; ++i) {
            Path part = profile.resolve("loose-part-" + i);
            new Thread(() -> {
                try {
                    byte[] buffer = new byte[256 * 1024];
                    Files.deleteIfExists(part);
                    while (failure.get() == null) {
                        source.checkCancelled();
                        int index = next.getAndIncrement();
                        if (index >= queue.size()) break;
                        Map.Entry<Path, Entry> item = queue.get(index);
                        copy(source, item.getValue(), item.getKey(), part, buffer);
                        synchronized (completed) {
                            source.progress(completed.getAndIncrement(), files.size());
                        }
                    }
                } catch (IOException | RuntimeException e) {
                    failure.compareAndSet(null, e);
                } finally {
                    done.countDown();
                }
            }, "asset-import-" + i).start();
        }
        boolean interrupted = false;
        while (done.getCount() > 0) {
            try { done.await(); }
            catch (InterruptedException e) {
                interrupted = true;
                failure.compareAndSet(null, new IOException("Interrupted import", e));
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        Exception error = failure.get();
        if (error instanceof RuntimeException) throw (RuntimeException)error;
        if (error != null) throw (IOException)error;
        if (completed.get() != files.size()) throw new IOException("Incomplete worker batch");
        return queue.size();
    }

    private static boolean safeField(String field) {
        for (int i = 0; i < field.length(); ++i)
            if (field.charAt(i) < 32 || Character.isSurrogate(field.charAt(i))) return false;
        return true;
    }

    private static final ThreadLocal<byte[]> buffer = ThreadLocal.withInitial(() -> new byte[128 * 1024]);

    // Separate temporary files let voice prefetch and foreground reads overlap.
    private static final Object[] fetchLocks = new Object[64];
    static {
        for (int i = 0; i < fetchLocks.length; i++) fetchLocks[i] = new Object();
    }

    static void fetch(Path profile, String relative, Entry entry, Source source) throws IOException {
        Path root = profile.resolve("xr-core-smoke/gamedata");
        Path path = root.resolve(relative).normalize();
        if (!path.startsWith(root) || path.equals(root) || !root.resolve(relative).equals(path))
            throw new IOException("Invalid asset path");
        int stripe = relative.hashCode() & (fetchLocks.length - 1);
        synchronized (fetchLocks[stripe]) {
            if (Files.isRegularFile(path) && Files.size(path) == entry.size) return;
            Files.createDirectories(path.getParent());
            Path part = profile.resolve("asset-part-" + stripe);
            Files.deleteIfExists(part);
            copy(source, entry, path, part, buffer.get());
        }
    }

    private static void copy(Source source, Entry entry, Path path, Path part, byte[] buffer)
            throws IOException {
        boolean moved = false;
        try {
            long bytes = 0;
            try (InputStream in = source.open(entry.id);
                 OutputStream out = Files.newOutputStream(part, StandardOpenOption.CREATE_NEW)) {
                if (in == null) throw new IOException("Cannot open asset");
                int n;
                while ((n = in.read(buffer)) != -1) {
                    source.checkCancelled();
                    out.write(buffer, 0, n);
                    bytes += n;
                }
            }
            if (entry.size >= 0 && bytes != entry.size)
                throw new IOException("Incomplete gamedata file: " + path.getFileName());
            Files.setLastModifiedTime(part, FileTime.fromMillis(Math.max(0, entry.modified)));
            Files.move(part, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            moved = true;
        } finally {
            if (!moved) Files.deleteIfExists(part);
        }
    }
}
