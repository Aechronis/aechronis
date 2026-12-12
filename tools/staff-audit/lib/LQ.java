import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.*;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.h2.store.fs.FileBase;
import org.h2.store.fs.FilePath;
import org.h2.store.fs.FilePathWrapper;

/**
 * Read-only H2 query runner for the staff audit. It never takes a file lock, so it can read a
 * database the game server has open, and it accepts nothing but single SELECT-style statements.
 *
 * usage: LQ <jdbc-url> <file.sql> [--timeout S] [--max-rows N] [--snbt] [--raw-ts]
 * Statements in the file are separated by ";;". {2026-11-29 18:00} expands to epoch milliseconds (UTC).
 */
public class LQ {
    public static class NoLockPath extends FilePathWrapper {
        public NoLockPath() {}
        @Override public String getScheme() { return "nolock"; }
        @Override public FileChannel open(String mode) throws IOException {
            return new NoLockChannel(getBase().open("r"));
        }
        @Override public boolean canWrite() { return false; }
    }

    static class NoLockChannel extends FileBase {
        private final FileChannel base;
        NoLockChannel(FileChannel base) { this.base = base; }
        @Override public int read(ByteBuffer dst) throws IOException { return base.read(dst); }
        @Override public int read(ByteBuffer dst, long position) throws IOException { return base.read(dst, position); }
        @Override public long position() throws IOException { return base.position(); }
        @Override public FileChannel position(long p) throws IOException { base.position(p); return this; }
        @Override public long size() throws IOException { return base.size(); }
        @Override public int write(ByteBuffer src) throws IOException { throw new IOException("read-only"); }
        @Override public int write(ByteBuffer src, long position) throws IOException { throw new IOException("read-only"); }
        @Override public FileChannel truncate(long s) throws IOException { throw new IOException("read-only"); }
        @Override public void force(boolean m) {}
        @Override protected void implCloseChannel() throws IOException { base.close(); }
        @Override public FileLock tryLock(long position, long size, boolean shared) {
            return new FileLock(this, position, size, shared) {
                @Override public boolean isValid() { return true; }
                @Override public void release() {}
            };
        }
        @Override public FileLock lock(long position, long size, boolean shared) { return tryLock(position, size, shared); }
    }

    // The database is opened read-only, so writes fail on their own. These are the functions and
    // statements that reach outside the database (files, URLs, other databases) or run more SQL.
    private static final Pattern BANNED = Pattern.compile(
        "\\b(FILE_READ|FILE_WRITE|CSVREAD|CSVWRITE|LINK_SCHEMA|RUNSCRIPT|SCRIPT|BACKUP|EXECUTE|CALL|CREATE|ALTER|DROP"
            + "|INSERT|UPDATE|DELETE|MERGE|TRUNCATE|GRANT|SET|SHUTDOWN)\\b",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern ALLOWED_START = Pattern.compile("^\\s*(SELECT|WITH|EXPLAIN|SHOW)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern TIME_MACRO =
        Pattern.compile("\\{(\\d{4}-\\d{2}-\\d{2})[ T](\\d{2}:\\d{2})(?::(\\d{2}))?Z?\\}");

    /** The statement with string literals, quoted identifiers and comments blanked out. */
    static String skeleton(String q) {
        StringBuilder b = new StringBuilder();
        int i = 0, n = q.length();
        while (i < n) {
            char c = q.charAt(i);
            if (c == '\'' || c == '"') {
                int j = i + 1;
                while (j < n) {
                    if (q.charAt(j) == c) {
                        if (j + 1 < n && q.charAt(j + 1) == c) { j += 2; continue; }
                        break;
                    }
                    j++;
                }
                b.append(' ');
                i = j + 1;
            } else if (c == '-' && i + 1 < n && q.charAt(i + 1) == '-') {
                while (i < n && q.charAt(i) != '\n') i++;
            } else if (c == '/' && i + 1 < n && q.charAt(i + 1) == '*') {
                int j = q.indexOf("*/", i + 2);
                i = j < 0 ? n : j + 2;
                b.append(' ');
            } else {
                b.append(c);
                i++;
            }
        }
        return b.toString();
    }

    static String refusal(String q) {
        String bare = skeleton(q);
        if (bare.indexOf(';') >= 0) return "one statement per block; separate statements with ';;'";
        if (!ALLOWED_START.matcher(bare).find()) return "only SELECT, WITH, EXPLAIN and SHOW are allowed";
        Matcher m = BANNED.matcher(bare);
        if (m.find()) return m.group(1).toUpperCase() + " is not allowed";
        return null;
    }

    static String expandTimes(String sql) {
        Matcher m = TIME_MACRO.matcher(sql);
        StringBuilder b = new StringBuilder();
        while (m.find()) {
            String sec = m.group(3) == null ? "00" : m.group(3);
            long ms = LocalDateTime.parse(m.group(1) + "T" + m.group(2) + ":" + sec).toInstant(ZoneOffset.UTC).toEpochMilli();
            m.appendReplacement(b, Long.toString(ms));
        }
        m.appendTail(b);
        return b.toString();
    }

    // --- NBT (nameless root, as written by the logger's ItemCodec) ---

    static Object readTag(DataInputStream in, int type, int depth) throws IOException {
        if (depth > 64) throw new IOException("nbt too deep");
        switch (type) {
            case 1: return in.readByte();
            case 2: return in.readShort();
            case 3: return in.readInt();
            case 4: return in.readLong();
            case 5: return in.readFloat();
            case 6: return in.readDouble();
            case 7: { int n = in.readInt(); in.skipNBytes(n); return "[B;" + n + " bytes]"; }
            case 8: return in.readUTF();
            case 9: {
                int t = in.readUnsignedByte();
                int n = in.readInt();
                List<Object> list = new ArrayList<>();
                for (int i = 0; i < n; i++) list.add(readTag(in, t, depth + 1));
                return list;
            }
            case 10: {
                Map<String, Object> map = new LinkedHashMap<>();
                while (true) {
                    int t = in.readUnsignedByte();
                    if (t == 0) return map;
                    String name = in.readUTF();
                    map.put(name, readTag(in, t, depth + 1));
                }
            }
            case 11: { int n = in.readInt(); in.skipNBytes(4L * n); return "[I;" + n + " ints]"; }
            case 12: { int n = in.readInt(); in.skipNBytes(8L * n); return "[L;" + n + " longs]"; }
            default: throw new IOException("bad nbt tag " + type);
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> parseNbt(byte[] v) {
        if (v == null || v.length < 2 || v[0] != 10) return null;
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(v, 1, v.length - 1))) {
            return (Map<String, Object>) readTag(in, 10, 0);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    static void snbt(Object o, StringBuilder b) {
        if (o instanceof Map<?, ?> m) {
            b.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!first) b.append(',');
                first = false;
                b.append(e.getKey()).append(':');
                snbt(e.getValue(), b);
            }
            b.append('}');
        } else if (o instanceof List<?> l) {
            b.append('[');
            for (int i = 0; i < l.size(); i++) {
                if (i > 0) b.append(',');
                snbt(l.get(i), b);
            }
            b.append(']');
        } else if (o instanceof String s) {
            b.append('"').append(s.replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        } else {
            b.append(o);
        }
    }

    static Object path(Object o, String... keys) {
        for (String k : keys) {
            if (!(o instanceof Map<?, ?> m)) return null;
            o = m.get(k);
        }
        return o;
    }

    /** "64×stone", "1×echo_shard[krupp-gun]": enough to follow an item without reading its NBT. */
    static String itemShort(Map<String, Object> item) {
        String id = String.valueOf(item.get("id"));
        if (id.startsWith("minecraft:")) id = id.substring(10);
        if (id.equals("air")) return "air";
        Object count = item.get("count");
        StringBuilder b = new StringBuilder().append(count == null ? 1 : count).append('×').append(id);
        Object name = path(item, "components", "minecraft:custom_data", "aechronis:name");
        if (name == null) name = path(item, "components", "minecraft:custom_name");
        if (name != null) {
            StringBuilder n = new StringBuilder();
            if (name instanceof String s) n.append(s); else snbt(name, n);
            b.append('[').append(n).append(']');
        }
        return b.toString();
    }

    @SuppressWarnings("unchecked")
    static String blob(byte[] v, boolean full) {
        if (v == null) return "null";
        Map<String, Object> nbt = parseNbt(v);
        if (nbt == null) {
            String h = HexFormat.of().formatHex(v);
            return h.length() > 240 ? h.substring(0, 240) + "…(" + v.length + " bytes)" : h;
        }
        if (!full && nbt.get("id") instanceof String) return itemShort(nbt);
        if (!full && nbt.containsKey("layout") && nbt.containsKey("size")) {
            StringBuilder b = new StringBuilder();
            for (Map.Entry<String, Object> e : nbt.entrySet()) {
                if (!(e.getValue() instanceof Map<?, ?> m) || !(m.get("id") instanceof String)) continue;
                String s = itemShort((Map<String, Object>) m);
                if (s.equals("air")) continue;
                if (b.length() > 0) b.append(", ");
                b.append(e.getKey()).append(':').append(s);
            }
            return b.length() == 0 ? "(empty)" : b.toString();
        }
        StringBuilder b = new StringBuilder();
        snbt(nbt, b);
        return b.toString();
    }

    static boolean timeColumn(String label) {
        String l = label.toUpperCase();
        return l.equals("TS") || l.equals("TIME") || l.equals("CREATED_AT") || l.equals("T0") || l.equals("T1");
    }

    static String time(long v) {
        if (v >= 1_000_000_000_000L && v < 100_000_000_000_000L) return Instant.ofEpochMilli(v).toString();
        if (v >= 1_000_000_000L && v < 100_000_000_000L) return Instant.ofEpochSecond(v).toString();
        return Long.toString(v);
    }

    static String clean(String s) {
        return s == null ? "null" : s.replace("\t", " ").replace("\r", " ").replace("\n", "\\n");
    }

    public static void main(String[] a) throws Exception {
        if (a.length < 2) {
            System.err.println("usage: LQ <jdbc-url> <file.sql> [--timeout S] [--max-rows N] [--snbt] [--raw-ts]");
            System.exit(2);
        }
        int timeout = 60, maxRows = 400;
        boolean full = false, rawTs = false;
        for (int i = 2; i < a.length; i++) {
            switch (a[i]) {
                case "--timeout" -> timeout = Math.min(120, Integer.parseInt(a[++i]));
                case "--max-rows" -> maxRows = Math.min(20000, Integer.parseInt(a[++i]));
                case "--snbt" -> full = true;
                case "--raw-ts" -> rawTs = true;
                default -> { System.err.println("unknown option " + a[i]); System.exit(2); }
            }
        }
        FilePath.register(new NoLockPath());
        String sql = expandTimes(new String(Files.readAllBytes(Paths.get(a[1]))));
        try (Connection c = DriverManager.getConnection(a[0], new Properties()); Statement s = c.createStatement()) {
            s.setQueryTimeout(timeout);
            for (String q : sql.split(";;")) {
                if (q.isBlank()) continue;
                long t0 = System.currentTimeMillis();
                System.out.println("## " + q.trim().replace('\n', ' '));
                String refused = refusal(q);
                if (refused != null) {
                    System.out.println("!! refused: " + refused);
                    continue;
                }
                int rows = 0;
                boolean more = false;
                try (ResultSet r = s.executeQuery(q)) {
                    ResultSetMetaData m = r.getMetaData();
                    int cols = m.getColumnCount();
                    StringBuilder h = new StringBuilder();
                    for (int i = 1; i <= cols; i++) h.append(i > 1 ? "\t" : "").append(m.getColumnLabel(i));
                    System.out.println(h);
                    while (r.next()) {
                        if (rows == maxRows) { more = true; break; }
                        rows++;
                        StringBuilder b = new StringBuilder();
                        for (int i = 1; i <= cols; i++) {
                            if (i > 1) b.append('\t');
                            int t = m.getColumnType(i);
                            if (t == Types.BLOB || t == Types.VARBINARY || t == Types.BINARY || t == Types.LONGVARBINARY) {
                                b.append(clean(blob(r.getBytes(i), full)));
                            } else if (!rawTs && t == Types.BIGINT && timeColumn(m.getColumnLabel(i))) {
                                long v = r.getLong(i);
                                b.append(r.wasNull() ? "null" : time(v));
                            } else {
                                b.append(clean(r.getString(i)));
                            }
                        }
                        System.out.println(b);
                    }
                } catch (SQLException e) {
                    System.out.println("!! " + e.getMessage().replace('\n', ' '));
                }
                System.out.println("-- " + rows + " rows" + (more ? " (cut at --max-rows " + maxRows + "; narrow the query or raise it)" : "")
                    + ", " + (System.currentTimeMillis() - t0) + " ms");
            }
        }
    }
}
