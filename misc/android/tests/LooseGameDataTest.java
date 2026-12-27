package org.openxray.android;

import java.io.*;
import java.nio.file.*;
import java.util.*;

public final class LooseGameDataTest implements LooseGameData.Source {
    private final Map<String, LooseGameData.Entry> files = new LinkedHashMap<>();
    private final Path profile;
    private final Path mirror;
    private final Map<String, byte[]> source = new HashMap<>();

    private LooseGameDataTest(Path profile) {
        this.profile = profile;
        mirror = profile.resolve("xr-core-smoke/gamedata");
    }

    private void put(String path, String content, long modified) {
        byte[] bytes = content.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        source.put(path, bytes);
        files.put(path, new LooseGameData.Entry(path, bytes.length, modified));
    }

    private boolean cancelOnRead, cancelled;
    private int progress;

    public InputStream open(String id) {
        cancelled = cancelOnRead;
        return new ByteArrayInputStream(source.get(id));
    }

    public void checkCancelled() {
        if (cancelled) throw new java.util.concurrent.CancellationException();
    }

    public void progress(int completed, int total) {
        assert total == files.size();
        assert completed == progress++;
    }

    private int sync(String key) throws IOException {
        progress = 0;
        return LooseGameData.sync(profile, key, files, this);
    }

    private void expectFailure() throws IOException {
        try {
            sync("cop");
            throw new AssertionError("Expected failed import");
        } catch (IOException expected) {
            assert !Files.exists(profile.resolve("loose-part"));
        }
    }

    private void run() throws IOException {
        String system = "configs/system.ltx";
        put(system, "old", 1700000000000L);
        put("configs/game.ltx", "game", 1700000000000L);
        put("scripts/_g.script", "script", 1700000000000L);
        put("levels/zaton/level", "world", 1700000000000L);
        put("sounds/music/track.ogg", "audio", 1700000000000L);
        assert sync("cop") == 5;
        assert sync("cop") == 0;
        assert progress == files.size();
        Path save = Files.createDirectories(mirror.resolveSibling("_appdata_/savedgames")).resolve("test.sav");
        Files.writeString(save, "save");
        put(system, "new", 1700000001000L);
        cancelOnRead = true;
        try {
            sync("cop");
            throw new AssertionError("Cancellation ignored");
        } catch (java.util.concurrent.CancellationException expected) {
            assert !Files.exists(profile.resolve("loose-part"));
            assert Files.readString(mirror.resolve(system)).equals("old");
        }
        cancelOnRead = cancelled = false;
        source.put(system, new byte[1]);
        expectFailure();
        assert Files.readString(mirror.resolve(system)).equals("old");
        put(system, "new", 1700000001000L);
        files.remove("levels/zaton/level");
        assert sync("cop") == 1;
        assert Files.readString(mirror.resolve(system)).equals("new");
        assert !Files.exists(mirror.resolve("levels/zaton"));
        put("../_appdata_/savedgames/test.sav", "invalid", 0);
        expectFailure();
        files.remove("../_appdata_/savedgames/test.sav");
        put(system, "abc", 1700000001000L);
        assert sync("other") == 4;
        assert Files.readString(mirror.resolve(system)).equals("abc");
        files.clear();
        assert sync("archive") == 0;
        assert !Files.exists(mirror.resolve(system));
        assert Files.readString(save).equals("save");
    }

    public static void main(String[] args) throws IOException {
        if (!LooseGameDataTest.class.desiredAssertionStatus()) throw new AssertionError("Use -ea");
        new LooseGameDataTest(Paths.get(args[0])).run();
        System.out.println("Loose gamedata mirror checks passed");
    }
}
