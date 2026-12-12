"""Read-only access to the logger v2 week files for the staff audit.

The logger writes one SQLite file per week (`week-YYYY-MM-DD.db`, Monday start, UTC) with its own
dictionaries, plus `journal.db` for rollbacks. `connect()` attaches the newest weeks read-only and
builds name-resolved TEMP views over all of them, so a query reads `block`, `container`, `item`,
`message`, `session`, `activity` and `inventory_snapshot` as one table each, with text actions,
player names and decoded item blobs. `tainted` is 0, or above 0 when the row moved a staff-made stack
(compare `tainted > 0`, which the week files index); `origin_*` say who made it and how, and `origin_ts` when that week first saw the mark. Each statement runs in its own short read transaction, so the
server's checkpoints are never held back.
"""

import re
import sqlite3
import struct
import zlib
from pathlib import Path

# SQLite attaches at most 10 databases by default; the journal takes one.
MAX_WEEKS = 9
WEEK_FILE = re.compile(r"^week-(\d{4}-\d{2}-\d{2})\.db$")

# Stored enum ids (modules/logger model/Actions.kt); they never change.
BLOCK_ACTIONS = {0: "break", 1: "place", 2: "worldedit", 3: "explode", 4: "regen", 5: "click"}
ITEM_ACTIONS = {0: "drop", 1: "pickup", 2: "creative_take", 3: "creative_remove", 4: "death_drop"}
MESSAGE_KINDS = {0: "chat", 1: "command", 2: "console"}
SESSION_ACTIONS = {0: "join", 1: "quit"}
SNAPSHOT_ACTIONS = {0: "death", 1: "logout"}

# Activity kinds that record staff and economy actions.
STAFF_KINDS = ("gamemode", "staffmode", "vanish", "invsee", "bypass", "economy", "rollback", "punish")


def case(column, names):
    return "CASE " + column + "".join(f" WHEN {k} THEN '{v}'" for k, v in names.items()) + f" ELSE {column} END"


def unpack(blob):
    """The logger's packed blobs: one header byte (0 raw, 1 zlib-deflated), then the payload."""
    if blob is None or len(blob) == 0:
        return None
    if blob[0] == 0:
        return bytes(blob[1:])
    return zlib.decompress(bytes(blob[1:]))


# --- NBT (nameless root compound, as the logger's ItemCodec writes it) ---

def _tag(data, pos, kind, depth=0):
    if depth > 64:
        raise ValueError("nbt too deep")
    if kind == 1:
        return struct.unpack_from(">b", data, pos)[0], pos + 1
    if kind == 2:
        return struct.unpack_from(">h", data, pos)[0], pos + 2
    if kind == 3:
        return struct.unpack_from(">i", data, pos)[0], pos + 4
    if kind == 4:
        return struct.unpack_from(">q", data, pos)[0], pos + 8
    if kind == 5:
        return struct.unpack_from(">f", data, pos)[0], pos + 4
    if kind == 6:
        return struct.unpack_from(">d", data, pos)[0], pos + 8
    if kind == 7:
        n = struct.unpack_from(">i", data, pos)[0]
        return f"[B;{n} bytes]", pos + 4 + n
    if kind == 8:
        n = struct.unpack_from(">H", data, pos)[0]
        return data[pos + 2:pos + 2 + n].decode("utf-8", "replace"), pos + 2 + n
    if kind == 9:
        inner, n = data[pos], struct.unpack_from(">i", data, pos + 1)[0]
        pos += 5
        items = []
        for _ in range(n):
            value, pos = _tag(data, pos, inner, depth + 1)
            items.append(value)
        return items, pos
    if kind == 10:
        out = {}
        while True:
            inner = data[pos]
            pos += 1
            if inner == 0:
                return out, pos
            n = struct.unpack_from(">H", data, pos)[0]
            name = data[pos + 2:pos + 2 + n].decode("utf-8", "replace")
            out[name], pos = _tag(data, pos + 2 + n, inner, depth + 1)
    if kind == 11:
        n = struct.unpack_from(">i", data, pos)[0]
        return f"[I;{n} ints]", pos + 4 + 4 * n
    if kind == 12:
        n = struct.unpack_from(">i", data, pos)[0]
        return f"[L;{n} longs]", pos + 4 + 8 * n
    raise ValueError(f"bad nbt tag {kind}")


def nbt(data):
    if not data or data[0] != 10:
        return None
    try:
        return _tag(bytes(data), 1, 10)[0]
    except (ValueError, IndexError, struct.error):
        return None


def snbt(value):
    if isinstance(value, dict):
        return "{" + ",".join(f"{k}:{snbt(v)}" for k, v in value.items()) + "}"
    if isinstance(value, list):
        return "[" + ",".join(snbt(v) for v in value) + "]"
    if isinstance(value, str):
        return '"' + value.replace("\\", "\\\\").replace('"', '\\"') + '"'
    return str(value)


def item_short(item, count=None):
    """'64×stone', '1×echo_shard[krupp-gun]': enough to follow an item without reading its NBT."""
    key = str(item.get("id", "?")).removeprefix("minecraft:")
    if key == "air":
        return "air"
    components = item.get("components") or {}
    name = (components.get("minecraft:custom_data") or {}).get("aechronis:name") or components.get("minecraft:custom_name")
    label = f"{count if count is not None else item.get('count', 1)}×{key}"
    if name is not None:
        label += f"[{name if isinstance(name, str) else snbt(name)}]"
    return label


def blob(data, full=False):
    """A readable rendering of a blob column: an item, an inventory, or other NBT."""
    if data is None:
        return "null"
    tag = nbt(data)
    if tag is None:
        text = bytes(data).hex()
        return text[:240] + f"…({len(data)} bytes)" if len(text) > 240 else text
    if not full and isinstance(tag.get("id"), str):
        return item_short(tag)
    if not full and "layout" in tag and "size" in tag:
        parts = [f"{k}:{item_short(v)}" for k, v in tag.items() if isinstance(v, dict) and isinstance(v.get("id"), str)]
        parts = [p for p in parts if not p.endswith(":air")]
        return ", ".join(parts) or "(empty)"
    return snbt(tag)


def item_key(data):
    """Item id of an item blob (`minecraft:diamond`), for grouping."""
    tag = nbt(data)
    return str(tag.get("id")) if tag else "?"


# --- connection ---

def week_files(logger_dir):
    files = sorted((p for p in Path(logger_dir).iterdir() if WEEK_FILE.match(p.name)), reverse=True)
    return files[:MAX_WEEKS]


def _ro(path):
    uri = "file:" + str(Path(path).resolve()).replace("\\", "/") + "?mode=ro"
    # The server closes weeks it no longer uses (and everything while stopped), which folds the WAL into
    # the main file and removes -wal/-shm. A read-only reader cannot recreate them, so SQLite would refuse
    # the file: read such a file as immutable, which also never creates them.
    # ponytail: a week the server reopens mid-query (a rare old-week rollback) can read torn for that query.
    if not Path(str(path) + "-wal").exists():
        uri += "&immutable=1"
    return uri


def _columns(conn, schema, table):
    return {row[1] for row in conn.execute(f"PRAGMA {schema}.table_info({table})")}


def connect(logger_dir, timeout=None):
    """An in-memory connection with every recent week attached read-only and the union views built."""
    conn = sqlite3.connect(":memory:", uri=True, isolation_level=None, check_same_thread=False)
    conn.create_function("unpack", 1, unpack, deterministic=True)
    weeks = week_files(logger_dir)
    parts = {name: [] for name in ("block", "container", "item", "message", "session", "activity", "inventory_snapshot")}
    for i, path in enumerate(weeks):
        schema = f"w{i}"
        conn.execute(f"ATTACH DATABASE ? AS {schema}", (_ro(path),))
        week = WEEK_FILE.match(path.name).group(1)
        tables = {row[0] for row in conn.execute(f"SELECT name FROM {schema}.sqlite_master WHERE type = 'table'")}
        users = f"{schema}.users"
        # Files from before the tainted column (schema 1) read as clean.
        tainted = "t.tainted" if "tainted" in _columns(conn, schema, "block") else "0"
        origin_join = (f"LEFT JOIN {schema}.origins og ON og.id = t.tainted LEFT JOIN {users} ou ON ou.id = og.user"
                       if "origins" in tables else "")
        origin = ("og.source AS origin_source, ou.name AS origin_user, og.ts AS origin_ts" if origin_join
                  else "NULL AS origin_source, NULL AS origin_user, NULL AS origin_ts")
        common = f"'{week}' AS week, t.id, t.ts, u.name AS user, u.uuid"
        parts["block"].append(
            f"SELECT {common}, t.x, t.y, t.z, o.value AS old_state, n.value AS new_state, unpack(t.old_nbt) AS old_nbt, "
            f"unpack(t.new_nbt) AS new_nbt, {case('t.action', BLOCK_ACTIONS)} AS action, t.rolled_back, "
            f"{tainted} AS tainted, {origin} FROM {schema}.block t JOIN {users} u ON u.id = t.user "
            f"JOIN {schema}.states o ON o.id = t.old_state JOIN {schema}.states n ON n.id = t.new_state {origin_join}")
        parts["container"].append(
            f"SELECT {common}, t.x, t.y, t.z, i.value AS item, t.amount, t.rolled_back, {tainted} AS tainted, {origin} "
            f"FROM {schema}.container t JOIN {users} u ON u.id = t.user JOIN {schema}.items i ON i.id = t.item {origin_join}")
        parts["item"].append(
            f"SELECT {common}, t.x, t.y, t.z, i.value AS item, t.amount, {case('t.action', ITEM_ACTIONS)} AS action, "
            f"{tainted} AS tainted, {origin} FROM {schema}.item t JOIN {users} u ON u.id = t.user "
            f"JOIN {schema}.items i ON i.id = t.item {origin_join}")
        parts["message"].append(
            f"SELECT {common}, t.x, t.y, t.z, {case('t.kind', MESSAGE_KINDS)} AS kind, t.text, t.cancelled "
            f"FROM {schema}.message t JOIN {users} u ON u.id = t.user")
        parts["session"].append(
            f"SELECT {common}, t.x, t.y, t.z, {case('t.action', SESSION_ACTIONS)} AS action, t.ip "
            f"FROM {schema}.session t JOIN {users} u ON u.id = t.user")
        parts["activity"].append(
            f"SELECT {common}, tu.name AS target_user, tu.uuid AS target_uuid, t.x, t.y, t.z, t.kind, t.target, t.detail "
            f"FROM {schema}.activity t JOIN {users} u ON u.id = t.user LEFT JOIN {users} tu ON tu.id = t.target_user")
        parts["inventory_snapshot"].append(
            f"SELECT {common}, {case('t.action', SNAPSHOT_ACTIONS)} AS action, unpack(t.data) AS data "
            f"FROM {schema}.inventory_snapshot t JOIN {users} u ON u.id = t.user")
    for name, selects in parts.items():
        body = " UNION ALL ".join(selects) if selects else "SELECT NULL AS week WHERE 0"
        conn.execute(f"CREATE TEMP VIEW {name} AS {body}")
    journal = Path(logger_dir) / "journal.db"
    if journal.exists():
        conn.execute("ATTACH DATABASE ? AS journal", (_ro(journal),))
    if timeout:
        import time
        deadline = time.monotonic() + timeout
        conn.set_progress_handler(lambda: 1 if time.monotonic() > deadline else 0, 10000)
    # From here on the connection only reads: no ATTACH, PRAGMA, writes or schema changes.
    allowed = {sqlite3.SQLITE_SELECT, sqlite3.SQLITE_READ, sqlite3.SQLITE_FUNCTION, getattr(sqlite3, "SQLITE_RECURSIVE", 33)}
    conn.set_authorizer(lambda action, *_: sqlite3.SQLITE_OK if action in allowed else sqlite3.SQLITE_DENY)
    return conn, [p.name for p in weeks]
