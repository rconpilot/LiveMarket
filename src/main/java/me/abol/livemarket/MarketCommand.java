package me.abol.livemarket;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

/** /market — all subcommands. Prices and trading live in the engine/manager. */
public final class MarketCommand implements CommandExecutor, TabCompleter {

    private final LiveMarket plugin;
    private final PriceEngine engine;
    private final MarketManager manager;
    private final Storage store;
    private final MarketGui gui;

    public MarketCommand(LiveMarket plugin, PriceEngine engine, MarketManager manager,
                         Storage store, MarketGui gui) {
        this.plugin = plugin;
        this.engine = engine;
        this.manager = manager;
        this.store = store;
        this.gui = gui;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        Msg msg = plugin.msg();
        plugin.debug().log("CMD", "sender=" + sender.getName() + " /market " + String.join(" ", args));
        if (args.length == 0) {
            if (sender instanceof Player player) {
                if (!player.hasPermission("livemarket.use")) {
                    msg.send(sender, "no-permission");
                    return true;
                }
                gui.openShop(player);
            } else {
                sendHelp(sender);
            }
            return true;
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "buy" -> trade(sender, args, true);
            case "sell" -> trade(sender, args, false);
            case "sellall" -> sellAll(sender);
            case "price" -> price(sender, args);
            case "top" -> top(sender);
            case "stats" -> stats(sender, args);
            case "leaderboard" -> leaderboard(sender, args);
            case "dashboard" -> dashboard(sender);
            case "history" -> history(sender, args);
            case "alert" -> alert(sender, args);
            case "alerts" -> alerts(sender);
            case "pause" -> admin(sender, () -> {
                manager.setPaused(true);
                plugin.getLogger().info("Admin " + sender.getName() + " paused trading.");
                msg.send(sender, "pause-done");
            });
            case "resume" -> admin(sender, () -> {
                manager.setPaused(false);
                plugin.getLogger().info("Admin " + sender.getName() + " resumed trading.");
                msg.send(sender, "resume-done");
            });
            case "reload" -> admin(sender, () -> {
                plugin.reloadAll();
                msg.send(sender, "reloaded");
            });
            case "debug" -> debugToggle(sender, args);
            case "setprice" -> setPrice(sender, args);
            case "reset" -> reset(sender, args);
            case "help" -> sendHelp(sender);
            default -> sendHelp(sender);
        }
        return true;
    }

    private void trade(CommandSender sender, String[] args, boolean buy) {
        Msg msg = plugin.msg();
        if (!(sender instanceof Player player)) {
            msg.send(sender, "player-only");
            return;
        }
        if (args.length < 2) {
            sendHelp(sender);
            return;
        }
        Material material = resolveItem(sender, args[1]);
        if (material == null) {
            return;
        }
        int amount = 1;
        if (args.length >= 3) {
            amount = parseAmount(sender, args[2]);
            if (amount < 0) {
                return;
            }
        }
        if (!buy) {
            int have = MarketManager.countItems(player.getInventory(), material);
            if (have < amount) {
                msg.send(player, "not-enough-items",
                        "have", String.valueOf(have), "item", MarketGui.pretty(material));
                return;
            }
        }
        MarketManager.TradeOutcome outcome = buy
                ? manager.buy(player, material, amount)
                : manager.sell(player, material, amount);
        sendTradeMessage(plugin, player, buy, material, amount, outcome);
    }

    private void sellAll(CommandSender sender) {
        Msg msg = plugin.msg();
        if (!(sender instanceof Player player)) {
            msg.send(sender, "player-only");
            return;
        }
        if (!player.hasPermission("livemarket.sell")) {
            msg.send(sender, "no-permission");
            return;
        }
        if (manager.isPaused()) {
            msg.send(player, "trading-paused");
            return;
        }
        double total = manager.sellAll(player);
        if (total <= 0) {
            msg.send(player, "sold-nothing");
        } else {
            msg.send(player, "sold-all", "gain", Msg.money(total));
        }
    }

    private void price(CommandSender sender, String[] args) {
        Msg msg = plugin.msg();
        if (!sender.hasPermission("livemarket.use")) {
            msg.send(sender, "no-permission");
            return;
        }
        if (args.length < 2) {
            msg.send(sender, "price-header");
            for (PriceEngine.ItemDef def : engine.defs().values()) {
                sendPriceLine(sender, def.material);
            }
            return;
        }
        Material material = resolveItem(sender, args[1]);
        if (material != null) {
            sendPriceLine(sender, material);
        }
    }

    private void sendPriceLine(CommandSender sender, Material material) {
        PriceEngine.ItemDef def = engine.def(material);
        plugin.msg().send(sender, "price-info",
                "item", MarketGui.pretty(material),
                "price", Msg.money(engine.price(material)),
                "base", Msg.money(def.base),
                "trend", engine.trend(material));
    }

    private void top(CommandSender sender) {
        Msg msg = plugin.msg();
        if (!sender.hasPermission("livemarket.use")) {
            msg.send(sender, "no-permission");
            return;
        }
        List<Material> movers = engine.topMovers(5);
        if (movers.isEmpty()) {
            msg.send(sender, "top-empty");
            return;
        }
        msg.send(sender, "top-header");
        for (Material material : movers) {
            msg.send(sender, "top-line",
                    "item", MarketGui.pretty(material),
                    "change", String.format("%+.1f", engine.dayChange(material)),
                    "price", Msg.money(engine.price(material)));
        }
    }

    private void history(CommandSender sender, String[] args) {
        Msg msg = plugin.msg();
        if (!sender.hasPermission("livemarket.use")) {
            msg.send(sender, "no-permission");
            return;
        }
        // /market history [item] [page] — your own trades (players only).
        // /market history <player> [item] [page] — someone else's trades
        // (admins, console included). The item and the page may come in
        // either order; a bare number is a page, a tradable name is an
        // item, and anything else is a player name.
        Material filter = null;
        int page = 1;
        String targetName = null;
        for (int i = 1; i < args.length; i++) {
            try {
                page = Integer.parseInt(args[i]);
                continue;
            } catch (NumberFormatException ignored) {
                // Not a page number — an item or a player name.
            }
            Material material = Material.matchMaterial(args[i].toUpperCase(Locale.ROOT));
            if (material != null && engine.def(material) != null) {
                filter = material;
            } else if (material != null) {
                // A real item, just not traded here — say so, as before.
                msg.send(sender, "unknown-item", "item", args[i]);
                return;
            } else if (targetName == null) {
                targetName = args[i];
            } else {
                msg.send(sender, "history-usage");
                return;
            }
        }
        java.util.UUID targetId;
        String targetLabel = null;
        if (targetName == null) {
            if (!(sender instanceof Player player)) {
                msg.send(sender, "player-only");
                return;
            }
            targetId = player.getUniqueId();
        } else {
            if (!sender.hasPermission("livemarket.admin")) {
                msg.send(sender, "no-permission");
                return;
            }
            org.bukkit.OfflinePlayer target = resolvePlayer(targetName);
            if (target == null) {
                msg.send(sender, "unknown-player", "player", targetName);
                return;
            }
            targetId = target.getUniqueId();
            targetLabel = target.getName() != null ? target.getName() : targetName;
        }
        List<Storage.TradeRecord> shown = new ArrayList<>();
        for (Storage.TradeRecord record : store.tradesOf(targetId)) {
            if (filter == null || record.material() == filter) {
                shown.add(record);
            }
        }
        if (shown.isEmpty()) {
            if (targetLabel == null) {
                msg.send(sender, "history-empty");
            } else {
                msg.send(sender, "history-empty-other", "player", targetLabel);
            }
            return;
        }
        int pageSize = 8;
        int pages = (shown.size() + pageSize - 1) / pageSize;
        if (page < 1 || page > pages) {
            msg.send(sender, "history-usage");
            return;
        }
        if (targetLabel == null) {
            msg.send(sender, "history-header",
                    "page", String.valueOf(page), "pages", String.valueOf(pages));
        } else {
            msg.send(sender, "history-header-other",
                    "player", targetLabel,
                    "page", String.valueOf(page), "pages", String.valueOf(pages));
        }
        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
        for (int i = (page - 1) * pageSize; i < Math.min(shown.size(), page * pageSize); i++) {
            Storage.TradeRecord record = shown.get(i);
            String time = Instant.ofEpochMilli(record.time())
                    .atZone(ZoneId.systemDefault()).format(fmt);
            msg.send(sender, "history-line",
                    "time", time,
                    "side", record.buy() ? "<green>BOUGHT</green>" : "<gold>SOLD</gold>",
                    "amount", String.valueOf(record.amount()),
                    "item", MarketGui.pretty(record.material()),
                    "unit", Msg.money(record.unit()),
                    "total", Msg.money(record.total()));
        }
    }

    /**
     * Find a player by name for the admin history view: online players
     * first, then offline players who actually have recorded trades.
     * Unknown names return null — Bukkit's name-based offline lookup
     * would happily invent a profile for any string.
     */
    private org.bukkit.OfflinePlayer resolvePlayer(String name) {
        Player online = plugin.getServer().getPlayerExact(name);
        if (online != null) {
            return online;
        }
        for (java.util.UUID id : store.allTrades().keySet()) {
            org.bukkit.OfflinePlayer candidate = plugin.getServer().getOfflinePlayer(id);
            if (candidate.getName() != null && candidate.getName().equalsIgnoreCase(name)) {
                return candidate;
            }
        }
        return null;
    }

    private void stats(CommandSender sender, String[] args) {
        Msg msg = plugin.msg();
        if (!sender.hasPermission("livemarket.use")) {
            msg.send(sender, "no-permission");
            return;
        }
        // /market stats — the market overview.
        // /market stats <player> — one player's recorded totals. Your
        // own stats need no extra permission; another player's follow
        // the history rule and need livemarket.admin.
        if (args.length > 1) {
            if (args.length > 2) {
                msg.send(sender, "stats-usage");
                return;
            }
            playerStats(sender, args[1]);
            return;
        }
        long totalTrades = 0;
        for (List<Storage.TradeRecord> trades : store.allTrades().values()) {
            totalTrades += trades.size();
        }
        engine.rollDay(); // daily numbers must never wait for a decay tick
        long volumeToday = 0;
        Material busiest = null;
        long busiestVolume = 0;
        for (PriceEngine.ItemDef def : engine.defs().values()) {
            PriceEngine.ItemState state = engine.state(def.material);
            if (state == null) {
                continue;
            }
            volumeToday += state.dailyVolume;
            if (state.dailyVolume > busiestVolume) {
                busiestVolume = state.dailyVolume;
                busiest = def.material;
            }
        }
        msg.send(sender, "stats-header");
        msg.send(sender, "stats-trades", "count", String.valueOf(totalTrades));
        msg.send(sender, "stats-volume", "volume", String.valueOf(volumeToday));
        if (busiest == null) {
            msg.send(sender, "stats-quiet");
            return;
        }
        msg.send(sender, "stats-busiest",
                "item", MarketGui.pretty(busiest), "volume", String.valueOf(busiestVolume));
        List<Material> movers = engine.topMovers(1);
        if (!movers.isEmpty()) {
            Material mover = movers.get(0);
            msg.send(sender, "stats-mover",
                    "item", MarketGui.pretty(mover),
                    "change", String.format("%+.1f", engine.dayChange(mover)),
                    "price", Msg.money(engine.price(mover)));
        }
    }

    /** One player's recorded totals, from {@code /market stats <player>}. */
    private void playerStats(CommandSender sender, String targetName) {
        Msg msg = plugin.msg();
        org.bukkit.OfflinePlayer target = resolvePlayer(targetName);
        if (target == null) {
            // A name that matches the sender is still their own stats,
            // even before their first trade is recorded.
            if (sender instanceof Player player && player.getName().equalsIgnoreCase(targetName)) {
                target = player;
            } else {
                msg.send(sender, "unknown-player", "player", targetName);
                return;
            }
        }
        boolean self = sender instanceof Player player
                && player.getUniqueId().equals(target.getUniqueId());
        if (!self && !sender.hasPermission("livemarket.admin")) {
            msg.send(sender, "no-permission");
            return;
        }
        String label = target.getName() != null ? target.getName() : targetName;
        TradeStats.PlayerStats stats = TradeStats.of(target.getUniqueId(), store.tradesOf(target.getUniqueId()));
        if (stats.trades() == 0) {
            msg.send(sender, self ? "stats-player-empty" : "stats-player-empty-other", "player", label);
            return;
        }
        msg.send(sender, "stats-player-header", "player", label);
        msg.send(sender, "stats-player-trades", "count", String.valueOf(stats.trades()));
        msg.send(sender, "stats-player-units",
                "bought", String.valueOf(stats.boughtUnits()),
                "sold", String.valueOf(stats.soldUnits()));
        msg.send(sender, "stats-player-money",
                "spent", Msg.money(stats.spent()),
                "earned", Msg.money(stats.earned()),
                "net", (stats.net() < 0 ? "-" : "+") + Msg.money(Math.abs(stats.net())));
        msg.send(sender, "stats-player-favorite",
                "item", MarketGui.pretty(stats.mostTraded()),
                "units", String.valueOf(stats.mostTradedUnits()));
        String last = Instant.ofEpochMilli(stats.lastTradeTime())
                .atZone(ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
        msg.send(sender, "stats-player-last", "time", last);
    }

    /** Trader leaderboard: most recorded trades first, 10 per page. */
    private void leaderboard(CommandSender sender, String[] args) {
        Msg msg = plugin.msg();
        if (!sender.hasPermission("livemarket.use")) {
            msg.send(sender, "no-permission");
            return;
        }
        int page = 1;
        if (args.length > 1) {
            try {
                page = Integer.parseInt(args[1]);
            } catch (NumberFormatException e) {
                msg.send(sender, "leaderboard-usage");
                return;
            }
        }
        if (args.length > 2) {
            msg.send(sender, "leaderboard-usage");
            return;
        }
        List<TradeStats.PlayerStats> board = TradeStats.leaderboard(store);
        if (board.isEmpty()) {
            msg.send(sender, "leaderboard-empty");
            return;
        }
        int pageSize = 10;
        int pages = (board.size() + pageSize - 1) / pageSize;
        if (page < 1 || page > pages) {
            msg.send(sender, "leaderboard-usage");
            return;
        }
        msg.send(sender, "leaderboard-header",
                "page", String.valueOf(page), "pages", String.valueOf(pages));
        for (int i = (page - 1) * pageSize; i < Math.min(board.size(), page * pageSize); i++) {
            TradeStats.PlayerStats stats = board.get(i);
            msg.send(sender, "leaderboard-line",
                    "rank", String.valueOf(i + 1),
                    "player", playerName(stats.player()),
                    "trades", String.valueOf(stats.trades()),
                    "earned", Msg.money(stats.earned()));
        }
    }

    /** Display name for a trader; falls back to a short id if Bukkit lost the name. */
    private String playerName(java.util.UUID id) {
        org.bukkit.OfflinePlayer player = plugin.getServer().getOfflinePlayer(id);
        return player.getName() != null ? player.getName() : id.toString().substring(0, 8);
    }

    /** /market dashboard — where the read-only web dashboard lives (admin). */
    private void dashboard(CommandSender sender) {
        admin(sender, () -> {
            Dashboard dashboard = plugin.dashboard();
            if (dashboard != null && dashboard.isRunning()) {
                plugin.msg().send(sender, "dashboard-address", "url", dashboard.url());
            } else {
                plugin.msg().send(sender, "dashboard-disabled");
            }
        });
    }

    private void alert(CommandSender sender, String[] args) {
        Msg msg = plugin.msg();
        if (!(sender instanceof Player player)) {
            msg.send(sender, "player-only");
            return;
        }
        if (!player.hasPermission("livemarket.use")) {
            msg.send(sender, "no-permission");
            return;
        }
        if (args.length >= 3 && args[2].equalsIgnoreCase("remove")) {
            Material material = resolveItem(sender, args[1]);
            if (material == null) {
                return;
            }
            if (store.removeAlert(player.getUniqueId(), material)) {
                store.saveAsync();
            }
            msg.send(player, "alert-removed", "item", MarketGui.pretty(material));
            return;
        }
        if (args.length < 4) {
            msg.send(player, "alert-usage");
            return;
        }
        Material material = resolveItem(sender, args[1]);
        if (material == null) {
            return;
        }
        boolean above;
        if (args[2].equalsIgnoreCase("above")) {
            above = true;
        } else if (args[2].equalsIgnoreCase("below")) {
            above = false;
        } else {
            msg.send(player, "alert-usage");
            return;
        }
        double target;
        try {
            target = Double.parseDouble(args[3]);
        } catch (NumberFormatException e) {
            msg.send(player, "alert-usage");
            return;
        }
        if (target <= 0) {
            msg.send(player, "alert-usage");
            return;
        }
        store.addAlert(player.getUniqueId(), new Storage.Alert(material, above, target));
        store.saveAsync();
        msg.send(player, "alert-set",
                "item", MarketGui.pretty(material),
                "condition", above ? "above" : "below",
                "price", Msg.money(target));
    }

    private void alerts(CommandSender sender) {
        Msg msg = plugin.msg();
        if (!(sender instanceof Player player)) {
            msg.send(sender, "player-only");
            return;
        }
        List<Storage.Alert> list = store.alertsOf(player.getUniqueId());
        if (list.isEmpty()) {
            msg.send(player, "alerts-empty");
            return;
        }
        msg.send(player, "alerts-header");
        for (Storage.Alert alert : list) {
            msg.send(player, "alert-set",
                    "item", MarketGui.pretty(alert.material()),
                    "condition", alert.above() ? "above" : "below",
                    "price", Msg.money(alert.target()));
        }
    }

    private void setPrice(CommandSender sender, String[] args) {
        Msg msg = plugin.msg();
        admin(sender, () -> {
            if (args.length < 3) {
                sendHelp(sender);
                return;
            }
            Material material = resolveItem(sender, args[1]);
            if (material == null) {
                return;
            }
            double value;
            try {
                value = Double.parseDouble(args[2]);
            } catch (NumberFormatException e) {
                sendHelp(sender);
                return;
            }
            engine.setPrice(material, value);
            store.markDirty();
            store.saveAsync();
            plugin.getLogger().info("Admin " + sender.getName() + " set " + material.name()
                    + " price to " + engine.price(material));
            plugin.checkAlerts(material);
            msg.send(sender, "setprice-done",
                    "item", MarketGui.pretty(material), "price", Msg.money(engine.price(material)));
        });
    }

    private void reset(CommandSender sender, String[] args) {
        Msg msg = plugin.msg();
        admin(sender, () -> {
            if (args.length < 2) {
                sendHelp(sender);
                return;
            }
            Material material = resolveItem(sender, args[1]);
            if (material == null) {
                return;
            }
            engine.resetPrice(material);
            store.markDirty();
            store.saveAsync();
            plugin.getLogger().info("Admin " + sender.getName() + " reset " + material.name() + " to base price.");
            plugin.checkAlerts(material);
            msg.send(sender, "reset-done",
                    "item", MarketGui.pretty(material),
                    "base", Msg.money(engine.def(material).base));
        });
    }

    /** /market debug [on|off] — toggles the verbose mechanism logging. */
    private void debugToggle(CommandSender sender, String[] args) {
        admin(sender, () -> {
            boolean target;
            if (args.length >= 2 && args[1].equalsIgnoreCase("off")) {
                target = false;
            } else if (args.length >= 2 && args[1].equalsIgnoreCase("on")) {
                target = true;
            } else {
                target = !plugin.debug().enabled();
            }
            plugin.debug().setEnabled(target);
            plugin.msg().send(sender, target ? "debug-on" : "debug-off");
        });
    }

    private void admin(CommandSender sender, Runnable action) {
        if (!sender.hasPermission("livemarket.admin")) {
            plugin.msg().send(sender, "no-permission");
            return;
        }
        action.run();
    }

    private Material resolveItem(CommandSender sender, String name) {
        Material material = Material.matchMaterial(name.toUpperCase(Locale.ROOT));
        if (material == null || engine.def(material) == null) {
            plugin.msg().send(sender, "unknown-item", "item", name);
            return null;
        }
        return material;
    }

    private int parseAmount(CommandSender sender, String text) {
        try {
            int amount = Integer.parseInt(text);
            if (amount < 1 || amount > MarketManager.MAX_TRADE) {
                throw new NumberFormatException();
            }
            return amount;
        } catch (NumberFormatException e) {
            plugin.msg().send(sender, "invalid-amount", "max", String.valueOf(MarketManager.MAX_TRADE));
            return -1;
        }
    }

    private void sendHelp(CommandSender sender) {
        for (String line : plugin.msg().list("help")) {
            sender.sendMessage(plugin.msg().parse(line));
        }
    }

    /** Shared by the command and the GUI so both report trades identically. */
    public static void sendTradeMessage(LiveMarket plugin, Player player, boolean buy,
                                        Material material, int amount,
                                        MarketManager.TradeOutcome outcome) {
        Msg msg = plugin.msg();
        String item = MarketGui.pretty(material);
        switch (outcome.result()) {
            case OK -> {
                if (buy) {
                    msg.send(player, "bought",
                            "amount", String.valueOf(amount), "item", item,
                            "cost", Msg.money(outcome.total()),
                            "price", Msg.money(outcome.newPrice()));
                } else {
                    msg.send(player, "sold",
                            "amount", String.valueOf(amount), "item", item,
                            "gain", Msg.money(outcome.total()),
                            "tax", String.format("%.0f", plugin.engine().taxRate() * 100),
                            "price", Msg.money(outcome.newPrice()));
                }
            }
            case NO_PERMISSION -> msg.send(player, "no-permission");
            case NOT_ENOUGH_MONEY -> msg.send(player, "not-enough-money",
                    "cost", Msg.money(outcome.total()),
                    "balance", Msg.money(plugin.manager().economy().getBalance(player)));
            case NOT_ENOUGH_ITEMS -> msg.send(player, "not-enough-items",
                    "have", String.valueOf(MarketManager.countItems(player.getInventory(), material)),
                    "item", item);
            case INVENTORY_FULL -> msg.send(player, "inventory-full");
            case ECONOMY_ERROR -> msg.send(player, "economy-error");
            case TRADING_PAUSED -> msg.send(player, "trading-paused");
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (args.length == 1) {
            for (String sub : List.of("buy", "sell", "sellall", "price", "top", "stats", "leaderboard", "history",
                    "alert", "alerts", "dashboard", "pause", "resume", "reload", "setprice", "reset",
                    "debug", "help")) {
                if (sub.startsWith(args[0].toLowerCase(Locale.ROOT))) {
                    out.add(sub);
                }
            }
        } else if (args.length == 2 && args[0].equalsIgnoreCase("debug")) {
            for (String option : List.of("on", "off")) {
                if (option.startsWith(args[1].toLowerCase(Locale.ROOT))) {
                    out.add(option);
                }
            }
        } else if (args.length == 2 && List.of("buy", "sell", "price", "alert", "setprice", "reset",
                "history").contains(args[0].toLowerCase(Locale.ROOT))) {
            for (Material material : engine.defs().keySet()) {
                if (material.name().toLowerCase(Locale.ROOT).startsWith(args[1].toLowerCase(Locale.ROOT))) {
                    out.add(material.name());
                }
            }
            // Admins can also complete a player name for the history view.
            if (args[0].equalsIgnoreCase("history") && sender.hasPermission("livemarket.admin")) {
                for (Player online : plugin.getServer().getOnlinePlayers()) {
                    if (online.getName().toLowerCase(Locale.ROOT)
                            .startsWith(args[1].toLowerCase(Locale.ROOT))) {
                        out.add(online.getName());
                    }
                }
            }
        } else if (args.length == 2 && args[0].equalsIgnoreCase("stats")) {
            // /market stats <player> — admins complete any online name,
            // everyone else just their own.
            if (sender.hasPermission("livemarket.admin")) {
                for (Player online : plugin.getServer().getOnlinePlayers()) {
                    if (online.getName().toLowerCase(Locale.ROOT)
                            .startsWith(args[1].toLowerCase(Locale.ROOT))) {
                        out.add(online.getName());
                    }
                }
            } else if (sender instanceof Player player
                    && player.getName().toLowerCase(Locale.ROOT)
                            .startsWith(args[1].toLowerCase(Locale.ROOT))) {
                out.add(player.getName());
            }
        } else if (args.length == 3 && args[0].equalsIgnoreCase("history")
                && sender.hasPermission("livemarket.admin")
                && plugin.getServer().getPlayerExact(args[1]) != null) {
            // /market history <player> <item> — complete the item filter.
            for (Material material : engine.defs().keySet()) {
                if (material.name().toLowerCase(Locale.ROOT).startsWith(args[2].toLowerCase(Locale.ROOT))) {
                    out.add(material.name());
                }
            }
        } else if (args.length == 3 && args[0].equalsIgnoreCase("alert")) {
            for (String option : List.of("above", "below", "remove")) {
                if (option.startsWith(args[2].toLowerCase(Locale.ROOT))) {
                    out.add(option);
                }
            }
        }
        return out;
    }
}
