package me.abol.livemarket;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.bukkit.Material;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * Persists live prices, price history, daily volumes and player alerts to
 * {@code data.yml}. Saves are serialized on the calling thread and written
 * from an async task, so the main thread never does file I/O.
 *
 * <p>Writes are crash-safe: the snapshot goes to {@code data.yml.tmp}
 * first, the previous file is kept as {@code data.yml.bak}, and the temp
 * file is then moved over {@code data.yml} atomically — a crash mid-save
 * can never leave a torn file behind. If {@code data.yml} is unreadable
 * at load time, the backup is used instead. Writes carry a sequence
 * number and are performed under a lock, so a stale async snapshot can
 * never overwrite a newer one.
 */
public final class YamlStore extends AbstractStore {

    private final File file;
    private final File backupFile;
    private final File tempFile;
    private final Object writeLock = new Object();
    private final AtomicLong saveSequence = new AtomicLong();
    private long lastWrittenSeq = 0;

    public YamlStore(LiveMarket plugin, PriceEngine engine, Debug debug) {
        super(plugin, engine, debug);
        this.file = new File(plugin.getDataFolder(), "data.yml");
        this.backupFile = new File(plugin.getDataFolder(), "data.yml.bak");
        this.tempFile = new File(plugin.getDataFolder(), "data.yml.tmp");
    }

    /** The data file, so another backend can migrate from it on first run. */
    public File dataFile() {
        return file;
    }

    @Override
    public void load() {
        if (!file.exists() && !backupFile.exists()) {
            debug.log("STORE", "load skipped — no data.yml yet (fresh start)");
            return;
        }
        YamlConfiguration data = tryLoad(file);
        if (data == null && backupFile.exists()) {
            plugin.getLogger().warning("data.yml is unreadable — restoring from data.yml.bak.");
            data = tryLoad(backupFile);
        }
        if (data == null) {
            plugin.getLogger().severe("Could not read data.yml or its backup — starting fresh. "
                    + "Prices and alerts were reset; the corrupt files were left on disk.");
            return;
        }
        restore(data);
        int alertCount = alerts.values().stream().mapToInt(List::size).sum();
        int tradeCount = trades.values().stream().mapToInt(List::size).sum();
        debug.log("STORE", "loaded data.yml day=" + engine.currentDay()
                + " items=" + engine.allStates().size() + " alerts=" + alertCount
                + " trades=" + tradeCount + " bytes=" + file.length());
    }

    /** Restore engine state + alerts from a parsed data.yml document. */
    void restore(YamlConfiguration data) {
        engine.restoreDay(data.getString("day"));
        var prices = data.getConfigurationSection("prices");
        if (prices != null) {
            for (String key : prices.getKeys(false)) {
                Material material = Material.matchMaterial(key);
                PriceEngine.ItemState state = material != null ? engine.state(material) : null;
                if (state != null) {
                    PriceEngine.ItemDef def = engine.def(material);
                    double stored = prices.getDouble(key, def.base);
                    state.price = Math.min(def.ceiling, Math.max(def.floor, stored));
                }
            }
        }
        var history = data.getConfigurationSection("history");
        if (history != null) {
            for (String key : history.getKeys(false)) {
                Material material = Material.matchMaterial(key);
                PriceEngine.ItemState state = material != null ? engine.state(material) : null;
                if (state != null) {
                    state.history.clear();
                    for (double point : history.getDoubleList(key)) {
                        state.history.addLast(point);
                    }
                    while (state.history.size() > engine.historySize()) {
                        state.history.removeFirst();
                    }
                }
            }
        }
        var dayStart = data.getConfigurationSection("day-start");
        if (dayStart != null) {
            for (String key : dayStart.getKeys(false)) {
                Material material = Material.matchMaterial(key);
                PriceEngine.ItemState state = material != null ? engine.state(material) : null;
                if (state != null) {
                    state.dayStartPrice = dayStart.getDouble(key, state.price);
                }
            }
        }
        var volumes = data.getConfigurationSection("daily-volume");
        if (volumes != null) {
            for (String key : volumes.getKeys(false)) {
                Material material = Material.matchMaterial(key);
                PriceEngine.ItemState state = material != null ? engine.state(material) : null;
                if (state != null) {
                    state.dailyVolume = volumes.getLong(key, 0);
                }
            }
        }
        // Prices, day-starts and volumes are in — if the stored day is
        // not today, roll over now so yesterday's volume is never
        // reported as today's.
        engine.rollDay();
        var alertsSection = data.getConfigurationSection("alerts");
        if (alertsSection != null) {
            for (String uuidKey : alertsSection.getKeys(false)) {
                try {
                    UUID uuid = UUID.fromString(uuidKey);
                    for (String encoded : alertsSection.getStringList(uuidKey)) {
                        String[] parts = encoded.split("\\|");
                        if (parts.length == 3) {
                            Material material = Material.matchMaterial(parts[0]);
                            if (material != null) {
                                restoreAlert(uuid, material,
                                        Boolean.parseBoolean(parts[1]),
                                        Double.parseDouble(parts[2]));
                            }
                        }
                    }
                } catch (IllegalArgumentException ignored) {
                    // Skip malformed entries rather than failing the load.
                }
            }
        }
        var tradesSection = data.getConfigurationSection("trade-history");
        if (tradesSection != null) {
            for (String uuidKey : tradesSection.getKeys(false)) {
                try {
                    UUID uuid = UUID.fromString(uuidKey);
                    for (String encoded : tradesSection.getStringList(uuidKey)) {
                        TradeRecord record = decodeTrade(encoded);
                        if (record != null) {
                            restoreTrade(uuid, record);
                        }
                    }
                } catch (IllegalArgumentException ignored) {
                    // Skip malformed entries rather than failing the load.
                }
            }
        }
    }

    /** Serialize now (cheap, in memory); write the file asynchronously. */
    @Override
    public void saveAsync() {
        clearDirty();
        String text = serialize();
        long seq = saveSequence.incrementAndGet();
        debug.log("STORE", "save scheduled bytes=" + text.length() + " items=" + engine.allStates().size());
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            synchronized (writeLock) {
                if (seq <= lastWrittenSeq) {
                    return; // a newer snapshot already landed — never go backwards
                }
                try {
                    writeAtomically(text);
                    lastWrittenSeq = seq;
                } catch (IOException e) {
                    plugin.getLogger().warning("Could not save data.yml: " + e.getMessage());
                    markDirty(); // retry on the next scheduled save
                }
            }
        });
    }

    /** Final save on shutdown — synchronous, complete (prices + alerts). */
    @Override
    public void saveNow() {
        clearDirty();
        String text = serialize();
        synchronized (writeLock) {
            try {
                writeAtomically(text);
                // Any async save still in flight is now stale by definition.
                lastWrittenSeq = saveSequence.incrementAndGet();
            } catch (IOException e) {
                plugin.getLogger().warning("Could not save data.yml on shutdown: " + e.getMessage());
            }
        }
    }

    private String serialize() {
        YamlConfiguration data = new YamlConfiguration();
        data.set("day", engine.currentDay());
        for (Map.Entry<Material, PriceEngine.ItemState> entry : engine.allStates().entrySet()) {
            String name = entry.getKey().name();
            PriceEngine.ItemState state = entry.getValue();
            data.set("prices." + name, state.price);
            data.set("history." + name, new ArrayList<>(state.history));
            data.set("day-start." + name, state.dayStartPrice);
            data.set("daily-volume." + name, state.dailyVolume);
        }
        for (Map.Entry<UUID, List<Alert>> entry : alerts.entrySet()) {
            List<String> encoded = new ArrayList<>();
            for (Alert alert : entry.getValue()) {
                encoded.add(alert.material().name() + "|" + alert.above() + "|" + alert.target());
            }
            data.set("alerts." + entry.getKey(), encoded);
        }
        for (Map.Entry<UUID, List<TradeRecord>> entry : trades.entrySet()) {
            List<String> encoded = new ArrayList<>();
            for (TradeRecord record : entry.getValue()) {
                encoded.add(encodeTrade(record));
            }
            data.set("trade-history." + entry.getKey(), encoded);
        }
        return data.saveToString();
    }

    /**
     * Write via a temp file, keep the previous file as the backup, then
     * move the temp file over data.yml (atomically where supported), so
     * readers only ever see a complete snapshot.
     */
    private void writeAtomically(String text) throws IOException {
        Files.writeString(tempFile.toPath(), text, StandardCharsets.UTF_8);
        if (file.exists()) {
            Files.copy(file.toPath(), backupFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        try {
            Files.move(tempFile.toPath(), file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tempFile.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Load one file, returning null (with a log line) when it cannot be parsed. */
    private YamlConfiguration tryLoad(File source) {
        if (!source.exists()) {
            return null;
        }
        try {
            YamlConfiguration data = new YamlConfiguration();
            data.load(source);
            return data;
        } catch (IOException | InvalidConfigurationException e) {
            plugin.getLogger().warning("Failed to parse " + source.getName() + ": " + e.getMessage());
            return null;
        }
    }
}
