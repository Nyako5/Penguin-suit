package dev.penguinsuit.bridge;

import com.google.gson.Gson;
import dev.penguinsuit.config.BridgeConfig;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Bounded delivery journal. Never issue deletes for native images or unrelated clients. */
public final class ClientCleanup {
    private static final int LIMIT = 65536;
    private static final Gson JSON = new Gson();
    private record Delivery(UUID player, String id) {}
    private final LinkedHashSet<Delivery> deliveries = new LinkedHashSet<>();
    private final Map<UUID, LinkedHashSet<String>> players = new HashMap<>();
    private final Path path;
    private final Object writer = new Object();
    private long revision, saved;

    public ClientCleanup(Path path) { this.path = path; }
    public void load() throws IOException {
        if (!Files.exists(path)) return;
        if (Files.size(path) > 8L*1024*1024) throw new IOException("Oversized client cleanup journal");
        try {
            Delivery[] records = JSON.fromJson(Files.readString(path), Delivery[].class);
            if (records == null || records.length > LIMIT) throw new IOException("Invalid cleanup journal");
            for (var d : records) if (d != null && d.player() != null && OwnedMediaIndex.validId(d.id()))
                delivered(d.player(),d.id());
            saved = revision;
        } catch (RuntimeException e) { throw new IOException("Invalid cleanup journal",e); }
    }
    public synchronized void delivered(UUID player, String id) {
        if (!OwnedMediaIndex.validId(id) || !deliveries.add(new Delivery(player,id))) return;
        players.computeIfAbsent(player,k -> new LinkedHashSet<>()).add(id);
        revision++;
        if (deliveries.size() > LIMIT) {
            var first = deliveries.getFirst();
            sent(first.player(),first.id());
        }
    }
    public synchronized void sent(UUID player,String id) {
        if (!deliveries.remove(new Delivery(player,id))) return;
        var ids = players.get(player);
        ids.remove(id);
        if (ids.isEmpty()) players.remove(player);
        revision++;
    }
    public synchronized boolean isEmpty() { return deliveries.isEmpty(); }
    public synchronized List<String> pending(UUID player,Set<String> active,int limit) {
        var ids = players.get(player);
        if (ids == null) return List.of();
        return ids.stream().filter(id -> !active.contains(id)).limit(limit).toList();
    }
    public void flush() throws IOException {
        synchronized (writer) {
            List<Delivery> snapshot;
            long version;
            synchronized(this) {
                if (saved == revision) return;
                version = revision;
                snapshot = List.copyOf(deliveries);
            }
            BridgeConfig.atomicWrite(path,JSON.toJson(snapshot));
            synchronized(this) { saved = version; }
        }
    }
}
