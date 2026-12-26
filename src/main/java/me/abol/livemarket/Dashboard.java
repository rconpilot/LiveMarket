package me.abol.livemarket;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.bukkit.Material;

/**
 * Read-only web dashboard, served by the JDK's built-in HTTP server so
 * the plugin jar stays self-contained (no extra dependency to shade).
 *
 * <p>Security posture, by design:
 * <ul>
 *   <li>GET only — every other method is refused with 405, and no
 *       endpoint trades, sets prices or changes any state;</li>
 *   <li>binds to {@code 127.0.0.1} by default, so a fresh install is
 *       never reachable from the internet until the server owner
 *       deliberately changes {@code dashboard.bind} (and forwards the
 *       port);</li>
 *   <li>no CORS headers, so other websites cannot read the JSON from a
 *       visitor's browser;</li>
 *   <li>responses are {@code no-store} with {@code nosniff}, and the
 *       page renders every server-supplied string as text, never HTML.</li>
 * </ul>
 *
 * <p>JSON snapshots are built on the server's main thread (via the
 * scheduler), so the numbers always agree with the in-game commands
 * and no HTTP thread ever touches live market state directly.
 */
public final class Dashboard {

    private final LiveMarket plugin;
    private final PriceEngine engine;
    private final Storage store;
    private final Debug debug;

    private HttpServer server;
    private String bind;
    private int port;

    public Dashboard(LiveMarket plugin, PriceEngine engine, Storage store, Debug debug) {
        this.plugin = plugin;
        this.engine = engine;
        this.store = store;
        this.debug = debug;
    }

    /**
     * (Re)read {@code dashboard.*} from the config and start serving.
     * A bad bind address or a taken port logs an error and leaves the
     * dashboard off — the market itself keeps running either way.
     */
    public void start() {
        stop();
        var config = plugin.getConfig();
        if (!config.getBoolean("dashboard.enabled", true)) {
            plugin.getLogger().info("Web dashboard disabled (dashboard.enabled: false).");
            return;
        }
        bind = config.getString("dashboard.bind", "127.0.0.1");
        port = config.getInt("dashboard.port", 8765);
        if (bind == null || bind.isBlank()) {
            bind = "127.0.0.1";
        }
        if (port < 1 || port > 65535) {
            plugin.getLogger().severe("dashboard.port " + port
                    + " is not a valid port (1-65535) — dashboard not started.");
            return;
        }
        try {
            InetAddress address = InetAddress.getByName(bind.trim());
            server = HttpServer.create(new InetSocketAddress(address, port), 0);
        } catch (IOException e) {
            plugin.getLogger().severe("Web dashboard could not bind " + bind + ":" + port
                    + " (" + e.getMessage() + ") — dashboard not started. "
                    + "Check dashboard.bind / dashboard.port in config.yml.");
            server = null;
            return;
        }
        server.createContext("/", this::handle);
        server.setExecutor(Executors.newFixedThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "LiveMarket-Dashboard");
            thread.setDaemon(true);
            return thread;
        }));
        server.start();
        plugin.getLogger().info("Web dashboard listening on " + url()
                + (isLoopback()
                        ? " (this machine only — set dashboard.bind to expose it)"
                        : " (read-only)"));
    }

    public void stop() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    public boolean isRunning() {
        return server != null;
    }

    /** Address an admin can open, for {@code /market dashboard}. */
    public String url() {
        String host = bind == null ? "127.0.0.1" : bind.trim();
        if (host.equals("0.0.0.0") || host.equals("::")) {
            host = "localhost";
        } else if (host.contains(":") && !host.startsWith("[")) {
            host = "[" + host + "]";
        }
        return "http://" + host + ":" + port + "/";
    }

    private boolean isLoopback() {
        try {
            return InetAddress.getByName(bind.trim()).isLoopbackAddress();
        } catch (IOException e) {
            return false;
        }
    }

    // ---- HTTP handling ----

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        int status;
        try {
            if (!"GET".equals(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", "GET");
                status = respond(exchange, 405, "application/json; charset=utf-8",
                        "{\"error\":\"read-only: GET only\"}");
            } else if (path.equals("/") || path.equals("/index.html")) {
                status = respond(exchange, 200, "text/html; charset=utf-8", PAGE);
            } else if (path.equals("/api/market")) {
                status = respond(exchange, 200, "application/json; charset=utf-8",
                        onMainThread(this::marketJson));
            } else if (path.equals("/api/top")) {
                status = respond(exchange, 200, "application/json; charset=utf-8",
                        onMainThread(this::topJson));
            } else if (path.equals("/api/leaderboard")) {
                status = respond(exchange, 200, "application/json; charset=utf-8",
                        onMainThread(this::leaderboardJson));
            } else if (path.startsWith("/api/item/")) {
                String name = path.substring("/api/item/".length());
                String json = onMainThread(() -> itemJson(name));
                status = json == null
                        ? respond(exchange, 404, "application/json; charset=utf-8",
                                "{\"error\":\"unknown item\"}")
                        : respond(exchange, 200, "application/json; charset=utf-8", json);
            } else {
                status = respond(exchange, 404, "application/json; charset=utf-8",
                        "{\"error\":\"not found\"}");
            }
        } catch (Exception e) {
            status = respond(exchange, 503, "application/json; charset=utf-8",
                    "{\"error\":\"market unavailable\"}");
        }
        debug.log("DASHBOARD", exchange.getRequestMethod() + " " + path + " -> " + status);
    }

    private int respond(HttpExchange exchange, int status, String contentType, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        var headers = exchange.getResponseHeaders();
        headers.set("Content-Type", contentType);
        headers.set("Cache-Control", "no-store");
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("Referrer-Policy", "no-referrer");
        if (contentType.startsWith("text/html")) {
            headers.set("Content-Security-Policy",
                    "default-src 'none'; script-src 'unsafe-inline'; "
                            + "style-src 'unsafe-inline'; connect-src 'self'; "
                            + "base-uri 'none'; form-action 'none'");
        }
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
        return status;
    }

    /** Build a snapshot where the market state lives: the main thread. */
    private <T> T onMainThread(Callable<T> snapshot) throws Exception {
        return plugin.getServer().getScheduler()
                .callSyncMethod(plugin, snapshot)
                .get(5, TimeUnit.SECONDS);
    }

    // ---- JSON snapshots (main thread) ----

    private String marketJson() {
        engine.rollDay(); // daily numbers must never wait for a decay tick
        StringBuilder out = new StringBuilder();
        out.append("{\"generatedAt\":").append(quoted(Instant.now().toString()));
        out.append(",\"day\":").append(quoted(engine.currentDay()));
        out.append(",\"items\":[");
        boolean first = true;
        for (PriceEngine.ItemDef def : engine.defs().values()) {
            if (!first) {
                out.append(',');
            }
            first = false;
            out.append(itemObject(def));
        }
        return out.append("]}").toString();
    }

    private String topJson() {
        StringBuilder out = new StringBuilder("{\"movers\":[");
        boolean first = true;
        for (Material material : engine.topMovers(5)) {
            if (!first) {
                out.append(',');
            }
            first = false;
            out.append(itemObject(engine.def(material)));
        }
        return out.append("]}").toString();
    }

    private String leaderboardJson() {
        StringBuilder out = new StringBuilder("{\"traders\":[");
        List<TradeStats.PlayerStats> board = TradeStats.leaderboard(store);
        for (int i = 0; i < board.size(); i++) {
            TradeStats.PlayerStats stats = board.get(i);
            if (i > 0) {
                out.append(',');
            }
            out.append("{\"rank\":").append(i + 1);
            out.append(",\"name\":").append(quoted(playerName(stats)));
            out.append(",\"trades\":").append(stats.trades());
            out.append(",\"bought\":").append(stats.boughtUnits());
            out.append(",\"sold\":").append(stats.soldUnits());
            out.append(",\"spent\":").append(num(stats.spent()));
            out.append(",\"earned\":").append(num(stats.earned()));
            out.append(",\"net\":").append(num(stats.net()));
            out.append(",\"mostTraded\":").append(stats.mostTraded() == null
                    ? "null" : quoted(stats.mostTraded().name()));
            out.append('}');
        }
        return out.append("]}").toString();
    }

    /** One item with its price history, or null when it is not traded here. */
    private String itemJson(String name) {
        Material material = Material.matchMaterial(name.toUpperCase(Locale.ROOT));
        if (material == null || engine.def(material) == null) {
            return null;
        }
        engine.rollDay();
        PriceEngine.ItemState state = engine.state(material);
        StringBuilder out = new StringBuilder(itemObject(engine.def(material)));
        out.setLength(out.length() - 1); // reopen the object to add history
        out.append(",\"history\":[");
        boolean first = true;
        if (state != null) {
            for (double point : state.history) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                out.append(num(point));
            }
        }
        return out.append("]}").toString();
    }

    private String itemObject(PriceEngine.ItemDef def) {
        Material material = def.material;
        PriceEngine.ItemState state = engine.state(material);
        StringBuilder out = new StringBuilder("{");
        out.append("\"item\":").append(quoted(material.name()));
        out.append(",\"name\":").append(quoted(MarketGui.pretty(material)));
        out.append(",\"category\":").append(quoted(def.category));
        out.append(",\"price\":").append(num(engine.price(material)));
        out.append(",\"base\":").append(num(def.base));
        out.append(",\"floor\":").append(num(def.floor));
        out.append(",\"ceiling\":").append(num(def.ceiling));
        out.append(",\"dayChange\":").append(num(engine.dayChange(material)));
        out.append(",\"trend\":").append(quoted(trend(material)));
        out.append(",\"volumeToday\":").append(state == null ? 0 : state.dailyVolume);
        return out.append('}').toString();
    }

    /** Same thresholds as the in-game trend arrow, as a plain word. */
    private String trend(Material material) {
        PriceEngine.ItemState state = engine.state(material);
        if (state == null || state.history.size() < 2) {
            return "flat";
        }
        double first = state.history.peekFirst();
        double change = (state.price - first) / first;
        if (change > 0.02) {
            return "up";
        }
        return change < -0.02 ? "down" : "flat";
    }

    private String playerName(TradeStats.PlayerStats stats) {
        var player = plugin.getServer().getOfflinePlayer(stats.player());
        return player.getName() != null
                ? player.getName()
                : stats.player().toString().substring(0, 8);
    }

    private static String num(double value) {
        if (!Double.isFinite(value)) {
            return "0";
        }
        return String.format(Locale.ROOT, "%.4f", value);
    }

    private static String quoted(String value) {
        StringBuilder out = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }

    // ---- the page: one self-contained file, no external assets ----

    private static final String PAGE = """
            <!DOCTYPE html>
            <html lang="en">
            <head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <title>LiveMarket — live prices</title>
            <style>
              :root { color-scheme: dark; }
              * { box-sizing: border-box; }
              body { margin: 0; background: #101613; color: #e8f0ea;
                     font: 16px/1.5 system-ui, -apple-system, "Segoe UI", sans-serif; }
              header { padding: 28px 20px 8px; max-width: 1080px; margin: 0 auto; }
              h1 { margin: 0; font-size: 30px;
                   background: linear-gradient(90deg, #57e389, #2ea86a);
                   -webkit-background-clip: text; background-clip: text; color: transparent; }
              .sub { color: #9db3a4; margin-top: 4px; }
              main { max-width: 1080px; margin: 0 auto; padding: 12px 20px 40px;
                     display: grid; gap: 20px; }
              .cards { display: grid; gap: 20px;
                       grid-template-columns: repeat(auto-fit, minmax(300px, 1fr)); }
              section { background: #171f1a; border: 1px solid #26332a;
                        border-radius: 12px; padding: 16px 18px; overflow-x: auto; }
              h2 { margin: 0 0 12px; font-size: 18px; }
              table { width: 100%; border-collapse: collapse; white-space: nowrap; }
              th, td { text-align: right; padding: 6px 8px; }
              th:first-child, td:first-child { text-align: left; }
              th { color: #9db3a4; font-weight: 600; font-size: 13px;
                   text-transform: uppercase; letter-spacing: .04em; }
              tbody tr { border-top: 1px solid #223028; }
              .cat { color: #9db3a4; font-size: 13px; }
              .up { color: #57e389; } .down { color: #ff7a6b; } .flat { color: #9db3a4; }
              .empty { color: #9db3a4; }
              footer { max-width: 1080px; margin: 0 auto; padding: 0 20px 32px;
                       color: #9db3a4; font-size: 14px; }
            </style>
            </head>
            <body>
            <header>
              <h1>LiveMarket</h1>
              <div class="sub">Prices move with supply and demand.
                <span id="updated"></span></div>
            </header>
            <main>
              <div class="cards">
                <section><h2>Biggest movers today</h2><div id="top"></div></section>
                <section><h2>Top traders</h2><div id="board"></div></section>
              </div>
              <section><h2>All prices</h2><div id="market"></div></section>
            </main>
            <footer>Read-only dashboard — trading happens in game with /market.
              Refreshes every 15 seconds.</footer>
            <script>
              const money = (v) => Number(v).toLocaleString(undefined,
                { minimumFractionDigits: 2, maximumFractionDigits: 2 });
              const pct = (v) => { const r = Math.round(Number(v) * 10) / 10; return (r > 0 ? "+" : "") + r.toFixed(1) + "%"; };
              const arrow = (t) => t === "up" ? "\\u25B2" : t === "down" ? "\\u25BC" : "\\u2014";
              function el(tag, text, cls) {
                const node = document.createElement(tag);
                if (text !== undefined) node.textContent = text;
                if (cls) node.className = cls;
                return node;
              }
              function table(headers, rows) {
                const t = el("table"), head = el("tr");
                headers.forEach((h) => head.appendChild(el("th", h)));
                const thead = el("thead"); thead.appendChild(head); t.appendChild(thead);
                const body = el("tbody");
                rows.forEach((cells) => {
                  const tr = el("tr");
                  cells.forEach((c) => tr.appendChild(
                    el("td", c.text, c.cls)));
                  body.appendChild(tr);
                });
                t.appendChild(body);
                return t;
              }
              function itemRow(i) {
                const cells = [{ text: i.name },
                  { text: money(i.price) },
                  { text: arrow(i.trend) + " " + pct(i.dayChange),
                    cls: i.dayChange > 0 ? "up" : i.dayChange < 0 ? "down" : "flat" },
                  { text: String(i.volumeToday) }];
                return cells;
              }
              async function refresh() {
                try {
                  const [market, top, board] = await Promise.all([
                    fetch("/api/market").then((r) => r.json()),
                    fetch("/api/top").then((r) => r.json()),
                    fetch("/api/leaderboard").then((r) => r.json())]);
                  const marketBox = document.getElementById("market");
                  marketBox.replaceChildren(table(
                    ["Item", "Price", "Today", "Volume"],
                    market.items.map((i) => itemRow(i))));
                  // Append categories as muted text next to item names.
                  [...marketBox.querySelectorAll("tbody tr")].forEach((tr, idx) => {
                    tr.firstChild.appendChild(
                      el("span", "  " + market.items[idx].category, "cat"));
                  });
                  const topBox = document.getElementById("top");
                  topBox.replaceChildren(top.movers.length
                    ? table(["Item", "Price", "Today", "Volume"],
                        top.movers.map((i) => itemRow(i)))
                    : el("p", "No trades yet today — be the first to move the market.", "empty"));
                  const boardBox = document.getElementById("board");
                  boardBox.replaceChildren(board.traders.length
                    ? table(["Trader", "Trades", "Earned"],
                        board.traders.slice(0, 10).map((t) => [
                          { text: "#" + t.rank + " " + t.name },
                          { text: String(t.trades) },
                          { text: money(t.earned) }]))
                    : el("p", "No trades yet — the first trader takes the crown.", "empty"));
                  document.getElementById("updated").textContent =
                    "Updated " + new Date().toLocaleTimeString() + ".";
                } catch (e) {
                  document.getElementById("updated").textContent =
                    "Could not reach the market — retrying.";
                }
              }
              refresh();
              setInterval(refresh, 15000);
            </script>
            </body>
            </html>
            """;
}
