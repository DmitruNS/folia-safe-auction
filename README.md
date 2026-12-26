# folia-safe-auction

A small economy plugin for Folia 26.3 that treats money and items as the dangerous things they are:
player balances, `/pay`, and an auction house backed by MariaDB, written so that a crashed server, a double
click, or two buyers at the same instant cannot create or destroy money or items.

It is a reference implementation, kept deliberately small: no GUI, listings are printed to chat with
clickable lines (Adventure). The money and item logic lives in a Bukkit-free `core` module that is tested
against a real MariaDB, and a thin Folia adapter in `plugin`.

## What it does

- Balances in whole cents (`long`), enforced `CHECK (balance >= 0)` in the database. No floating point anywhere.
- `/balance`, `/pay <player> <amount>`.
- Auction house: `/ah sell <price>`, `/ah list [page]`, `/ah buy <id>`, `/ah cancel <id>`, `/ah claim`.
  Listings expire after a configurable time and the item goes back to the seller.
- Every money movement writes rows to a `ledger` journal in the same transaction as the balance change (the code only ever inserts into it; the database does not forbid deletes, and `/ahadmin selftest` deletes its own rows).
- Items are stored as serialized `byte[]` blobs and delivered through a queue (`deliveries`) that survives crashes.
- Optional commission in basis points, `0` by default.
- Texts live in UTF-8 `messages.yml` files (English, Russian and Serbian Latin are bundled).
- Admin: `/ahadmin give <player> <amount>`, `/ahadmin selftest <buyers>` (see below).

## Requirements

- Folia 26.3 (built against `dev.folia:folia-api:26.3.build.31-stable`)
- Java 25
- MariaDB 10.6+ or 11.x (tested on 11.8)

## Build and test

```
./gradlew build
```

One command compiles both modules, runs every test, and produces `plugin/build/libs/folia-safe-auction-0.1.0.jar`
(HikariCP, the MariaDB driver and SnakeYAML are shaded and relocated). The tests need Docker: they start
`mariadb:11.8` through Testcontainers and give every test its own empty database. No mocks of the database.

Tests only (core module): `./gradlew :core:test`.

## Install

1. Create a database and user: `CREATE DATABASE auction CHARACTER SET utf8mb4;`
2. Drop the jar into `plugins/`, start the server once, edit `plugins/FoliaSafeAuction/config.yml`.
3. The schema is created and versioned automatically at startup (`schema_version`, currently 2). A MariaDB named
   lock makes several servers starting at once safe.
4. On a Velocity network, set `delivery.enabled: true` only on the server whose player data holds the items
   players collect (the survival server) and `false` on the others, for example a lobby. Purchases, balances and
   listings work on every server of the shared database; items are handed out, and crash recovery runs, only
   where deliveries are on. The plugin logs `Deliveries: ON` or `Deliveries: OFF` at startup.

### One server hands out items

Recovery after a crash finds the item by a tag in the local player data, so it is designed for one set of player
data: one Folia server behind Velocity, as in a single-world SMP. A network of several backend servers with
separate player data that all hand out items is not supported by this version; that would need each delivery to
be leased to one server. With `delivery.enabled: false` on every other
server, a wrong server never places, records or takes back an item, so a configuration mistake there cannot make
a copy.

`config.yml` holds the connection, `auction.duration-minutes`, `auction.commission-basis-points` and
`messages-file` (`messages.yml`, `lang/messages_ru.yml` or `lang/messages_sr.yml`; copy and edit freely, missing
keys fall back to the English defaults).

## Two players buy the same listing and the server crashes

This is the case the design is built around. A purchase is **one database transaction** (READ COMMITTED):

1. `UPDATE listings SET status='SOLD', buyer=?, closed_at=NOW(3) WHERE id=? AND status='ACTIVE' AND expires_at>NOW(3) AND seller<>?`
   If it changes 0 rows, the purchase is rolled back and the player is told the listing is gone. InnoDB
   locks the row, so the second buyer waits for the first to commit and then sees `status <> 'ACTIVE'`.
2. Both accounts are locked with `SELECT ... FOR UPDATE` in ascending UUID order, so A buying from B while B
   buys from A queue up instead of deadlocking. The buyer is debited with
   `UPDATE accounts SET balance = balance - ? WHERE player = ? AND balance >= ?`; 0 rows means insufficient
   funds, the whole transaction rolls back and the listing stays `ACTIVE`. The seller is credited with
   `INSERT ... ON DUPLICATE KEY UPDATE`.
3. Ledger rows are written.
4. A `deliveries` row with the item is inserted (`UNIQUE (listing_id, reason)` makes a second one impossible).
5. `COMMIT`. The item is never placed into an inventory inside this transaction.

If the transaction hits a deadlock or a lock-wait timeout (SQLSTATE 40001, error 1213 or 1205) it is re-run
on a fresh transaction up to 6 times with jittered back-off.

| The server dies... | What the database says | What happens next |
| --- | --- | --- |
| before `COMMIT` | InnoDB rolls everything back: listing `ACTIVE`, nobody charged, no delivery | Listing is still for sale. Tested by cutting the connection right before `COMMIT`. |
| after `COMMIT`, before the item reached the buyer | Money moved, `deliveries` row has `delivered_at IS NULL` | Item is given when the buyer joins or runs `/ah claim`, exactly once, also when the database hiccups while it is being recorded (see below). There is no sweep at server start: players who were online during a reload are settled on their next join or `/ah claim`. |

The second buyer in either case simply gets "this listing is gone" or, after a rollback, can still buy.

## Giving an item without losing or duplicating it

Delivery is idempotent by delivery id. For each queued item the plugin, on the player's entity scheduler:

1. puts the item into the inventory tagged with a persistent-data marker holding the delivery id,
2. calls `player.saveData()` so the player file on disk has the item and the tag,
3. sets `delivered_at` (`UPDATE ... WHERE id=? AND delivered_at IS NULL`),
4. removes the tag.

On join the plugin compares the queue with the inventory: a pending delivery whose tag is already on an item
means step 1 and 2 happened before the crash, so it only records `delivered_at` and never gives a second copy.
No tag means the item never reached the saved file, so it is given. A full inventory leaves the item queued
and tells the player to free a slot and run `/ah claim`.

Listing an item uses the same trick in reverse (the listing id is generated before anything is written):
tag the held item and save, `INSERT` the listing (the blob in the database has no tag), remove the tagged item and
save. On join, a tagged item whose listing exists is removed (it is already in the lot); a tagged item with no
listing just loses its tag. Cancelling and expiring are conditional `UPDATE ... WHERE status='ACTIVE'` plus a
`RETURN` delivery in one transaction, so cancel-versus-buy and expire-versus-buy have exactly one winner.

## Folia threading

- No `Bukkit.getScheduler()`. Database work runs on the `AsyncScheduler`, never on a region thread.
- Everything that touches a player or an inventory (including `saveData()` and sending messages) runs on that
  player's `EntityScheduler`; the async worker waits for it and never blocks a region.
- The expiry sweep is a repeating `AsyncScheduler` task; sweeps from several servers are safe because each
  close is a conditional update.
- While an auction operation is in flight for a player, dropping, swapping and moving items is cancelled for
  that player (a few milliseconds), so the tagged stack cannot wander off.

## Admin self-test

`/ahadmin selftest <buyers>` (permission `foliasafeauction.admin`, console works) creates one listing and
`<buyers>` virtual accounts, fires all purchases in parallel through the async scheduler and the real
services, then reads the tables back and prints one line: purchases won, rows in `listings`, `deliveries`
and `ledger`, buyers charged, and the sum of balances before and after. It deletes everything it created.

## Verified on a live server

The shaded jar was started on a real Folia 26.3 build 31 server next to a `mariadb:11.8` container
(headless, no ports published). The plugin enabled, migrated the schema to version 2, logged `Deliveries: ON`, and
`/ahadmin selftest 32` printed (this exercises the purchase transaction only, see Known limits):

```
selftest buyers=32 bought=1 already_sold=31 other=0 listings_sold=1 purchase_deliveries=1 purchase_ledger_rows=1 buyers_debited=1 seller_credit=1000 sum_before=32000 sum_after=32000 elapsed_ms=43 result=OK
```

The trimmed server log is in [docs/headless-run.log](docs/headless-run.log). A second run of the same jar with
`delivery.enabled: false` logged `Deliveries: OFF` and the same selftest result; its lines are at the end of
that file.

## Tests

`./gradlew build` runs 89 tests (JUnit 6, Testcontainers MariaDB 11.8, real transactions). Money tests also
check three invariants after the fact: no negative balance, balances plus fees equal everything deposited, and
replaying the ledger reproduces every balance.

- 2, 8 and 32 simultaneous buyers of one listing: one `SOLD`, one `PURCHASE` delivery, one charge, one credit
- not enough money; own listing; expired listing; commission taken once
- connection killed before `COMMIT`: nothing changed, same purchase succeeds afterwards
- committed but undelivered: delivered once, a second pass delivers nothing
- crash windows of delivery: before the player file is saved, after save but before `delivered_at`, after
  `delivered_at` but before the tag is removed; full inventory; offline player; eight simultaneous claims
- storms of opposite purchases (A from B while B from A, and six players at random): no errors, money conserved
- buy against cancel and buy against expiry, 30 rounds each: exactly one outcome, item with exactly one side
- listing crash windows: after tagging, after the insert, failed insert at `COMMIT`, item moved away
- `/pay`: parallel transfers, zero, negative, self, overdraft; the database `CHECK` itself rejects a negative balance
- `messages.yml` loading with Cyrillic and Serbian Latin (č ć š ž đ), shipped languages have identical keys and placeholders
- schema migration is versioned (V1, V2), idempotent and safe when four servers start together
- requeue journal replay: a timer replay holding a stale list, a journal entry that cannot be removed (disk full,
  the player spamming `/ah claim`), a timer replay while the item is still being taken back, and a tag left by a
  crash right after the journal write, an item that could neither be taken back nor have its entry removed, and
  a replay on one server after another server of the same database handed the item out: one copy of the item in
  every case, and each of the three failures of the second case is logged as SEVERE; an entry appended after a
  torn last line is still read, a line of another format is skipped with one warning per state of the file (not on
  every timer tick), and an unreadable journal is reported without stopping the plugin or the expiry of listings
- `delivery.enabled: false`: the queue is only counted, nothing is placed or replayed, and the item arrives once on
  the server that hands out items

## When storage or the server thread fails while the process is alive

Crashes are only half of it; a database that stops answering, or a region that lags, while the server keeps
running is handled too.

- **Recording a delivery fails** (connection lost, lock wait): the statement is retried; if it still fails, the
  plugin (1) writes the delivery id and the attempt token of the failed write to a local journal file
  `requeue.journal` in the plugin folder and fsyncs it, (2) takes the just-placed item back out of the inventory
  and saves the player file, (3) resets `delivered_at` to `NULL`, but only while the row still holds that attempt
  token (so also when the failed write had in fact been committed, and never when a later write recorded the
  item), (4) removes the journal entry.
  The journal exists because the database is exactly what is not answering. It is replayed when the plugin
  enables, before any player can join, before every player pass and on the timer. A crash after (1) leaves the
  tagged item in the saved player file and the join check only records it; a crash after (2) is replayed to (3),
  so the item is given again once. Replays run one at a time and look at the journal again right before each
  reset; an entry whose pass is still taking the item back is left to that pass. While a delivery's entry is in
  the journal it is not given, not recorded and its tag is kept. Together with the token this means a replay never
  resets a delivery the player already holds on this server, nor one that another server of the same database
  recorded later. If the item could not be taken back, the row is left as the database has it; if the journal
  entry cannot be removed either, the replay only retries removing it. The player is told to use `/ah claim` only when an item was really taken back;
  otherwise they are told the database is down and their items stay queued.
- **Taking the item after the listing insert fails** (player quit, died, scheduler timeout): the lot is cancelled
  at once with the same conditional update, so nothing is for sale while the seller still holds the item. If the
  database is unreachable for that too, the player stays frozen, is told so repeatedly, and the plugin keeps
  retrying with a growing pause for as long as it takes. If the player leaves and comes back while the database
  is still down, the join pass cannot decide either: it keeps the player frozen again and restarts the same
  settling for every tagged item it could not look up, instead of letting the item go free next to an active lot.
- **A cancelled lot with no return delivery marks an abandoned listing**: on the next join the tagged item only
  loses its tag and stays with the player. The tagged item is removed only when the lot really holds a copy.
- **An entity-scheduler task that times out (15 s) is cancelled, not abandoned**: the waiting thread and the task
  race on one atomic flag, so a timeout means the task did not run and never will. A late task cannot remove or
  place an item after the plugin already decided the outcome.

## Known limits

- A player can only pay or be paid while online (`/pay` resolves online players by exact name).
- Recovery looks for tags in the inventory and ender chest. If a player manages to move a tagged stack out of
  both during the short in-flight window, it is not tracked; the freeze on dropping, swapping and moving items
  exists to prevent that, and it stays on while a listing is unresolved.
- The requeue journal is a plain file next to the plugin. If that disk write itself fails, the reset falls back to
  memory only and a restart before the database answers would lose that one item; the failure is logged as
  SEVERE. A deleted journal file has the same effect. If an entry cannot be removed (disk full, read-only), the
  delivery is held back, not given, and every pass logs SEVERE until the file can be rewritten.
- Three failures in a row (the delivery record fails, the item cannot be taken back because the player moved it
  out of reach, and the journal entry cannot be removed) are held correctly while the process runs. If the server
  then restarts before the disk is writable again, that one entry is replayed and the item can be given a second
  time. Each of the three failures is logged as SEVERE.
- A journal file that cannot be read at all (permissions, I/O error) stops deliveries: each pass fails with a
  generic storage message on `/ah claim`, and the server log holds the exception with the path of the file.
  Nothing is lost or duplicated; an operator fixes the file permissions or the disk, and deliveries resume.
- Players who are online when the plugin enables (`/reload`, plugin managers) are reconciled only on their next
  join or `/ah claim`, not at enable time.
- A purchase whose `COMMIT` succeeded but whose acknowledgement was lost shows the player a storage error; the
  money moved and the item arrives on next join or `/ah claim`.
- The expiry timer resolution is 10 seconds. `expires_at` is a `TIMESTAMP`, so dates beyond 2038 are not supported.
- Not run on a live server: `saveData()`, the persistent-data markers, and the entity-scheduler hand-off. They are
  covered only by an in-memory fake inventory. On a live server only startup, schema migration and
  `/ahadmin selftest` (which runs the purchase transaction with virtual accounts and never touches an inventory)
  were exercised. The in-game commands have no automated tests.

## License

MIT, see [LICENSE](LICENSE). Copyright (c) 2026 Dmitrij Vorošilov.
