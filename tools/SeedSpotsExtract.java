import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/**
 * Reads the region files saved before the ore shuffle and writes, per chunk, the cells that held one of the
 * shuffled ores: those are the spots the world seed predicts (Ore Sim and similar tools).
 * Usage: java SeedSpotsExtract.java <region dir> <out.bin> [comma separated ore ids]
 * Palette entries: compound {Name|id, Properties}, a plain id string, or either wrapped as {"": ...} (mixed lists).
 * Output (gzip): "AXSS", int version 1, int chunks, then per chunk: int cx, int cz, int n, n x int (y<<8 | z<<4 | x).
 */
public class SeedSpotsExtract {

    static final Set<String> ORES = new HashSet<>(Arrays.asList(
        "diamond_ore", "deepslate_diamond_ore", "emerald_ore", "deepslate_emerald_ore", "gold_ore", "deepslate_gold_ore",
        "iron_ore", "deepslate_iron_ore", "lapis_ore", "deepslate_lapis_ore", "redstone_ore", "deepslate_redstone_ore",
        "ancient_debris"));

    public static void main(String[] args) throws Exception {
        if (args.length > 2) { ORES.clear(); ORES.addAll(Arrays.asList(args[2].split(","))); }
        File dir = new File(args[0]);
        File[] files = dir.listFiles((d, n) -> n.endsWith(".mca"));
        Arrays.sort(files);
        List<int[]> chunks = new ArrayList<>();
        long cells = 0, total = 0, diamonds = 0;
        for (File f : files) {
            byte[] region = Files.readAllBytes(f.toPath());
            if (region.length < 8192) continue;
            for (int i = 0; i < 1024; i++) {
                int loc = ((region[i * 4] & 255) << 16) | ((region[i * 4 + 1] & 255) << 8) | (region[i * 4 + 2] & 255);
                if (loc == 0) continue;
                int off = loc * 4096;
                if (off + 5 > region.length) continue;
                int len = ((region[off] & 255) << 24) | ((region[off + 1] & 255) << 16) | ((region[off + 2] & 255) << 8) | (region[off + 3] & 255);
                int type = region[off + 4];
                if (len <= 1 || off + 4 + len > region.length) continue;
                InputStream in = new ByteArrayInputStream(region, off + 5, len - 1);
                if (type == 1) in = new GZIPInputStream(in);
                else if (type == 2) in = new InflaterInputStream(in);
                else if (type != 3) { System.err.println("compression " + type + " in " + f); continue; }
                Map<String, Object> root;
                try (DataInputStream data = new DataInputStream(new BufferedInputStream(in))) {
                    int tag = data.readByte();
                    if (tag != 10) continue;
                    data.readUTF();
                    root = compound(data);
                } catch (Exception e) {
                    System.err.println("bad chunk in " + f + ": " + e);
                    continue;
                }
                total++;
                Object status = root.get("Status");
                if (status != null && !"minecraft:full".equals(status) && !"full".equals(status)) continue;
                int cx = (Integer) root.get("xPos"), cz = (Integer) root.get("zPos");
                List<Integer> found = new ArrayList<>();
                Object secs = root.get("sections");
                if (!(secs instanceof List)) continue;
                for (Object o : (List<?>) secs) {
                    Map<?, ?> sec = (Map<?, ?>) o;
                    int sy = ((Number) sec.get("Y")).intValue();
                    Map<?, ?> bs = (Map<?, ?>) sec.get("block_states");
                    if (bs == null) continue;
                    List<?> palette = (List<?>) bs.get("palette");
                    if (palette == null) continue;
                    boolean[] ore = new boolean[palette.size()];
                    boolean any = false;
                    for (int p = 0; p < palette.size(); p++) {
                        String name = nameOf(palette.get(p));
                        if (name.startsWith("minecraft:")) name = name.substring(10);
                        ore[p] = ORES.contains(name);
                        any |= ore[p];
                    }
                    if (!any) continue;
                    long[] longs = (long[]) bs.get("data");
                    if (longs == null) { // single-entry palette
                        if (ore[0]) for (int k = 0; k < 4096; k++) found.add(pack(sy, k));
                        continue;
                    }
                    int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(palette.size() - 1));
                    int per = 64 / bits;
                    long mask = (1L << bits) - 1;
                    for (int k = 0; k < 4096; k++) {
                        long v = longs[k / per] >>> ((k % per) * bits) & mask;
                        if (v < ore.length && ore[(int) v]) {
                            found.add(pack(sy, k));
                            String name = nameOf(palette.get((int) v));
                            if (name.contains("diamond")) diamonds++;
                        }
                    }
                }
                if (found.isEmpty()) continue;
                int[] row = new int[found.size() + 2];
                row[0] = cx; row[1] = cz;
                for (int k = 0; k < found.size(); k++) row[k + 2] = found.get(k);
                chunks.add(row);
                cells += found.size();
            }
        }
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(new FileOutputStream(args[1]))))) {
            out.writeBytes("AXSS");
            out.writeInt(1);
            out.writeInt(chunks.size());
            for (int[] row : chunks) {
                out.writeInt(row[0]);
                out.writeInt(row[1]);
                out.writeInt(row.length - 2);
                for (int k = 2; k < row.length; k++) out.writeInt(row[k]);
            }
        }
        System.out.println("regions " + files.length + " chunks read " + total + " chunks with ores " + chunks.size()
            + " ore cells " + cells + " diamonds " + diamonds + " -> " + new File(args[1]).length() + " bytes");
    }

    static String nameOf(Object o) {
        if (o instanceof Map && ((Map<?, ?>) o).containsKey("")) o = ((Map<?, ?>) o).get(""); // mixed list wrapper
        if (o instanceof String) return (String) o;
        Object n = ((Map<?, ?>) o).get("Name");
        if (n == null) n = ((Map<?, ?>) o).get("id");
        return n == null ? "" : (String) n;
    }

    /** Section index k = y<<8 | z<<4 | x inside the 16^3 section. */
    static int pack(int sectionY, int k) {
        int y = sectionY * 16 + (k >> 8);
        return (y << 8) | (k & 255);
    }

    static Map<String, Object> compound(DataInputStream in) throws IOException {
        Map<String, Object> map = new HashMap<>();
        while (true) {
            int type = in.readByte();
            if (type == 0) return map;
            String name = in.readUTF();
            map.put(name, payload(in, type));
        }
    }

    static Object payload(DataInputStream in, int type) throws IOException {
        switch (type) {
            case 1: return in.readByte();
            case 2: return in.readShort();
            case 3: return in.readInt();
            case 4: return in.readLong();
            case 5: return in.readFloat();
            case 6: return in.readDouble();
            case 7: { int n = in.readInt(); in.skipNBytes(n); return null; }
            case 8: return in.readUTF();
            case 9: {
                int t = in.readByte();
                int n = in.readInt();
                List<Object> list = new ArrayList<>(Math.max(0, n));
                for (int i = 0; i < n; i++) list.add(payload(in, t));
                return list;
            }
            case 10: return compound(in);
            case 11: { int n = in.readInt(); in.skipNBytes(4L * n); return null; }
            case 12: { int n = in.readInt(); long[] a = new long[n]; for (int i = 0; i < n; i++) a[i] = in.readLong(); return a; }
            default: throw new IOException("tag " + type);
        }
    }
}
