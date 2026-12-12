"""Read-only SQL over the logger v2 week files, with LQ.java's output format.

    lq_logger.py <logger dir> <file.sql> [--timeout S] [--max-rows N] [--snbt] [--raw-ts]

Statements in the file are separated by ";;". {2026-11-29 18:00} expands to epoch milliseconds (UTC).
Tables: block, container, item, message, session, activity, inventory_snapshot (every recent week,
names resolved; see loggerdb.py) and journal.rollback_operation / rollback_change / rollback_ref.
"""

import re
import sqlite3
import sys
import time
from datetime import datetime, timezone
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import loggerdb  # noqa: E402

ALLOWED_START = re.compile(r"^\s*(SELECT|WITH|EXPLAIN)\b", re.I)
TIME_MACRO = re.compile(r"\{(\d{4}-\d{2}-\d{2})[ T](\d{2}:\d{2})(?::(\d{2}))?Z?\}")
TIME_COLUMNS = {"TS", "TIME", "CREATED_AT", "T0", "T1", "ORIGIN_TS"}


def skeleton(q):
    """The statement with string literals, quoted identifiers and comments blanked out."""
    out, i, n = [], 0, len(q)
    while i < n:
        c = q[i]
        if c in "'\"":
            j = i + 1
            while j < n:
                if q[j] == c:
                    if j + 1 < n and q[j + 1] == c:
                        j += 2
                        continue
                    break
                j += 1
            out.append(" ")
            i = j + 1
        elif q.startswith("--", i):
            while i < n and q[i] != "\n":
                i += 1
        elif q.startswith("/*", i):
            j = q.find("*/", i + 2)
            i = n if j < 0 else j + 2
            out.append(" ")
        else:
            out.append(c)
            i += 1
    return "".join(out)


def refusal(q):
    bare = skeleton(q)
    if ";" in bare:
        return "one statement per block; separate statements with ';;'"
    if not ALLOWED_START.search(bare):
        return "only SELECT, WITH and EXPLAIN are allowed"
    return None


def expand_times(sql):
    def ms(m):
        t = datetime.strptime(f"{m.group(1)} {m.group(2)}:{m.group(3) or '00'}", "%Y-%m-%d %H:%M:%S")
        return str(int(t.replace(tzinfo=timezone.utc).timestamp() * 1000))
    return TIME_MACRO.sub(ms, sql)


def show_time(v):
    if 1_000_000_000_000 <= v < 100_000_000_000_000:
        return datetime.fromtimestamp(v / 1000, timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")
    if 1_000_000_000 <= v < 100_000_000_000:
        return datetime.fromtimestamp(v, timezone.utc).isoformat().replace("+00:00", "Z")
    return str(v)


def clean(v):
    return "null" if v is None else str(v).replace("\t", " ").replace("\r", " ").replace("\n", "\\n")


def main(argv):
    if len(argv) < 2:
        print("usage: lq_logger.py <logger dir> <file.sql> [--timeout S] [--max-rows N] [--snbt] [--raw-ts]", file=sys.stderr)
        return 2
    timeout, max_rows, full, raw_ts = 60, 400, False, False
    args = iter(argv[2:])
    for a in args:
        if a == "--timeout":
            timeout = min(120, int(next(args)))
        elif a == "--max-rows":
            max_rows = min(20000, int(next(args)))
        elif a == "--snbt":
            full = True
        elif a == "--raw-ts":
            raw_ts = True
        else:
            print(f"unknown option {a}", file=sys.stderr)
            return 2
    sql = expand_times(Path(argv[1]).read_text())
    for q in sql.split(";;"):
        if not q.strip():
            continue
        started = time.monotonic()
        print("## " + q.strip().replace("\n", " "))
        refused = refusal(q)
        if refused:
            print("!! refused: " + refused)
            continue
        rows, more = 0, False
        # A fresh connection per statement: its own short read transaction and its own timeout.
        conn = None
        try:
            conn, _ = loggerdb.connect(argv[0], timeout)
            cursor = conn.execute(q)
            labels = [d[0] for d in cursor.description or []]
            print("\t".join(labels))
            for row in cursor:
                if rows == max_rows:
                    more = True
                    break
                rows += 1
                cells = []
                for label, v in zip(labels, row):
                    if isinstance(v, bytes):
                        cells.append(clean(loggerdb.blob(v, full)))
                    elif not raw_ts and isinstance(v, int) and label.upper() in TIME_COLUMNS:
                        cells.append(show_time(v))
                    else:
                        cells.append(clean(v))
                print("\t".join(cells))
        except sqlite3.Error as e:
            print("!! " + str(e).replace("\n", " ") + (" (timed out)" if "interrupted" in str(e) else ""))
        finally:
            if conn is not None:
                conn.close()
        cut = f" (cut at --max-rows {max_rows}; narrow the query or raise it)" if more else ""
        print(f"-- {rows} rows{cut}, {int((time.monotonic() - started) * 1000)} ms")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
