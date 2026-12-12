## Logger v2 (read this; it replaces what is said above about the logger database)

The logger now writes weekly SQLite files. The old tables `inventory_change`, `storage_change`,
`feature_log` and `block_log` no longer exist. `lq logger <file.sql>` reads every recent week as one set
of tables, with player names and readable items:

| table | columns |
|---|---|
| `block` | week, id, ts, user, uuid, x, y, z, old_state, new_state, old_nbt, new_nbt, action (break/place/worldedit/explode/regen/click), rolled_back, tainted, origin_source, origin_user, origin_ts |
| `container` | week, id, ts, user, uuid, x, y, z, item, amount (positive = deposit), rolled_back, tainted, origin_* |
| `item` | week, id, ts, user, uuid, x, y, z, item, amount, action (drop/pickup/creative_take/creative_remove/death_drop), tainted, origin_* |
| `message` | week, id, ts, user, uuid, x, y, z, kind (chat/command/console), text, cancelled |
| `session` | week, id, ts, user, uuid, x, y, z, action (join/quit), ip |
| `activity` | week, id, ts, user, uuid, target_user, target_uuid, x, y, z, kind, target, detail |
| `inventory_snapshot` | week, id, ts, user, uuid, action (death/logout), data |
| `journal.rollback_operation` | rollbacks, restores, undo and redo, with their query |

`ts` is epoch milliseconds; `{2026-11-29 18:00}` in the SQL expands to that (UTC). Always filter on `ts`
so each week reads its time index. `tainted > 0` marks a row that moved a staff-made stack (creative
menu, `/give`, a snapshot restore, or crafted from one); `origin_user`/`origin_source` say
who made it and how; `origin_ts` is when that week's file first saw a stack with that mark, not when it
was made (the mark holds no time, so the creation is the matching `creative_take` or `/give` row). Write `tainted > 0`, not `tainted = 1`.

Activity kinds the server records for staff: `gamemode` (detail `old -> new`), `staffmode` and `vanish`
(on/off), `invsee` (opened, took or put items, target = whose inventory), `bypass` (a protection bypass
that overrode a denial, target = town, detail = action; at most one a minute per staff, town and action),
`economy` (detail `+N gems|coins reason`; actor `#system` when nobody ran it; mining rewards are not
logged), `rollback` (target = kind, detail = query and counts), `punish` (issue, remove, edit strikes).
Kills by a vanished or staff-mode player carry `vanished` / `staffmode` in the detail.

New evidence files: `tainted.md` (every move of a staff-made stack, bold where it reached a non-staff
player: the strongest sign of staff handing out items) and `staff-actions.tsv` (the activity rows above).
`creative.md` now lists what each player took from the creative menu, and the `S`/`C` flags in the
command files come from the server's records instead of being inferred.
