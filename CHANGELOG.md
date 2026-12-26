# Changelog

## 0.9.0 — 2026-12-26

Web dashboard — the roadmap's last line, done.

- **Read-only dashboard.** The plugin now serves a web page with every
  live price (today's change, trend, volume), the biggest movers and
  the trader leaderboard, refreshing every 15 seconds. It runs on the
  JDK's built-in HTTP server, so the jar stays self-contained — no
  new dependency, nothing extra to install.
- **JSON endpoints.** `/api/market` (all items), `/api/top` (5 biggest
  movers), `/api/leaderboard` (same ranking and numbers as the
  command, plus spent/earned/net) and `/api/item/<name>` (one item
  with its recent price history). Snapshots are built on the main
  thread, so they always agree with the in-game commands.
- **Safe by default.** Only `GET` is answered (everything else gets
  405), no endpoint can trade or change a price, and there are no
  CORS headers. The dashboard binds to `127.0.0.1:8765` until the
  owner deliberately sets `dashboard.bind` (e.g. `0.0.0.0`) and
  forwards the port. `dashboard.enabled: false` turns it off.
- **`/market dashboard`** (`livemarket.admin`) prints the address;
  `/market reload` re-applies `dashboard.*`. A taken port or bad bind
  address logs a clear error and leaves the market running.
- No storage changes: `data.yml` and MySQL markets from 0.8.0 carry
  over untouched, existing configs get the dashboard defaults, and
  the new message keys merge into an existing `messages.yml`.

## 0.8.0 — 2026-12-19

Player stats & trader leaderboard.

- **Per-player stats.** `/market stats <player>` shows one player's
  recorded totals: trades, units bought and sold, spent, earned, net
  (earned − spent), most-traded item, and last trade time. Your own
  stats need no extra permission; another player's follow the history
  rule and need `livemarket.admin` (console included). Names resolve
  against online players and players with recorded trades, exactly
  like the admin history view. `/market stats` without a name keeps
  the 0.7.0 market overview unchanged.
- **Trader leaderboard.** `/market leaderboard [page]` ranks every
  player with recorded trades by trade count (ties: higher earnings
  first), 10 per page, with each trader's earnings. Public, like
  `/market top`.
- **Leaderboard placeholders.** PlaceholderAPI gained
  `%livemarket_leader_<n>_name%`, `%livemarket_leader_<n>_trades%`
  and `%livemarket_leader_<n>_earned%` — `<n>` is the 1-based rank;
  ranks past the end of the board stay unparsed. The command and the
  placeholders share one computation, so the numbers always agree.
- All figures come from the recorded trade history (capped per player
  by `settings.trade-history-entries`), the same basis the trade
  placeholders already used — no storage changes: `data.yml` and
  MySQL markets from 0.7.0 carry over untouched, and the new message
  keys merge into an existing `messages.yml` on first start.

## 0.7.0 — 2026-12-12

Trade stats & admin history.

- **`/market stats`.** A market overview for everyone: total recorded
  trades across all players, units traded today, the busiest item
  today, and the biggest mover today. On a day with no trades yet it
  says so instead of inventing a leader.
- **Admin history view.** `/market history <player> [item] [page]`
  (`livemarket.admin`, console included) reads another player's trade
  history with the same paging and item filter as the own-history
  view. Names resolve against online players and players with
  recorded trades; an unknown name gets a clear error instead of an
  empty history. A real item that isn't traded here still answers
  "not traded on this market", exactly as before.
- **Trade placeholders.** PlaceholderAPI gained
  `%livemarket_trades%`, `%livemarket_trades_<item>%`,
  `%livemarket_spent%` and `%livemarket_earned%` (the viewing
  player's recorded history), plus `%livemarket_trades_total%` and
  `%livemarket_volume_total%` for server-wide scoreboards.
- No storage changes: `data.yml` and MySQL markets from 0.6.0 carry
  over untouched, and the new message keys merge into an existing
  `messages.yml` on first start.
- **Day rollover fix (found by testing).** A server restarted on a new
  day kept reporting yesterday's daily volumes until the first decay
  tick (up to a minute). The market day now rolls over as soon as
  state is loaded, and daily-number reads (`/market stats`, volume
  placeholders) roll it too — midnight never waits for a tick.

## 0.6.0 — 2026-11-28

Player trade history.

- **`/market history [item] [page]`.** Every successful trade is now
  recorded — buys and sells, from the command and from the GUI — and
  players can look back at their own trading: date/time, side, amount,
  item, unit price and total (sell totals are after the fee). The list
  is newest first, 8 entries per page, optionally filtered by item
  (`/market history WHEAT`) and paged (`/market history 2`).
- **Persists in both backends.** History lives in `data.yml` under
  `trade-history` on the YAML backend, and in the new `lm_trades`
  table on MySQL — included in the one-time migration from `data.yml`,
  so switching backends keeps your trades. The last
  `settings.trade-history-entries` trades per player are kept
  (default 100).
- **Message keys merge on upgrade.** Upgrading servers keep their
  existing `messages.yml`, so new message keys are now added to it
  automatically on enable (existing edits are never overwritten) —
  otherwise the history lines would have shown as raw key names.
- **Verified end-to-end** on Paper 1.21.11 + Vault + EssentialsX +
  PlaceholderAPI with a bot player: exact amounts and totals in the
  history list, item filter, pagination (8 per page), history surviving
  a restart on YAML, and migration + restart-restore on MySQL.

## 0.5.0 — 2026-11-21

MySQL/MariaDB storage backend (optional).

- **MySQL storage.** Set `storage.type: mysql` in `config.yml` and point
  `storage.mysql` at a MySQL or MariaDB database; every server that
  points at the same database shares one market state. The driver
  (Connector/J 8.4.0) is shaded into the plugin jar, so there is nothing
  extra to install on the server, and the three tables (`lm_meta`,
  `lm_prices`, `lm_alerts`) are created automatically on first start.
- **One-time migration.** When the tables are empty but a `data.yml`
  already exists, its prices, history and alerts are copied into the
  database once, so switching backends never loses market state.
- **Fallback, not failure.** If the database cannot be reached at
  startup, LiveMarket logs an error and keeps running on `data.yml`
  instead of refusing to start. A failed save logs a warning and
  retries on the next scheduled save.
- **Storage refactor.** Persistence is now a `Storage` interface with
  `YamlStore` (the crash-safe `data.yml` backend, unchanged behaviour)
  and `MySqlStore` backends, sharing one in-memory alert implementation
  (`AbstractStore`). The YAML path is untouched: existing `config.yml`
  and `data.yml` files keep working, and `storage.type` defaults to
  `yaml`.

## 0.4.0 — 2026-11-19

Crash-safe persistence, chart ranges, per-item volatility, and a trading pause.

- **Crash-safe persistence.** `data.yml` is now written atomically (temp
  file, then an atomic move), the previous file is kept as
  `data.yml.bak`, and saves are sequenced so a stale async snapshot can
  never overwrite a newer one. If `data.yml` is unreadable at startup,
  the plugin restores from `data.yml.bak` with a console warning instead
  of silently resetting every price.
- **Chart ranges in the GUI.** The item detail view's clock button cycles
  the price chart through the last 9, 25, or 50 recorded points (capped
  by how much history exists); the sparkline follows the same range.
  Price decay now records a history point whenever it actually moves a
  price, so charts also show the drift between trades.
- **Per-item volatility.** Any item in `config.yml` can override the
  global pricing pressure with its own `pressure-k` and `max-move`
  values — make diamonds sluggish and wheat wild, per item.
- **Admin trading pause.** `/market pause` and `/market resume`
  (admin) freeze all buying and selling while leaving browsing and
  price checks open; `settings.trading-enabled: false` starts the
  server paused.
- Verified end-to-end on Paper 1.21.11 + Vault + EssentialsX +
  PlaceholderAPI with a bot player: global vs per-item pricing math,
  GUI range button, pause blocking buys and `sellall` while price
  queries still answer, prices surviving a restart, and a deliberately
  corrupted `data.yml` restored from `data.yml.bak` (WHEAT 5.0 and
  DIAMOND 120.24 recovered exactly).

## 0.3.0 — 2026-11-14

PlaceholderAPI support.

- New `%livemarket_...%` placeholders, registered only when PlaceholderAPI
  is present (soft dependency — the plugin runs fine without it):
  `price_<item>`, `base_<item>`, `floor_<item>`, `ceiling_<item>`,
  `change_<item>` (signed day change, e.g. `+17.14%`), `trend_<item>`
  (▲/▼/—), `volume_<item>` (units traded today), `top_<n>_item`,
  `top_<n>_price`, `top_<n>_change`, and `count`. Item names are
  case-insensitive (`%livemarket_price_wheat%`); unknown items or ranks
  are left unparsed instead of returning a made-up value.
- Verified end-to-end on Paper 1.21.11 + Vault + EssentialsX + PlaceholderAPI
  2.12.3 with a bot player: every placeholder parsed to the exact live
  value before and after a trade moved the price (WHEAT 2.00 → 2.34).

## 0.2.0 — 2026-11-13

Modernization + a built-in analysis mode.

- All player-facing text moved to MiniMessage (Adventure): gradient titles,
  icons, thousands separators, and click-to-suggest help. No legacy colour
  codes remain; messages.yml is pure MiniMessage now.
- GUI polish: framed shop front with a balance readout, richer item lore
  (live price, trend, day change, daily volume), detail view shows the
  floor/ceiling range and a sparkline, trade buttons show estimated totals,
  and clicks/trades play sounds.
- New debug mode: `settings.debug` in config.yml or `/market debug on|off`
  (admin). Every mechanism — pricing math, trade validation, Vault results,
  decay, alerts, GUI clicks, persistence, commands — writes one structured
  `[LiveMarket-Debug]` line per event to the server log, with every number
  needed to re-derive the result.
- Verified end-to-end on Paper 1.21.11 + Vault + EssentialsX with a bot
  player running the full mechanism matrix against the debug log.


## 0.1.0 — 2026-11-13

First release.

- Dynamic pricing engine: saturating supply/demand formula with per-trade impact cap, per-item floor/ceiling, decay back to base prices, configurable sales fee, and a daily volume guard.
- Trading via commands (`buy`, `sell`, `sellall`, `price`, `top`) and a chest GUI: category-grouped shop front and a per-item detail view with a price-history chart and 1/8/32/64 buy/sell buttons.
- Price alerts per player (`/market alert`), fired once in chat when a target is crossed; they persist across restarts.
- Admin controls: `/market reload`, `/market setprice` (logged), `/market reset`.
- All economy movement goes through Vault; sells remove items before paying; persistence in `data.yml` with asynchronous saves.
- 19 default tradable items (Farming, Wood, Mining, Mob drops), all configurable in `config.yml`; every player-facing string in `messages.yml`.
