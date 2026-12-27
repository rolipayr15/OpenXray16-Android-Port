package org.openxray.android;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

public final class DeferredGameDataTest implements LooseGameData.Source {
    private final AtomicInteger opens = new AtomicInteger();
    private int completed;
    private static final long MODIFIED = 1700000000000L;

    public int workers() { return 4; }
    public boolean deferred() { return true; }
    public InputStream open(String id) {
        opens.incrementAndGet();
        return new ByteArrayInputStream(new byte[]{1, 2, 3});
    }
    public void progress(int n, int count) {
        assert n == completed++;
    }

    private void run(Path profile) throws IOException {
        Map<String, LooseGameData.Entry> files = new LinkedHashMap<>();
        for (String folder : new String[]{"textures", "levels", "sounds", "meshes"})
            for (int i = 0; i < 2500; i++) {
                String name = folder + "/sub folder/asset-" + i;
                files.put(name, new LooseGameData.Entry("doc:" + name, 3, MODIFIED));
            }
        for (int i = 0; i < 100; i++)
            files.put("configs/" + i + ".ltx", new LooseGameData.Entry("config:" + i, 3, MODIFIED));
        files.put("textures/terrain/ground.thm", new LooseGameData.Entry("thm", 3, MODIFIED));
        assert LooseGameData.sync(profile, "cop", files, this) == 101;
        assert opens.get() == 101 && completed == files.size();
        assert Files.readAllLines(profile.resolve("assets-v1")).size() == 10000;
        Path root = profile.resolve("xr-core-smoke/gamedata");
        assert Files.size(root.resolve("textures/terrain/ground.thm")) == 3;
        String asset = "textures/sub folder/asset-17";
        assert !Files.exists(root.resolve(asset));
        for (int i = 0; i < 3; i++)
            LooseGameData.fetch(profile, asset, files.get(asset), this);
        assert opens.get() == 102;
        assert Arrays.equals(Files.readAllBytes(root.resolve(asset)), new byte[]{1, 2, 3});
        completed = 0;
        assert LooseGameData.sync(profile, "cop", files, this) == 0;
        assert Files.readAllLines(profile.resolve("assets-v1")).size() == 9999;
        assert Files.isRegularFile(root.resolve(asset));
        files.put(asset, new LooseGameData.Entry("updated", 3, MODIFIED + 1000));
        completed = 0;
        assert LooseGameData.sync(profile, "cop", files, this) == 0;
        assert !Files.exists(root.resolve(asset));
        LooseGameData.fetch(profile, asset, files.get(asset), this);
        assert opens.get() == 103;
        System.out.println("10101 entries, 101 initial reads with THM, 1 first-use read, 0 repeat reads, 1 update");
    }
    public static void main(String[] args) throws IOException {
        if (!DeferredGameDataTest.class.desiredAssertionStatus()) throw new AssertionError("Use -ea");
        new DeferredGameDataTest().run(Paths.get(args[0]));
    }
}
