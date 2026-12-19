package me.abol.livemarket;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bukkit.Material;

/**
 * Aggregates over the recorded trade history, shared by the
 * {@code /market stats} and {@code /market leaderboard} commands and
 * the leaderboard placeholders so every surface shows the same
 * numbers. Everything here is computed from the recorded history
 * (capped per player by {@code settings.trade-history-entries}) —
 * the same basis the trade placeholders already use.
 */
public final class TradeStats {

    /** One player's recorded-history totals. */
    public record PlayerStats(
            UUID player,
            int trades,
            long boughtUnits,
            long soldUnits,
            double spent,
            double earned,
            Material mostTraded,
            long mostTradedUnits,
            long lastTradeTime) {

        /** Earned minus spent; negative when the player bought more than they sold. */
        public double net() {
            return earned - spent;
        }
    }

    private TradeStats() {
    }

    /** Aggregate one player's recorded trades (newest first, as stored). */
    public static PlayerStats of(UUID player, List<Storage.TradeRecord> trades) {
        long boughtUnits = 0;
        long soldUnits = 0;
        double spent = 0;
        double earned = 0;
        Map<Material, Long> unitsByItem = new HashMap<>();
        Map<Material, Long> newestByItem = new HashMap<>();
        for (Storage.TradeRecord record : trades) {
            if (record.buy()) {
                boughtUnits += record.amount();
                spent += record.total();
            } else {
                soldUnits += record.amount();
                earned += record.total();
            }
            unitsByItem.merge(record.material(), (long) record.amount(), Long::sum);
            newestByItem.merge(record.material(), record.time(), Math::max);
        }
        // Most-traded item by units; ties go to the item traded most
        // recently, so the answer never depends on map iteration order.
        Material mostTraded = null;
        long mostTradedUnits = 0;
        long mostTradedNewest = Long.MIN_VALUE;
        for (Map.Entry<Material, Long> entry : unitsByItem.entrySet()) {
            long newest = newestByItem.get(entry.getKey());
            if (entry.getValue() > mostTradedUnits
                    || (entry.getValue() == mostTradedUnits && newest > mostTradedNewest)) {
                mostTradedUnits = entry.getValue();
                mostTradedNewest = newest;
                mostTraded = entry.getKey();
            }
        }
        long lastTradeTime = trades.isEmpty() ? 0 : trades.get(0).time();
        return new PlayerStats(player, trades.size(), boughtUnits, soldUnits,
                spent, earned, mostTraded, mostTradedUnits, lastTradeTime);
    }

    /**
     * Every player with at least one recorded trade, ranked by trade
     * count (ties: higher earnings first, then player id so the order
     * is stable between calls).
     */
    public static List<PlayerStats> leaderboard(Storage store) {
        List<PlayerStats> board = new ArrayList<>();
        for (Map.Entry<UUID, List<Storage.TradeRecord>> entry : store.allTrades().entrySet()) {
            if (!entry.getValue().isEmpty()) {
                board.add(of(entry.getKey(), entry.getValue()));
            }
        }
        board.sort(Comparator.comparingInt(PlayerStats::trades).reversed()
                .thenComparing(Comparator.comparingDouble(PlayerStats::earned).reversed())
                .thenComparing(stats -> stats.player().toString()));
        return board;
    }
}
