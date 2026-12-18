package com.wind.notes;

import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Word 导入引擎（v0.42.0）：.docx / .doc → Markdown（保内容路线，与 CONVERTER-REQ 的 I3 对应；
 * 老 .doc 走 MS-DOC 二进制件表（piece table）提文字，表格退化为按格分列的行）。
 * 产物写 files/docmd/<docId>.md，JS 经 /docmd/ 取回后走 createMdDoc 建档（doc.srcDoc 标记来源）。
 * 版式不还原：标题/粗斜体/列表/表格/超链接保留，图片只计数不导入（report.images）。
 */
public class DocEngine {

    public interface Progress { void onProgress(int done, int total); }

    static class Stats { int paras, tables, images; }

    public static JSONObject convert(File staged, File outMd, AtomicBoolean cancel) {
        long t0 = System.currentTimeMillis();
        JSONObject rep = new JSONObject();
        try {
            byte[] head = new byte[8];
            try (FileInputStream in = new FileInputStream(staged)) {
                int n = in.read(head);
                if (n < 4) throw new Exception("file too small");
            }
            Stats st = new Stats();
            String md, format;
            if (head[0] == 'P' && head[1] == 'K') {
                format = "docx";
                md = docxToMd(staged, st);
            } else if ((head[0] & 0xFF) == 0xD0 && (head[1] & 0xFF) == 0xCF) {
                format = "doc";
                md = docToMd(staged, st);
            } else {
                throw new Exception("Not a Word file (.doc/.docx)");
            }
            if (cancel != null && cancel.get()) throw new Exception("cancelled");
            if (md == null || md.trim().isEmpty()) throw new Exception("No text could be extracted from this file");
            File tmp = new File(outMd.getParentFile(), outMd.getName() + ".tmp");
            outMd.getParentFile().mkdirs();
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(md.getBytes("UTF-8"));
            }
            if (outMd.exists()) outMd.delete();
            if (!tmp.renameTo(outMd)) throw new Exception("write failed");
            rep.put("ok", true);
            rep.put("format", format);
            rep.put("chars", md.length());
            rep.put("paras", st.paras);
            rep.put("tables", st.tables);
            rep.put("images", st.images);
            rep.put("ms", System.currentTimeMillis() - t0);
        } catch (Exception e) {
            try {
                rep.put("ok", false);
                rep.put("error", String.valueOf(e.getMessage()).substring(0, Math.min(120, String.valueOf(e.getMessage()).length())));
            } catch (Exception ignored) {}
        }
        return rep;
    }

    /* ================= .docx → Markdown ================= */

    private static String ln(String name) {
        if (name == null) return "";
        int i = name.indexOf(':');
        return i >= 0 ? name.substring(i + 1) : name;
    }

    private static String attr(XmlPullParser p, String local) {
        for (int i = 0; i < p.getAttributeCount(); i++) {
            if (ln(p.getAttributeName(i)).equals(local)) return p.getAttributeValue(i);
        }
        return null;
    }

    private static byte[] readZipEntry(File f, String want, Map<String, byte[]> sink) throws Exception {
        // 不能在命中 want 时提前返回：styles/numbering/rels 往往排在 document.xml 之后，要扫完整包
        byte[] found = null;
        try (ZipInputStream zin = new ZipInputStream(new FileInputStream(f))) {
            ZipEntry e;
            byte[] buf = new byte[64 * 1024];
            while ((e = zin.getNextEntry()) != null) {
                String name = e.getName();
                boolean isWant = name.equals(want);
                if (isWant || (sink != null && sink.containsKey(name))) {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    int n;
                    while ((n = zin.read(buf)) > 0) bos.write(buf, 0, n);
                    byte[] data = bos.toByteArray();
                    if (isWant) found = data;
                    else sink.put(name, data);
                }
            }
        }
        return found;
    }

    /** styleId → 标题级别（0=非标题）；先查 styles.xml 的名字映射，再按 styleId 本身猜 */
    private static int headingLevel(String styleId, Map<String, String> styleNames) {
        if (styleId == null) return 0;
        String name = styleNames.get(styleId);
        String cand = (name != null ? name : styleId).toLowerCase().replace(" ", "");
        if (cand.equals("title") || cand.equals("标题")) return 1;
        String[] prefs = {"heading", "标题"};
        for (String pre : prefs) {
            if (cand.startsWith(pre)) {
                String rest = cand.substring(pre.length());
                if (rest.length() == 1 && rest.charAt(0) >= '1' && rest.charAt(0) <= '6') return rest.charAt(0) - '0';
            }
        }
        if (cand.length() == 1 && cand.charAt(0) >= '1' && cand.charAt(0) <= '6' && name != null
                && (name.contains("标题") || name.toLowerCase().contains("heading"))) return cand.charAt(0) - '0';
        return 0;
    }

    private static String docxToMd(File f, Stats st) throws Exception {
        Map<String, byte[]> extra = new HashMap<>();
        extra.put("word/_rels/document.xml.rels", null);
        extra.put("word/numbering.xml", null);
        extra.put("word/styles.xml", null);
        byte[] docXml = readZipEntry(f, "word/document.xml", extra);
        if (docXml == null) throw new Exception("word/document.xml missing — not a valid .docx");

        // rels：id → 外部链接目标
        Map<String, String> rels = new HashMap<>();
        byte[] relsXml = extra.get("word/_rels/document.xml.rels");
        if (relsXml != null) {
            XmlPullParser p = newParser(relsXml);
            int ev = p.getEventType();
            while (ev != XmlPullParser.END_DOCUMENT) {
                if (ev == XmlPullParser.START_TAG && ln(p.getName()).equals("Relationship")) {
                    String id = attr(p, "Id"), target = attr(p, "Target"), mode = attr(p, "TargetMode");
                    if (id != null && target != null && "External".equals(mode)) rels.put(id, target);
                }
                ev = p.next();
            }
        }
        // styles：styleId → 名称；styleId → 样式自带列表编号 [numId, ilvl]（python-docx/WPS 的列表样式把 numPr 挂在样式上）
        Map<String, String> styleNames = new HashMap<>();
        Map<String, int[]> styleNums = new HashMap<>();
        byte[] stylesXml = extra.get("word/styles.xml");
        if (stylesXml != null) {
            XmlPullParser p = newParser(stylesXml);
            int ev = p.getEventType();
            String curId = null;
            int curNum = -1, curIlvl = 0;
            while (ev != XmlPullParser.END_DOCUMENT) {
                String name = ln(p.getName());
                if (ev == XmlPullParser.START_TAG && name.equals("style")) { curId = attr(p, "styleId"); curNum = -1; curIlvl = 0; }
                else if (ev == XmlPullParser.START_TAG && name.equals("name") && curId != null) {
                    String v = attr(p, "val");
                    if (v != null) styleNames.put(curId, v);
                } else if (ev == XmlPullParser.START_TAG && name.equals("numId") && curId != null) curNum = parseIntSafe(attr(p, "val"), -1);
                else if (ev == XmlPullParser.START_TAG && name.equals("ilvl") && curId != null) curIlvl = parseIntSafe(attr(p, "val"), 0);
                else if (ev == XmlPullParser.END_TAG && name.equals("style")) {
                    if (curId != null && curNum >= 0) styleNums.put(curId, new int[]{curNum, curIlvl});
                    curId = null;
                }
                ev = p.next();
            }
        }
        // numbering：numId → (ilvl → 是否十进制编号)
        Map<String, Map<Integer, Boolean>> numFmt = new HashMap<>();
        byte[] numXml = extra.get("word/numbering.xml");
        if (numXml != null) {
            Map<String, Map<Integer, Boolean>> absFmt = new HashMap<>();
            Map<String, String> numToAbs = new HashMap<>();
            XmlPullParser p = newParser(numXml);
            int ev = p.getEventType();
            String curAbs = null, curNum = null;
            int curLvl = -1;
            while (ev != XmlPullParser.END_DOCUMENT) {
                String name = ln(p.getName());
                if (ev == XmlPullParser.START_TAG) {
                    if (name.equals("abstractNum")) { curAbs = attr(p, "abstractNumId"); if (curAbs != null) absFmt.put(curAbs, new HashMap<>()); }
                    else if (name.equals("num")) { curNum = attr(p, "numId"); }
                    else if (name.equals("abstractNumId") && curNum != null) { String v = attr(p, "val"); if (v != null) numToAbs.put(curNum, v); }
                    else if (name.equals("lvl") && curAbs != null) { String v = attr(p, "ilvl"); curLvl = v != null ? parseIntSafe(v, -1) : -1; }
                    else if (name.equals("numFmt") && curAbs != null && curLvl >= 0) {
                        String v = attr(p, "val");
                        boolean dec = v != null && (v.contains("decimal") || v.contains("Decimal"));
                        absFmt.get(curAbs).put(curLvl, dec);
                    }
                } else if (ev == XmlPullParser.END_TAG) {
                    if (name.equals("abstractNum")) curAbs = null;
                    if (name.equals("num")) curNum = null;
                    if (name.equals("lvl")) curLvl = -1;
                }
                ev = p.next();
            }
            for (Map.Entry<String, String> e : numToAbs.entrySet()) {
                Map<Integer, Boolean> m = absFmt.get(e.getValue());
                if (m != null) numFmt.put(e.getKey(), m);
            }
        }

        StringBuilder out = new StringBuilder();
        XmlPullParser p = newParser(docXml);
        int ev = p.getEventType();
        // 段落状态
        boolean inP = false, inRun = false, runBold = false, runItalic = false, inInstr = false, inNumPr = false, pSawNum = false;
        String pStyle = null;
        int pNumId = -1, pIlvl = 0, runFmt = 0; // runFmt：已写入 pBuf 的格式态 0 无 / 1 斜 / 2 粗 / 3 粗斜
        StringBuilder pBuf = new StringBuilder();
        int linkStart = -1;
        String linkUrl = null;
        Map<String, Integer> listCounters = new HashMap<>();
        // 表格状态（栈，支持嵌套表格退化）
        List<List<List<String>>> tblStack = new ArrayList<>();
        List<List<String>> curRows = null;
        List<String> curRow = null;
        StringBuilder cellBuf = null;

        while (ev != XmlPullParser.END_DOCUMENT) {
            String name = ln(p.getName());
            if (ev == XmlPullParser.START_TAG) {
                switch (name) {
                    case "tbl":
                        tblStack.add(new ArrayList<>());
                        curRows = tblStack.get(tblStack.size() - 1);
                        break;
                    case "tr":
                        if (curRows != null) curRow = new ArrayList<>();
                        break;
                    case "tc":
                        cellBuf = new StringBuilder();
                        break;
                    case "p":
                        inP = true; pStyle = null; pNumId = -1; pIlvl = 0; pSawNum = false; runFmt = 0;
                        pBuf.setLength(0); linkStart = -1; linkUrl = null;
                        break;
                    case "pStyle":
                        if (inP) pStyle = attr(p, "val");
                        break;
                    case "numPr":
                        inNumPr = true; if (inP) pSawNum = true;
                        break;
                    case "ilvl":
                        if (inP && inNumPr) pIlvl = parseIntSafe(attr(p, "val"), 0);
                        break;
                    case "numId":
                        if (inP && inNumPr) pNumId = parseIntSafe(attr(p, "val"), -1);
                        break;
                    case "r":
                        inRun = true; runBold = false; runItalic = false;
                        break;
                    case "b":
                        if (inRun) runBold = true;
                        break;
                    case "i":
                        if (inRun) runItalic = true;
                        break;
                    case "instrText":
                        inInstr = true;
                        break;
                    case "hyperlink": {
                        closeRunFmt(pBuf, runFmt); runFmt = 0;
                        String id = attr(p, "id");
                        linkUrl = id != null ? rels.get(id) : null;
                        linkStart = linkUrl != null ? pBuf.length() : -1;
                        break;
                    }
                    case "t":
                        break;
                    case "tab":
                        if (inP) { closeRunFmt(pBuf, runFmt); runFmt = 0; pBuf.append(' '); }
                        break;
                    case "br":
                    case "cr":
                        if (inP) { closeRunFmt(pBuf, runFmt); runFmt = 0; pBuf.append(cellBuf != null ? ' ' : '\n'); }
                        break;
                    case "blip":
                        st.images++;
                        break;
                    default:
                        break;
                }
            } else if (ev == XmlPullParser.TEXT) {
                if (inP && !inInstr && p.getText() != null) {
                    int fmt = (runBold ? 2 : 0) | (runItalic ? 1 : 0);
                    if (fmt != runFmt) {
                        closeRunFmt(pBuf, runFmt);
                        if (fmt == 3) pBuf.append("***");
                        else if (fmt == 2) pBuf.append("**");
                        else if (fmt == 1) pBuf.append("*");
                        runFmt = fmt;
                    }
                    pBuf.append(p.getText());
                }
            } else if (ev == XmlPullParser.END_TAG) {
                switch (name) {
                    case "numPr":
                        inNumPr = false;
                        break;
                    case "instrText":
                        inInstr = false;
                        break;
                    case "r":
                        inRun = false;
                        break;
                    case "hyperlink":
                        if (linkStart >= 0 && linkUrl != null && pBuf.length() > linkStart) {
                            pBuf.insert(linkStart, '[');
                            pBuf.append("](").append(linkUrl).append(')');
                        }
                        linkStart = -1; linkUrl = null;
                        break;
                    case "p": {
                        inP = false;
                        closeRunFmt(pBuf, runFmt); runFmt = 0;
                        if (!pSawNum && pStyle != null && styleNums.containsKey(pStyle)) {
                            int[] sn = styleNums.get(pStyle);
                            pNumId = sn[0]; pIlvl = sn[1];
                        }
                        String text = pBuf.toString().replaceAll("[ \\u3000]+", " ").trim();
                        if (cellBuf != null) {
                            if (cellBuf.length() > 0 && !text.isEmpty()) cellBuf.append(' ');
                            cellBuf.append(text);
                        } else if (!text.isEmpty()) {
                            int hl = headingLevel(pStyle, styleNames);
                            if (hl > 0) {
                                String plain = text.replace("**", "").replace("*", "");
                                for (int hi = 0; hi < hl; hi++) out.append('#');
                                out.append(' ').append(plain).append("\n\n");
                                listCounters.clear();
                            } else if (pNumId >= 0) {
                                Map<Integer, Boolean> fmts = numFmt.get(String.valueOf(pNumId));
                                boolean dec = fmts != null && Boolean.TRUE.equals(fmts.get(pIlvl));
                                StringBuilder pre = new StringBuilder();
                                for (int i = 0; i < pIlvl; i++) pre.append("  ");
                                if (dec) {
                                    String key = pNumId + ":" + pIlvl;
                                    int c = listCounters.getOrDefault(key, 0) + 1;
                                    listCounters.put(key, c);
                                    pre.append(c).append(". ");
                                } else pre.append("- ");
                                out.append(pre).append(text).append("\n\n");
                            } else {
                                out.append(text).append("\n\n");
                                listCounters.clear();
                            }
                            st.paras++;
                        } else {
                            listCounters.clear();
                        }
                        break;
                    }
                    case "tc":
                        if (curRow != null && cellBuf != null) curRow.add(cellBuf.toString().trim());
                        cellBuf = null;
                        break;
                    case "tr":
                        if (curRows != null && curRow != null) curRows.add(curRow);
                        curRow = null;
                        break;
                    case "tbl": {
                        List<List<String>> rows = tblStack.remove(tblStack.size() - 1);
                        curRows = tblStack.isEmpty() ? null : tblStack.get(tblStack.size() - 1);
                        if (!tblStack.isEmpty()) {
                            // 嵌套表格：退化成文字并入外层单元格
                            if (cellBuf != null) {
                                for (List<String> r : rows) {
                                    if (cellBuf.length() > 0) cellBuf.append(' ');
                                    cellBuf.append(String.join(" | ", r));
                                }
                            }
                        } else if (!rows.isEmpty()) {
                            int cols = 0;
                            for (List<String> r : rows) cols = Math.max(cols, r.size());
                            if (cols > 0) {
                                for (int ri = 0; ri < rows.size(); ri++) {
                                    List<String> r = rows.get(ri);
                                    StringBuilder line = new StringBuilder("|");
                                    for (int ci = 0; ci < cols; ci++) {
                                        String cell = ci < r.size() ? r.get(ci).replace("|", "\\|") : "";
                                        line.append(' ').append(cell).append(" |");
                                    }
                                    out.append(line).append('\n');
                                    if (ri == 0) {
                                        StringBuilder sep = new StringBuilder("|");
                                        for (int ci = 0; ci < cols; ci++) sep.append(" --- |");
                                        out.append(sep).append('\n');
                                    }
                                }
                                out.append('\n');
                                st.tables++;
                            }
                        }
                        break;
                    }
                    default:
                        break;
                }
            }
            ev = p.next();
        }
        return out.toString().replaceAll("\n{3,}", "\n\n").trim() + "\n";
    }

    private static void closeRunFmt(StringBuilder buf, int fmt) {
        if (fmt == 3) buf.append("***");
        else if (fmt == 2) buf.append("**");
        else if (fmt == 1) buf.append("*");
    }

    private static int parseIntSafe(String s, int dft) {
        try { return Integer.parseInt(s); } catch (Exception e) { return dft; }
    }

    private static XmlPullParser newParser(byte[] xml) throws Exception {
        XmlPullParserFactory fac = XmlPullParserFactory.newInstance();
        fac.setNamespaceAware(false);
        XmlPullParser p = fac.newPullParser();
        p.setInput(new ByteArrayInputStream(xml), null);
        return p;
    }

    /* ================= 老 .doc（MS-DOC 二进制）→ 文本 ================= */

    private static int u16(byte[] b, int off) { return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8); }

    private static long u32(byte[] b, int off) {
        return (b[off] & 0xFFL) | ((b[off + 1] & 0xFFL) << 8) | ((b[off + 2] & 0xFFL) << 16) | ((b[off + 3] & 0xFFL) << 24);
    }

    /** 极简 OLE2 复合文件读取：只为取 WordDocument 与 xTable 两个流 */
    static class Ole {
        final byte[] data;
        final int sectorSize, miniSectorSize, miniCutoff;
        final int[] fat, miniFat;
        final byte[] miniStream;
        static class Entry { String name; int type; long start, size; }
        final List<Entry> entries = new ArrayList<>();

        Ole(byte[] d) throws Exception {
            data = d;
            if (d.length < 512 || (d[0] & 0xFF) != 0xD0 || (d[1] & 0xFF) != 0xCF) throw new Exception("not an OLE file");
            sectorSize = 1 << u16(d, 30);
            miniSectorSize = 1 << u16(d, 32);
            miniCutoff = (int) u32(d, 56);
            int firstDir = (int) u32(d, 48);
            int firstMiniFat = (int) u32(d, 60);
            int numMiniFat = (int) u32(d, 64);
            int firstDifat = (int) u32(d, 68);
            // DIFAT：表头 109 个 + 扩展扇区链
            List<Integer> fatSectors = new ArrayList<>();
            for (int i = 0; i < 109; i++) {
                long v = u32(d, 76 + i * 4);
                if (v < 0xFFFFFFFAL) fatSectors.add((int) v);
            }
            int dif = firstDifat;
            int guard = 0;
            while (dif >= 0 && guard++ < 64) {
                int base = sectorOff(dif);
                int per = sectorSize / 4 - 1;
                for (int i = 0; i < per; i++) {
                    long v = u32(d, base + i * 4);
                    if (v < 0xFFFFFFFAL) fatSectors.add((int) v);
                }
                dif = (int) u32(d, base + per * 4);
            }
            fat = new int[fatSectors.size() * (sectorSize / 4)];
            int fi = 0;
            for (int s : fatSectors) {
                int base = sectorOff(s);
                for (int i = 0; i < sectorSize / 4; i++) fat[fi++] = (int) u32(d, base + i * 4);
            }
            // 目录
            byte[] dirBytes = readChain(firstDir, fat, sectorSize);
            Entry root = null;
            for (int off = 0; off + 128 <= dirBytes.length; off += 128) {
                int nameLen = u16(dirBytes, off + 64);
                if (nameLen < 2) continue;
                Entry e = new Entry();
                e.name = new String(dirBytes, off, nameLen - 2, "UTF-16LE");
                e.type = dirBytes[off + 66] & 0xFF;
                e.start = u32(dirBytes, off + 116);
                e.size = u32(dirBytes, off + 120);
                entries.add(e);
                if (e.type == 5) root = e;
            }
            if (root == null) throw new Exception("OLE root missing");
            miniStream = readChain((int) root.start, fat, sectorSize, (int) Math.min(root.size, Integer.MAX_VALUE));
            // MiniFAT
            if (numMiniFat > 0 && firstMiniFat >= 0) {
                byte[] mf = readChain(firstMiniFat, fat, sectorSize);
                miniFat = new int[mf.length / 4];
                for (int i = 0; i < miniFat.length; i++) miniFat[i] = (int) u32(mf, i * 4);
            } else miniFat = new int[0];
        }

        int sectorOff(int sid) { return (sid + 1) * sectorSize; }

        byte[] readChain(int start, int[] table, int unit) { return readChain(start, table, unit, -1); }

        byte[] readChain(int start, int[] table, int unit, int limit) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            int sid = start;
            int guard = 0;
            while (sid >= 0 && guard++ < 100000) {
                int off = unit == sectorSize ? sectorOff(sid) : sid * unit;
                byte[] src = unit == sectorSize ? data : miniStream;
                if (off < 0 || off + unit > src.length) break;
                bos.write(src, off, unit);
                if (sid >= table.length) break;
                sid = table[sid];
            }
            byte[] all = bos.toByteArray();
            if (limit >= 0 && all.length > limit) {
                byte[] cut = new byte[limit];
                System.arraycopy(all, 0, cut, 0, limit);
                return cut;
            }
            return all;
        }

        byte[] stream(String name) {
            for (Entry e : entries) {
                if (e.type == 2 && e.name.equals(name)) {
                    if (e.size < miniCutoff && miniFat.length > 0) {
                        return readChain((int) e.start, miniFat, miniSectorSize, (int) e.size);
                    }
                    return readChain((int) e.start, fat, sectorSize, (int) e.size);
                }
            }
            return null;
        }
    }

    private static String docToMd(File f, Stats st) throws Exception {
        byte[] all;
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            all = bos.toByteArray();
        }
        Ole ole = new Ole(all);
        byte[] wd = ole.stream("WordDocument");
        if (wd == null || wd.length < 512) throw new Exception("WordDocument stream missing");
        int flags = u16(wd, 0x000A);
        String tblName = (flags & 0x0200) != 0 ? "1Table" : "0Table";
        byte[] tbl = ole.stream(tblName);
        if (tbl == null) throw new Exception(tblName + " stream missing");
        long fcClx = u32(wd, 0x01A2);
        long lcbClx = u32(wd, 0x01A6);
        if (fcClx + lcbClx > tbl.length || lcbClx < 5) throw new Exception("piece table not found");
        // Clx：跳过 Prc（0x01），找到 Pcdt（0x02）
        int pos = (int) fcClx;
        int end = (int) (fcClx + lcbClx);
        int pcdtOff = -1;
        long pcdtLen = 0;
        while (pos < end) {
            int tag = tbl[pos] & 0xFF;
            if (tag == 0x01) {
                int cb = u16(tbl, pos + 1);
                pos += 3 + cb;
            } else if (tag == 0x02) {
                pcdtLen = u32(tbl, pos + 1);
                pcdtOff = pos + 5;
                break;
            } else break;
        }
        if (pcdtOff < 0) throw new Exception("piece table (Pcdt) not found");
        int nPieces = (int) ((pcdtLen - 4) / 12);
        if (nPieces <= 0) throw new Exception("no text pieces");
        int cpBase = pcdtOff;
        int pcdBase = pcdtOff + (nPieces + 1) * 4;
        Charset cp1252 = Charset.forName("windows-1252");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < nPieces; i++) {
            long cpStart = u32(tbl, cpBase + i * 4);
            long cpEnd = u32(tbl, cpBase + (i + 1) * 4);
            long chars = cpEnd - cpStart;
            if (chars <= 0) continue;
            long fc = u32(tbl, pcdBase + i * 8 + 2);
            boolean compressed = (fc & 0x40000000L) != 0;
            if (compressed) {
                long off = (fc & 0x3FFFFFFFL) / 2;
                if (off + chars > wd.length) chars = Math.max(0, wd.length - off);
                sb.append(new String(wd, (int) off, (int) chars, cp1252));
            } else {
                long off = fc & 0x3FFFFFFFL;
                long bytes = chars * 2;
                if (off + bytes > wd.length) bytes = Math.max(0, wd.length - off) / 2 * 2;
                sb.append(new String(wd, (int) off, (int) bytes, "UTF-16LE"));
            }
        }
        String raw = sb.toString();
        // 域代码清理：\u0013 指令开始 … \u0014 分隔 … \u0015 结束——去掉指令段，保留结果
        StringBuilder clean = new StringBuilder();
        boolean inInstr = false, inResult = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\u0013') { inInstr = true; inResult = false; continue; }
            if (c == '\u0014') { inInstr = false; inResult = true; continue; }
            if (c == '\u0015') { inInstr = false; inResult = false; continue; }
            if (inInstr) continue;
            clean.append(c);
        }
        String text = clean.toString()
                .replace('\u0007', '\t')          // 单元格/行结束标记 → 分列
                .replace('\u000B', '\n')
                .replace('\u000C', '\n')
                .replace('\r', '\n')
                .replace('\u001E', '-')
                .replace('\u001F', ' ');
        StringBuilder md = new StringBuilder();
        for (String line : text.split("\n")) {
            String t = line.replaceAll("[\\x00-\\x08\\x0E-\\x1F]", "").trim();
            if (t.isEmpty()) continue;
            if (t.indexOf('\t') >= 0) {
                String[] cells = t.split("\t", -1);
                List<String> keep = new ArrayList<>();
                for (String c : cells) if (!c.trim().isEmpty()) keep.add(c.trim());
                if (keep.size() > 1) { md.append(String.join(" | ", keep)).append("\n\n"); st.paras++; continue; }
                t = keep.isEmpty() ? "" : keep.get(0);
                if (t.isEmpty()) continue;
            }
            md.append(t).append("\n\n");
            st.paras++;
        }
        return md.toString().trim() + "\n";
    }

    /* ================= .docx → HTML 保版式（v0.43.0） =================
       与 MD 路线并行：原文件由壳层留底（convertFaithful 先抄一份到 docorig），
       本方法把 document.xml 译成带内联样式的 HTML 长页片段（表格线框/对齐/字号/
       缩进/列表编号/图片尽量按 Word 原意），分页与 Word 不保证一致。
       图片抽到 imgDir，片段里以 imgUrlPrefix + 文件名引用。 */

    public static class HtmlResult {
        String html; int paras, tables, images, textboxes;
        int blankParas, rowHRows;
        int pageW = 794, padT = 64, padR = 72, padB = 64, padL = 72;
    }

    public static JSONObject convertFaithful(File staged, File outHtml, File outMd, File imgDir,
                                             File origFile, String imgUrlPrefix, AtomicBoolean cancel) {
        long t0 = System.currentTimeMillis();
        JSONObject rep = new JSONObject();
        try {
            byte[] head = new byte[8];
            try (FileInputStream in = new FileInputStream(staged)) {
                if (in.read(head) < 4) throw new Exception("file too small");
            }
            if (!(head[0] == 'P' && head[1] == 'K')) {
                throw new Exception("Layout-keeping import needs .docx (old .doc has no layout data)");
            }
            // 原文件留底：逐字节抄一份，导出「无笔记 doc」时原样吐回
            origFile.getParentFile().mkdirs();
            copyFile(staged, origFile);
            // 文字版（给 AI 阅读/圈问兜底）：复用 MD 引擎另跑一遍
            Stats stm = new Stats();
            String md = docxToMd(staged, stm);
            if (md != null && !md.trim().isEmpty()) writeUtf8(outMd, md);
            HtmlResult hr = docxToHtml(staged, imgDir, imgUrlPrefix);
            if (cancel != null && cancel.get()) throw new Exception("cancelled");
            if (hr.html == null || hr.html.trim().isEmpty()) throw new Exception("No content could be rendered from this file");
            writeUtf8(outHtml, hr.html);
            rep.put("ok", true);
            rep.put("format", "docx");
            rep.put("mode", "layout");
            rep.put("chars", md != null ? md.length() : 0);
            rep.put("paras", hr.paras);
            rep.put("tables", hr.tables);
            rep.put("images", hr.images);
            rep.put("textboxes", hr.textboxes);
            rep.put("blankParas", hr.blankParas);
            rep.put("rowHRows", hr.rowHRows);
            rep.put("pageW", hr.pageW);
            rep.put("padT", hr.padT); rep.put("padR", hr.padR); rep.put("padB", hr.padB); rep.put("padL", hr.padL);
            rep.put("ms", System.currentTimeMillis() - t0);
        } catch (Exception e) {
            try {
                rep.put("ok", false);
                rep.put("error", String.valueOf(e.getMessage()).substring(0, Math.min(120, String.valueOf(e.getMessage()).length())));
            } catch (Exception ignored) {}
        }
        return rep;
    }

    private static void copyFile(File src, File dst) throws Exception {
        try (FileInputStream in = new FileInputStream(src); FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[64 * 1024]; int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private static void writeUtf8(File f, String s) throws Exception {
        f.getParentFile().mkdirs();
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(s.getBytes("UTF-8")); }
        if (f.exists()) f.delete();
        if (!tmp.renameTo(f)) throw new Exception("write failed: " + f.getName());
    }

    private static String esc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '&') b.append("&amp;");
            else if (c == '<') b.append("&lt;");
            else if (c == '>') b.append("&gt;");
            else if (c == '"') b.append("&quot;");
            else b.append(c);
        }
        return b.toString();
    }

    private static boolean truthy(String v) {
        if (v == null) return true; // 元素出现即生效（<w:b/> 无 val）
        String s = v.trim().toLowerCase();
        return !(s.equals("0") || s.equals("false") || s.equals("off") || s.equals("none"));
    }

    private static String fmtPt(double pt) {
        if (Math.abs(pt - Math.round(pt)) < 0.01) return String.valueOf(Math.round(pt));
        return String.format(java.util.Locale.US, "%.1f", pt);
    }

    /* ---- 样式模型：run 属性 / 段落属性都用可合并的小对象，按 basedOn 链叠加 ---- */
    static class RP {
        String b, i, u, strike, color, sz, font, hl, shd, vert;
        void over(RP o) {
            if (o == null) return;
            if (o.b != null) b = o.b; if (o.i != null) i = o.i; if (o.u != null) u = o.u;
            if (o.strike != null) strike = o.strike; if (o.color != null) color = o.color;
            if (o.sz != null) sz = o.sz; if (o.font != null) font = o.font;
            if (o.hl != null) hl = o.hl; if (o.shd != null) shd = o.shd; if (o.vert != null) vert = o.vert;
        }
    }
    static class PP {
        String jc, sb, sa, line, lineRule, indL, indF, indH, shd;
        void over(PP o) {
            if (o == null) return;
            if (o.jc != null) jc = o.jc; if (o.sb != null) sb = o.sb; if (o.sa != null) sa = o.sa;
            if (o.line != null) line = o.line; if (o.lineRule != null) lineRule = o.lineRule;
            if (o.indL != null) indL = o.indL; if (o.indF != null) indF = o.indF; if (o.indH != null) indH = o.indH;
            if (o.shd != null) shd = o.shd;
        }
    }
    static class StyleDef {
        String name, basedOn, numId; int ilvl = -1;
        RP r = new RP(); PP p = new PP(); RP markR = new RP();
    }

    private static final Map<String, String> HL_COLORS = new HashMap<>();
    static {
        HL_COLORS.put("yellow", "#ffff00"); HL_COLORS.put("green", "#00ff00"); HL_COLORS.put("cyan", "#00ffff");
        HL_COLORS.put("magenta", "#ff00ff"); HL_COLORS.put("blue", "#0000ff"); HL_COLORS.put("red", "#ff0000");
        HL_COLORS.put("darkBlue", "#00008b"); HL_COLORS.put("darkCyan", "#008b8b"); HL_COLORS.put("darkGray", "#a9a9a9");
        HL_COLORS.put("darkGreen", "#006400"); HL_COLORS.put("darkMagenta", "#8b008b"); HL_COLORS.put("darkRed", "#8b0000");
        HL_COLORS.put("darkYellow", "#b8860b"); HL_COLORS.put("lightBlue", "#add8e6"); HL_COLORS.put("lightCyan", "#e0ffff");
        HL_COLORS.put("lightGray", "#d3d3d3"); HL_COLORS.put("lightGreen", "#90ee90"); HL_COLORS.put("lightMagenta", "#ff77ff");
        HL_COLORS.put("black", "#000000"); HL_COLORS.put("white", "#ffffff");
    }

    private static String hex6(String v) {
        if (v == null) return null;
        String s = v.trim();
        if (s.length() == 6) {
            for (int i = 0; i < 6; i++) if (Character.digit(s.charAt(i), 16) < 0) return null;
            return "#" + s.toLowerCase();
        }
        return null;
    }

    /** 把一组 run 属性（rPr 的子元素流）读进 RP；p 为当前解析器，name 是刚 START 的元素名 */
    private static void readRunProp(RP rp, XmlPullParser p, String name) {
        switch (name) {
            case "b": case "bCs": rp.b = truthy(attr(p, "val")) ? "1" : "0"; break;
            case "i": case "iCs": rp.i = truthy(attr(p, "val")) ? "1" : "0"; break;
            case "strike": rp.strike = truthy(attr(p, "val")) ? "1" : "0"; break;
            case "u": { String v = attr(p, "val"); rp.u = (v == null || truthy(v)) ? (v == null ? "single" : v) : "none"; break; }
            case "color": { String h = hex6(attr(p, "val")); if (h != null) rp.color = h; break; }
            case "sz": case "szCs": { String v = attr(p, "val"); if (v != null) rp.sz = v; break; }
            case "rFonts": {
                String a = attr(p, "ascii"), h = attr(p, "hAnsi"), e = attr(p, "eastAsia");
                String first = a != null ? a : h;
                StringBuilder f = new StringBuilder();
                java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
                if (first != null) for (String t : first.split(";")) if (!t.trim().isEmpty()) names.add(t.trim());
                if (e != null) for (String t : e.split(";")) if (!t.trim().isEmpty()) names.add(t.trim());
                for (String nm : names) { if (f.length() > 0) f.append(','); f.append('"').append(nm.replace("\"", "")).append('"'); }
                if (f.length() > 0) rp.font = f.toString();
                break;
            }
            case "highlight": { String v = attr(p, "val"); if (v != null && HL_COLORS.containsKey(v)) rp.hl = HL_COLORS.get(v); break; }
            case "shd": { String h = hex6(attr(p, "fill")); if (h != null) rp.shd = h; break; }
            case "vertAlign": { String v = attr(p, "val"); if (v != null) rp.vert = v; break; }
            default: break;
        }
    }

    private static void readParaProp(PP pp, XmlPullParser p, String name) {
        switch (name) {
            case "jc": { String v = attr(p, "val"); if (v != null) pp.jc = v; break; }
            case "spacing": {
                String v;
                if ((v = attr(p, "before")) != null) pp.sb = v;
                if ((v = attr(p, "after")) != null) pp.sa = v;
                if ((v = attr(p, "line")) != null) pp.line = v;
                if ((v = attr(p, "lineRule")) != null) pp.lineRule = v;
                break;
            }
            case "ind": {
                String v;
                if ((v = attr(p, "left")) != null) pp.indL = v;
                if ((v = attr(p, "firstLine")) != null) pp.indF = v;
                if ((v = attr(p, "hanging")) != null) pp.indH = v;
                break;
            }
            case "shd": { String h = hex6(attr(p, "fill")); if (h != null) pp.shd = h; break; }
            default: break;
        }
    }

    private static String runCss(RP r) {
        if (r == null) return "";
        StringBuilder c = new StringBuilder();
        if (r.font != null) c.append("font-family:").append(r.font).append(",sans-serif;");
        if (r.sz != null) { try { c.append("font-size:").append(fmtPt(Integer.parseInt(r.sz) / 2.0)).append("pt;"); } catch (Exception ignored) {} }
        if ("1".equals(r.b)) c.append("font-weight:bold;");
        if ("0".equals(r.b)) c.append("font-weight:normal;");
        if ("1".equals(r.i)) c.append("font-style:italic;");
        boolean ul = r.u != null && !r.u.equals("none");
        boolean st = "1".equals(r.strike);
        if (ul && st) c.append("text-decoration:underline line-through;");
        else if (ul) c.append("text-decoration:underline;");
        else if (st) c.append("text-decoration:line-through;");
        if (r.color != null) c.append("color:").append(r.color).append(';');
        String bg = r.hl != null ? r.hl : r.shd;
        if (bg != null) c.append("background:").append(bg).append(';');
        if ("superscript".equals(r.vert)) c.append("vertical-align:super;font-size:.75em;");
        else if ("subscript".equals(r.vert)) c.append("vertical-align:sub;font-size:.75em;");
        return c.toString();
    }

    private static String paraCss(PP p) {
        if (p == null) return "";
        StringBuilder c = new StringBuilder();
        if (p.jc != null) {
            String a = null;
            if (p.jc.equals("center")) a = "center";
            else if (p.jc.equals("right") || p.jc.equals("end")) a = "right";
            else if (p.jc.equals("both") || p.jc.equals("distribute")) a = "justify";
            else if (p.jc.equals("left") || p.jc.equals("start")) a = "left";
            if (a != null) c.append("text-align:").append(a).append(';');
        }
        if (p.sb != null) { try { c.append("margin-top:").append(fmtPt(Integer.parseInt(p.sb) / 20.0)).append("pt;"); } catch (Exception ignored) {} }
        if (p.sa != null) { try { c.append("margin-bottom:").append(fmtPt(Integer.parseInt(p.sa) / 20.0)).append("pt;"); } catch (Exception ignored) {} }
        if (p.line != null) {
            try {
                int lv = Integer.parseInt(p.line);
                if ("exact".equals(p.lineRule) || "atLeast".equals(p.lineRule)) c.append("line-height:").append(fmtPt(lv / 20.0)).append("pt;");
                else if (lv > 0) c.append("line-height:").append(fmtPt(lv / 240.0)).append(';');
            } catch (Exception ignored) {}
        }
        int indL = 0, indF = 0, indH = 0;
        try { if (p.indL != null) indL = Integer.parseInt(p.indL); } catch (Exception ignored) {}
        try { if (p.indF != null) indF = Integer.parseInt(p.indF); } catch (Exception ignored) {}
        try { if (p.indH != null) indH = Integer.parseInt(p.indH); } catch (Exception ignored) {}
        if (indL != 0) c.append("margin-left:").append(fmtPt(indL / 20.0)).append("pt;");
        if (indH != 0) c.append("padding-left:").append(fmtPt(indH / 20.0)).append("pt;text-indent:").append(fmtPt(-indH / 20.0)).append("pt;");
        else if (indF != 0) c.append("text-indent:").append(fmtPt(indF / 20.0)).append("pt;");
        if (p.shd != null) c.append("background:").append(p.shd).append(';');
        return c.toString();
    }

    /* ---- 表格缓冲（渲染要等全表到齐才能算 rowspan 与边框归属） ---- */
    static class HCell {
        StringBuilder html = new StringBuilder();
        int span = 1, tcw = 0; String vMerge, shd, vAlign;
        Map<String, String[]> borders = new HashMap<>();
    }
    static class HRow { List<HCell> cells = new ArrayList<>(); boolean header; int minHpx; }
    static class HTbl {
        List<HRow> rows = new ArrayList<>(); List<Integer> grid = new ArrayList<>();
        Map<String, String[]> borders = new HashMap<>(); boolean sawBorders;
    }

    private static String[] borderOf(XmlPullParser p) {
        String val = attr(p, "val"); if (val == null) val = "single";
        String sz = attr(p, "sz"); String col = hex6(attr(p, "color"));
        return new String[]{val, sz == null ? "4" : sz, col == null ? "#808080" : col};
    }

    private static String borderCss(String[] b) {
        if (b == null) return "border:none";
        String val = b[0];
        if (val.equals("nil") || val.equals("none") || val.equals("hidden")) return "border:none";
        double px = 0.75;
        try { px = Math.max(0.5, Integer.parseInt(b[1]) / 8.0 * 96.0 / 72.0); } catch (Exception ignored) {}
        String style = val.equals("double") ? "double" : val.equals("dotted") ? "dotted" : val.equals("dashed") ? "dashed" : "solid";
        return "border:" + fmtPt(px) + "px " + style + " " + b[2];
    }

    private static String renderTable(HTbl t) {
        if (t.rows.isEmpty()) return "";
        int cols = 0;
        for (HRow r : t.rows) { int s = 0; for (HCell c : r.cells) s += c.span; cols = Math.max(cols, s); }
        if (cols == 0) return "";
        String[] def = new String[]{"single", "4", "#bfbfbf"};
        StringBuilder h = new StringBuilder();
        h.append("<table class=\"doc-tbl\">");
        if (!t.grid.isEmpty()) {
            long tot = 0; for (int g : t.grid) tot += g;
            if (tot > 0) {
                h.append("<colgroup>");
                for (int g : t.grid) h.append("<col style=\"width:").append(fmtPt(g * 100.0 / tot)).append("%\">");
                h.append("</colgroup>");
            }
        }
        int nRows = t.rows.size();
        for (int ri = 0; ri < nRows; ri++) {
            HRow row = t.rows.get(ri);
            if (row.minHpx > 0) h.append("<tr style=\"height:").append(row.minHpx).append("px\">");
            else h.append("<tr>");
            int colPos = 0;
            for (HCell cell : row.cells) {
                if ("continue".equals(cell.vMerge)) { colPos += cell.span; continue; }
                int rowspan = 1;
                if ("restart".equals(cell.vMerge)) {
                    for (int rj = ri + 1; rj < nRows; rj++) {
                        int cp = 0; HCell below = null;
                        for (HCell c2 : t.rows.get(rj).cells) { if (cp == colPos) { below = c2; break; } cp += c2.span; }
                        if (below != null && "continue".equals(below.vMerge)) rowspan++; else break;
                    }
                }
                String tag = row.header ? "th" : "td";
                h.append('<').append(tag).append(" style=\"");
                String[] bt = cell.borders.containsKey("top") ? cell.borders.get("top") : (ri == 0 ? t.borders.get("top") : t.borders.get("insideH"));
                String[] bb = cell.borders.containsKey("bottom") ? cell.borders.get("bottom") : (ri == nRows - 1 ? t.borders.get("bottom") : t.borders.get("insideH"));
                String[] bl = cell.borders.containsKey("left") ? cell.borders.get("left") : (colPos == 0 ? t.borders.get("left") : t.borders.get("insideV"));
                String[] br = cell.borders.containsKey("right") ? cell.borders.get("right") : (colPos + cell.span >= cols ? t.borders.get("right") : t.borders.get("insideV"));
                if (!t.sawBorders) { bt = bb = bl = br = def; }
                h.append(borderCss(bt).replace("border:", "border-top:")).append(';');
                h.append(borderCss(bb).replace("border:", "border-bottom:")).append(';');
                h.append(borderCss(bl).replace("border:", "border-left:")).append(';');
                h.append(borderCss(br).replace("border:", "border-right:")).append(';');
                if (cell.shd != null) h.append("background:").append(cell.shd).append(';');
                if (cell.vAlign != null) h.append("vertical-align:").append(cell.vAlign.equals("center") ? "middle" : cell.vAlign).append(';');
                h.append('"');
                if (cell.span > 1) h.append(" colspan=\"").append(cell.span).append('"');
                if (rowspan > 1) h.append(" rowspan=\"").append(rowspan).append('"');
                h.append('>').append(cell.html.length() > 0 ? cell.html.toString() : "&nbsp;").append("</").append(tag).append('>');
                colPos += cell.span;
            }
            h.append("</tr>");
        }
        h.append("</table>");
        return h.toString();
    }

    private static String roman(int n) {
        if (n <= 0 || n > 3999) return String.valueOf(n);
        String[] th = {"", "M", "MM", "MMM"}; String[] hu = {"", "C", "CC", "CCC", "CD", "D", "DC", "DCC", "DCCC", "CM"};
        String[] te = {"", "X", "XX", "XXX", "XL", "L", "LX", "LXX", "LXXX", "XC"}; String[] on = {"", "I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX"};
        return th[n / 1000] + hu[(n / 100) % 10] + te[(n / 10) % 10] + on[n % 10];
    }

    private static String letter(int n, boolean upper) {
        if (n <= 0) return String.valueOf(n);
        StringBuilder s = new StringBuilder();
        int m = n;
        while (m > 0) { m--; s.insert(0, (char) ((upper ? 'A' : 'a') + (m % 26))); m /= 26; }
        return s.toString();
    }

    private static HtmlResult docxToHtml(File f, File imgDir, String imgUrlPrefix) throws Exception {
        // 一次扫包：正文 + 样式 + 编号 + 关系 + 媒体字节
        Map<String, byte[]> parts = new HashMap<>();
        Map<String, byte[]> media = new HashMap<>();
        try (ZipInputStream zin = new ZipInputStream(new FileInputStream(f))) {
            ZipEntry e; byte[] buf = new byte[64 * 1024];
            while ((e = zin.getNextEntry()) != null) {
                String name = e.getName();
                boolean want = name.equals("word/document.xml") || name.equals("word/styles.xml")
                        || name.equals("word/numbering.xml") || name.equals("word/_rels/document.xml.rels")
                        || name.startsWith("word/media/");
                if (!want) continue;
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                int n; while ((n = zin.read(buf)) > 0) bos.write(buf, 0, n);
                if (name.startsWith("word/media/")) media.put(name, bos.toByteArray());
                else parts.put(name, bos.toByteArray());
            }
        }
        byte[] docXml = parts.get("word/document.xml");
        if (docXml == null) throw new Exception("word/document.xml missing — not a valid .docx");

        // rels：id → 目标（图片要内部目标，超链接要外部目标，都收）
        Map<String, String> rels = new HashMap<>();
        byte[] relsXml = parts.get("word/_rels/document.xml.rels");
        if (relsXml != null) {
            XmlPullParser p = newParser(relsXml);
            int ev = p.getEventType();
            while (ev != XmlPullParser.END_DOCUMENT) {
                if (ev == XmlPullParser.START_TAG && ln(p.getName()).equals("Relationship")) {
                    String id = attr(p, "Id"), target = attr(p, "Target");
                    if (id != null && target != null) rels.put(id, target);
                }
                ev = p.next();
            }
        }
        // styles：含 basedOn 链、样式自带 r/p 属性与列表挂载
        Map<String, StyleDef> styles = new HashMap<>();
        Map<String, String> styleNames = new HashMap<>();
        StyleDef docDef = new StyleDef();
        byte[] stylesXml = parts.get("word/styles.xml");
        if (stylesXml != null) {
            XmlPullParser p = newParser(stylesXml);
            int ev = p.getEventType();
            StyleDef cur = null; String curId = null;
            boolean inR = false, inP = false, inDefaults = false;
            while (ev != XmlPullParser.END_DOCUMENT) {
                String name = ln(p.getName());
                if (ev == XmlPullParser.START_TAG) {
                    if (name.equals("docDefaults")) { inDefaults = true; cur = docDef; }
                    else if (name.equals("style") && !inDefaults) { curId = attr(p, "styleId"); cur = new StyleDef(); inR = inP = false; }
                    else if (cur != null && name.equals("rPr")) inR = true;
                    else if (cur != null && name.equals("pPr")) inP = true;
                    else if (cur != null && name.equals("name") && curId != null) { String v = attr(p, "val"); if (v != null) { cur.name = v; styleNames.put(curId, v); } }
                    else if (cur != null && name.equals("basedOn")) { String v = attr(p, "val"); if (v != null) cur.basedOn = v; }
                    else if (cur != null && inR) readRunProp(inP ? cur.markR : cur.r, p, name);
                    else if (cur != null && inP && !inR) {
                        readParaProp(cur.p, p, name);
                        if (name.equals("numId")) { String v = attr(p, "val"); if (v != null) cur.numId = v; }
                        if (name.equals("ilvl")) { String v = attr(p, "val"); if (v != null) cur.ilvl = parseIntSafe(v, 0); }
                    }
                } else if (ev == XmlPullParser.END_TAG) {
                    if (name.equals("rPr")) inR = false;
                    else if (name.equals("pPr")) inP = false;
                    else if (name.equals("style") && cur != null && curId != null) { styles.put(curId, cur); cur = null; curId = null; }
                    else if (name.equals("docDefaults")) { inDefaults = false; cur = null; }
                }
                ev = p.next();
            }
        }
        // numbering：numId → (ilvl → 格式名)
        Map<String, Map<Integer, String>> numFmts = new HashMap<>();
        byte[] numXml = parts.get("word/numbering.xml");
        if (numXml != null) {
            Map<String, Map<Integer, String>> absFmt = new HashMap<>();
            Map<String, String> numToAbs = new HashMap<>();
            XmlPullParser p = newParser(numXml);
            int ev = p.getEventType();
            String curAbs = null, curNum = null; int curLvl = -1;
            while (ev != XmlPullParser.END_DOCUMENT) {
                String name = ln(p.getName());
                if (ev == XmlPullParser.START_TAG) {
                    if (name.equals("abstractNum")) { curAbs = attr(p, "abstractNumId"); if (curAbs != null) absFmt.put(curAbs, new HashMap<>()); }
                    else if (name.equals("num")) curNum = attr(p, "numId");
                    else if (name.equals("abstractNumId") && curNum != null) { String v = attr(p, "val"); if (v != null) numToAbs.put(curNum, v); }
                    else if (name.equals("lvl") && curAbs != null) curLvl = parseIntSafe(attr(p, "ilvl"), -1);
                    else if (name.equals("numFmt") && curAbs != null && curLvl >= 0) { String v = attr(p, "val"); if (v != null) absFmt.get(curAbs).put(curLvl, v); }
                } else if (ev == XmlPullParser.END_TAG) {
                    if (name.equals("abstractNum")) curAbs = null;
                    if (name.equals("num")) curNum = null;
                    if (name.equals("lvl")) curLvl = -1;
                }
                ev = p.next();
            }
            for (Map.Entry<String, String> e : numToAbs.entrySet()) {
                Map<Integer, String> m = absFmt.get(e.getValue());
                if (m != null) numFmts.put(e.getKey(), m);
            }
        }

        HtmlResult res = new HtmlResult();
        StringBuilder out = new StringBuilder();
        List<StringBuilder> targets = new ArrayList<>();
        targets.add(out);
        List<HTbl> tblStack = new ArrayList<>();
        HRow curRowH = null; HCell curCellH = null;
        List<HRow> rowSave = new ArrayList<>(); List<HCell> cellSave = new ArrayList<>();
        Map<String, Integer> counters = new HashMap<>();
        // 段落状态
        boolean inP = false, inPPr = false, inNumPr = false, inRun = false, inRPr = false, inInstr = false, inDel = false, inFallback = false;
        String pStyle = null, runStyle = null, pNumId = null; int pIlvl = 0;
        PP directP = new PP(); RP directR = new RP(); RP runBaseCache = null; String runCssCache = null;
        StringBuilder pHtml = new StringBuilder(), spanBuf = new StringBuilder();
        String spanCss = null, spanLink = null, curLink = null;
        long pendCx = -1, pendCy = -1;
        int sectW = -1, sectML = -1, sectMR = -1, sectMT = -1, sectMB = -1;

        XmlPullParser p = newParser(docXml);
        int ev = p.getEventType();
        while (ev != XmlPullParser.END_DOCUMENT) {
            String name = ln(p.getName());
            if (ev == XmlPullParser.START_TAG) {
                switch (name) {
                    case "tbl": rowSave.add(curRowH); cellSave.add(curCellH); curRowH = null; curCellH = null; tblStack.add(new HTbl()); break;
                    case "tblGrid": break;
                    case "gridCol": if (!tblStack.isEmpty()) { String w = attr(p, "w"); if (w != null) tblStack.get(tblStack.size() - 1).grid.add(parseIntSafe(w, 0)); } break;
                    case "tblBorders": if (!tblStack.isEmpty()) tblStack.get(tblStack.size() - 1).sawBorders = true; break;
                    case "top": case "left": case "bottom": case "right": case "insideH": case "insideV":
                        if (!tblStack.isEmpty() && curCellH == null) tblStack.get(tblStack.size() - 1).borders.put(name, borderOf(p));
                        else if (curCellH != null) curCellH.borders.put(name, borderOf(p));
                        break;
                    case "tr": curRowH = new HRow(); break;
                    case "tblHeader": if (curRowH != null) curRowH.header = true; break;
                    case "trHeight": if (curRowH != null) { int hv = parseIntSafe(attr(p, "val"), 0); if (hv > 0) curRowH.minHpx = Math.max(curRowH.minHpx, hv / 15); } break;
                    case "tc": curCellH = new HCell(); targets.add(curCellH.html); break;
                    case "gridSpan": if (curCellH != null) curCellH.span = Math.max(1, parseIntSafe(attr(p, "val"), 1)); break;
                    case "vMerge": if (curCellH != null) { String v = attr(p, "val"); curCellH.vMerge = "restart".equals(v) ? "restart" : "continue"; } break;
                    case "vAlign": if (curCellH != null) { String v = attr(p, "val"); if (v != null) curCellH.vAlign = v; } break;
                    case "shd":
                        if (curCellH != null && !inP) { String h = hex6(attr(p, "fill")); if (h != null) curCellH.shd = h; }
                        else if (inP && inPPr && !inNumPr) readParaProp(directP, p, name);
                        else if (inRun && inRPr) readRunProp(directR, p, name);
                        break;
                    case "p":
                        inP = true; pStyle = null; pNumId = null; pIlvl = 0; directP = new PP();
                        pHtml.setLength(0); spanBuf.setLength(0); spanCss = null; spanLink = null; curLink = null;
                        break;
                    case "pPr": if (inP) inPPr = true; break;
                    case "pStyle": if (inP && inPPr) pStyle = attr(p, "val"); break;
                    case "numPr": if (inP && inPPr) inNumPr = true; break;
                    case "numId": if (inNumPr) pNumId = attr(p, "val"); break;
                    case "ilvl": if (inNumPr) pIlvl = parseIntSafe(attr(p, "val"), 0); break;
                    case "sectPr": break;
                    case "pgSz": { String w = attr(p, "w"); if (w != null) sectW = parseIntSafe(w, -1); break; }
                    case "pgMar": {
                        sectMT = parseIntSafe(attr(p, "top"), sectMT); sectMR = parseIntSafe(attr(p, "right"), sectMR);
                        sectMB = parseIntSafe(attr(p, "bottom"), sectMB); sectML = parseIntSafe(attr(p, "left"), sectML);
                        break;
                    }
                    case "r": inRun = true; directR = new RP(); runStyle = null; runCssCache = null; break;
                    case "rPr": if (inRun && !inPPr) inRPr = true; break;
                    case "rStyle": if (inRun) runStyle = attr(p, "val"); break;
                    case "hyperlink": { String id = attr(p, "id"); String t = id != null ? rels.get(id) : null; curLink = (t != null && (t.startsWith("http") || t.startsWith("mailto:"))) ? t : null; break; }
                    case "instrText": inInstr = true; break;
                    case "del": inDel = true; break;
                    case "Fallback": inFallback = true; break;
                    case "txbxContent": res.textboxes++; break;
                    case "extent": { String cx = attr(p, "cx"), cy = attr(p, "cy"); if (cx != null) { try { pendCx = Long.parseLong(cx); pendCy = Long.parseLong(cy); } catch (Exception ignored) {} } break; }
                    case "blip": {
                        if (inP && !inFallback) {
                            String id = attr(p, "embed");
                            String target = id != null ? rels.get(id) : null;
                            if (target != null) {
                                String full = target.startsWith("/") ? target.substring(1) : (target.startsWith("word/") ? target : "word/" + target);
                                byte[] bytes = media.get(full);
                                if (bytes != null) {
                                    String base = full.substring(full.lastIndexOf('/') + 1).replaceAll("[^A-Za-z0-9._-]", "_");
                                    try {
                                        imgDir.mkdirs();
                                        try (FileOutputStream fo = new FileOutputStream(new File(imgDir, base))) { fo.write(bytes); }
                                        // 冲掉当前 span，把图片作为独立内联元素插入
                                        if (spanBuf.length() > 0) { appendSpan(pHtml, spanCss, spanLink, spanBuf); spanBuf.setLength(0); }
                                        pHtml.append("<img src=\"").append(esc(imgUrlPrefix + base)).append("\"");
                                        if (pendCx > 0) pHtml.append(" style=\"width:").append(Math.round(pendCx / 9525.0)).append("px");
                                        if (pendCy > 0) pHtml.append(";height:").append(Math.round(pendCy / 9525.0)).append("px");
                                        if (pendCx > 0) pHtml.append('"');
                                        pHtml.append('>');
                                        res.images++;
                                    } catch (Exception ignored) {}
                                }
                            }
                        }
                        pendCx = -1; pendCy = -1;
                        break;
                    }
                    case "tab": if (inP) spanBuf.append("&#160;&#160;&#160;&#160;"); break;
                    case "br": case "cr": {
                        if (inP) {
                            String bt = attr(p, "type");
                            if (spanBuf.length() > 0) { appendSpan(pHtml, spanCss, spanLink, spanBuf); spanBuf.setLength(0); }
                            pHtml.append("page".equals(bt) ? "<hr class=\"doc-pgbrk\">" : "<br>");
                        }
                        break;
                    }
                    case "noBreakHyphen": if (inP) spanBuf.append('-'); break;
                    default:
                        if (inP && inPPr && !inNumPr && !name.equals("rPr")) readParaProp(directP, p, name);
                        else if (inRun && inRPr) readRunProp(directR, p, name);
                        break;
                }
            } else if (ev == XmlPullParser.TEXT) {
                if (inP && inRun && !inInstr && !inDel && p.getText() != null) {
                    if (runCssCache == null) {
                        RP acc = new RP();
                        acc.over(docDef.r);
                        for (String sid : chainOf(styles, pStyle)) { StyleDef sd = styles.get(sid); if (sd != null) acc.over(sd.r); }
                        for (String sid : chainOf(styles, runStyle)) { StyleDef sd = styles.get(sid); if (sd != null) acc.over(sd.r); }
                        acc.over(directR);
                        runCssCache = runCss(acc);
                    }
                    if (spanCss == null || !spanCss.equals(runCssCache) || (spanLink == null ? curLink != null : !spanLink.equals(curLink))) {
                        if (spanBuf.length() > 0) appendSpan(pHtml, spanCss, spanLink, spanBuf);
                        spanBuf.setLength(0); spanCss = runCssCache; spanLink = curLink;
                    }
                    spanBuf.append(esc(p.getText()));
                }
            } else if (ev == XmlPullParser.END_TAG) {
                switch (name) {
                    case "pPr": inPPr = false; inNumPr = false; break;
                    case "numPr": inNumPr = false; break;
                    case "rPr": inRPr = false; break;
                    case "r": inRun = false; break;
                    case "instrText": inInstr = false; break;
                    case "del": inDel = false; break;
                    case "Fallback": inFallback = false; break;
                    case "hyperlink": curLink = null; break;
                    case "p": {
                        inP = false;
                        if (spanBuf.length() > 0) { appendSpan(pHtml, spanCss, spanLink, spanBuf); spanBuf.setLength(0); }
                        // 段落样式链：段落属性 + 列表挂载补全
                        PP accP = new PP();
                        accP.over(docDef.p);
                        String numIdEff = pNumId; int ilvlEff = pIlvl;
                        for (String sid : chainOf(styles, pStyle)) {
                            StyleDef sd = styles.get(sid);
                            if (sd == null) continue;
                            accP.over(sd.p);
                            if (numIdEff == null && sd.numId != null) { numIdEff = sd.numId; ilvlEff = sd.ilvl >= 0 ? sd.ilvl : 0; }
                        }
                        accP.over(directP);
                        String pCss = paraCss(accP);
                        RP baseR = new RP(); baseR.over(docDef.r);
                        for (String sid : chainOf(styles, pStyle)) { StyleDef sd = styles.get(sid); if (sd != null) baseR.over(sd.r); }
                        String content = pHtml.toString();
                        if (content.length() == 0) res.blankParas++;
                        StringBuilder blk = new StringBuilder();
                        int hl = headingLevel(pStyle, styleNames);
                        if (numIdEff != null) {
                            Map<Integer, String> fmts = numFmts.get(numIdEff);
                            String fmt = fmts != null ? fmts.get(ilvlEff) : null;
                            if (fmt == null) fmt = "bullet";
                            String marker;
                            if (fmt.equals("bullet")) marker = "&#8226;";
                            else {
                                String key = numIdEff + ":" + ilvlEff;
                                int c = counters.getOrDefault(key, 0) + 1;
                                counters.put(key, c);
                                // 更深层计数清零
                                for (int dl = ilvlEff + 1; dl <= 8; dl++) counters.remove(numIdEff + ":" + dl);
                                if (fmt.contains("lowerLetter")) marker = letter(c, false) + ".";
                                else if (fmt.contains("upperLetter")) marker = letter(c, true) + ".";
                                else if (fmt.contains("lowerRoman")) marker = roman(c).toLowerCase() + ".";
                                else if (fmt.contains("upperRoman")) marker = roman(c) + ".";
                                else marker = c + ".";
                            }
                            blk.append("<div class=\"doc-li\" style=\"").append(pCss)
                               .append("padding-left:").append(fmtPt(14 + ilvlEff * 18)).append("pt;position:relative\">")
                               .append("<span class=\"doc-marker\">").append(marker).append("</span>")
                               .append(content.length() > 0 ? content : "&nbsp;").append("</div>");
                        } else if (hl > 0) {
                            blk.append("<h").append(hl).append(" class=\"doc-h\" style=\"").append(pCss).append(runCss(baseR)).append("\">")
                               .append(content.length() > 0 ? content : "&nbsp;").append("</h").append(hl).append('>');
                        } else {
                            blk.append("<p class=\"doc-p\" style=\"").append(pCss).append("\">")
                               .append(content.length() > 0 ? content : "&nbsp;").append("</p>");
                        }
                        targets.get(targets.size() - 1).append(blk);
                        if (tblStack.isEmpty()) res.paras++;
                        break;
                    }
                    case "tc":
                        if (curRowH != null && curCellH != null) { curRowH.cells.add(curCellH); }
                        if (targets.size() > 1) targets.remove(targets.size() - 1);
                        curCellH = null;
                        break;
                    case "tr":
                        if (!tblStack.isEmpty() && curRowH != null) { if (curRowH.minHpx > 0) res.rowHRows++; tblStack.get(tblStack.size() - 1).rows.add(curRowH); }
                        curRowH = null;
                        break;
                    case "tbl": {
                        HTbl t = tblStack.remove(tblStack.size() - 1);
                        String rendered = renderTable(t);
                        targets.get(targets.size() - 1).append(rendered);
                        if (tblStack.isEmpty()) res.tables++;
                        curRowH = rowSave.remove(rowSave.size() - 1);
                        curCellH = cellSave.remove(cellSave.size() - 1);
                        break;
                    }
                    default: break;
                }
            }
            ev = p.next();
        }
        if (sectW > 0) res.pageW = Math.max(600, Math.min(1240, sectW / 15));
        if (sectML > 0) res.padL = Math.max(16, Math.min(120, sectML / 15));
        if (sectMR > 0) res.padR = Math.max(16, Math.min(120, sectMR / 15));
        if (sectMT > 0) res.padT = Math.max(16, Math.min(120, sectMT / 15));
        if (sectMB > 0) res.padB = Math.max(16, Math.min(120, sectMB / 15));
        res.html = out.toString();
        return res;
    }

    private static void appendSpan(StringBuilder pHtml, String css, String link, StringBuilder buf) {
        String inner = buf.toString();
        if (link != null) pHtml.append("<a href=\"").append(esc(link)).append("\">");
        if (css != null && !css.isEmpty()) pHtml.append("<span style=\"").append(css).append("\">").append(inner).append("</span>");
        else pHtml.append(inner);
        if (link != null) pHtml.append("</a>");
    }

    /** basedOn 链：根样式在前、防环 */
    private static List<String> chainOf(Map<String, StyleDef> styles, String styleId) {
        List<String> chain = new ArrayList<>();
        String cur = styleId;
        int guard = 0;
        while (cur != null && guard++ < 10 && !chain.contains(cur)) {
            chain.add(0, cur);
            StyleDef sd = styles.get(cur);
            cur = sd != null ? sd.basedOn : null;
        }
        return chain;
    }

    /* ================= .doc（MS-DOC 二进制）→ HTML 保版式（v0.44.0） =================
       老 .doc 不是 ZIP 而是 OLE 二进制：正文在件表（Clx/Pcdt）里，格式在 FKP 格式页里
       （CHPX 管字符、PAPX 管段落，PlcBte 索引），字体表 SttbFfn、节属性 PlcSed/SEPX。
       本引擎按结构校验在 FIB 的 rgFcLcb 里定位这些表（不写死 pair 序号，跨 Word/WPS/
       LibreOffice 生成的文件都验过），译成与 docx 路线同构的 HTML 长页：段落对齐/缩进/
       行距/间距、run 字体/字号/粗斜/下划线/颜色/高亮、表格（TDefTable 列宽）、内嵌图片
       （Data 流 PICF 抽取）。保格式近似：不承诺分页与 Word 一致；浮动图片、合并单元格、
       列表自动编号、样式表继承不还原（列表一律圆点、默认字号 11pt 兜底）。
       原文件由壳层留底（convertDocFaithful 先抄一份），导出无笔记版时原样吐回。 */

    public static JSONObject convertDocFaithful(File staged, File outHtml, File outMd, File imgDir,
                                                File origFile, String imgUrlPrefix, AtomicBoolean cancel) {
        long t0 = System.currentTimeMillis();
        JSONObject rep = new JSONObject();
        try {
            byte[] all = readAllBytes(staged);
            if (all.length < 512 || (all[0] & 0xFF) != 0xD0 || (all[1] & 0xFF) != 0xCF) {
                throw new Exception("Not an OLE .doc file");
            }
            origFile.getParentFile().mkdirs();
            copyFile(staged, origFile);
            Stats stm = new Stats();
            String md = docToMd(staged, stm);
            if (md != null && !md.trim().isEmpty()) writeUtf8(outMd, md);
            BinDoc conv = new BinDoc(new Ole(all), imgDir, imgUrlPrefix);
            String html = conv.convert();
            if (cancel != null && cancel.get()) throw new Exception("cancelled");
            if (html == null || html.trim().isEmpty()) throw new Exception("No content could be rendered from this file");
            writeUtf8(outHtml, html);
            rep.put("ok", true);
            rep.put("format", "doc");
            rep.put("mode", "doc-layout");
            rep.put("chars", md != null ? md.length() : 0);
            rep.put("paras", conv.nParas);
            rep.put("tables", conv.nTables);
            rep.put("images", conv.nImages);
            rep.put("blankParas", conv.nBlank);
            rep.put("rowHRows", conv.nRowH);
            rep.put("textboxes", 0);
            rep.put("pageW", conv.pageW);
            rep.put("padT", conv.padT); rep.put("padR", conv.padR); rep.put("padB", conv.padB); rep.put("padL", conv.padL);
            rep.put("ms", System.currentTimeMillis() - t0);
        } catch (Exception e) {
            try {
                rep.put("ok", false);
                rep.put("error", String.valueOf(e.getMessage()).substring(0, Math.min(120, String.valueOf(e.getMessage()).length())));
            } catch (Exception ignored) {}
        }
        return rep;
    }

    private static byte[] readAllBytes(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[64 * 1024]; int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        }
    }

    static class BinDoc {
        /* ---- sprm 走读 ---- */
        static class Sprm { int code; byte[] op; }
        static class SprmWalk { List<Sprm> list = new ArrayList<>(); int used; }
        private static final int[] SPRA_LEN = {1, 1, 2, 4, 2, 2, 3, -1};

        static SprmWalk walkSprms(byte[] g, int off, int len) {
            SprmWalk w = new SprmWalk();
            int i = off, n = off + len;
            while (i + 2 <= n) {
                int code = u16(g, i);
                int spra = (code >> 13) & 7;
                if (code == 0xD608) {           // sprmTDefTable：[u16 cb][cb 字节]
                    if (i + 4 > n) break;
                    int cb = u16(g, i + 2);
                    if (i + 4 + cb > n) break;
                    Sprm s = new Sprm(); s.code = code; s.op = Arrays.copyOfRange(g, i + 2, i + 4 + cb);
                    w.list.add(s); i += 4 + cb; continue;
                }
                if (code == 0xC60D) {           // sprmPChgTabs：[u8 cb][cb 字节]
                    if (i + 3 > n) break;
                    int cb = g[i + 2] & 0xFF;
                    if (i + 3 + cb > n) break;
                    Sprm s = new Sprm(); s.code = code; s.op = Arrays.copyOfRange(g, i + 2, i + 3 + cb);
                    w.list.add(s); i += 3 + cb; continue;
                }
                if (spra == 7) {
                    if (i + 3 > n) break;
                    int cb = g[i + 2] & 0xFF;
                    if (i + 3 + cb > n) break;
                    Sprm s = new Sprm(); s.code = code; s.op = Arrays.copyOfRange(g, i + 2, i + 3 + cb);
                    w.list.add(s); i += 3 + cb; continue;
                }
                int ln = SPRA_LEN[spra];
                if (i + 2 + ln > n) break;
                Sprm s = new Sprm(); s.code = code; s.op = Arrays.copyOfRange(g, i + 2, i + 2 + ln);
                w.list.add(s); i += 2 + ln;
            }
            w.used = i - off;
            return w;
        }

        /* ---- 属性模型 ---- */
        static class BPara {
            Integer jc; int dxaL, dxaR, dxaFirst;
            Integer before, after;
            int lineKind; double lineVal;       // 1=倍数 2=固定 pt 3=最小 pt
            boolean inTable; int itap; int[] tdef; boolean list;
            int rowH;
        }
        static class BChar {
            boolean bold, italic, strike, underline;
            int iss, hps = -1, ftc0 = -1, ftc1 = -1;
            String color, highlight;
            long picLoc = -1; boolean spec;
            String key() {
                return bold + "|" + italic + "|" + strike + "|" + underline + "|" + iss + "|" + hps
                        + "|" + ftc0 + "|" + ftc1 + "|" + color + "|" + highlight + "|" + picLoc;
            }
        }
        private static final String[] ICO = {null, "#000000", "#0000FF", "#00FFFF", "#00FF00", "#FF00FF",
                "#FF0000", "#FFFF00", "#FFFFFF", "#000080", "#008080", "#008000",
                "#800080", "#800000", "#808000", "#808080", "#C0C0C0"};
        private static String icoColor(int idx) { return (idx >= 0 && idx < ICO.length) ? ICO[idx] : null; }
        private static int s16(byte[] b, int o) { return (short) u16(b, o); }

        static BPara parsePara(byte[] grp) {
            BPara p = new BPara();
            Integer afterFb = null, beforeFb = null;
            for (Sprm s : walkSprms(grp, 0, grp.length).list) {
                byte[] op = s.op;
                switch (s.code) {
                    case 0x2403: case 0x2461: if (p.jc == null && op.length >= 1) p.jc = op[0] & 0xFF; break;
                    case 0x840F: p.dxaL = s16(op, 0); break;
                    case 0x840E: p.dxaR = s16(op, 0); break;
                    case 0x8411: p.dxaFirst = s16(op, 0); break;
                    case 0xA413: p.before = u16(op, 0); break;
                    case 0xA414: p.after = u16(op, 0); break;
                    case 0x4456: beforeFb = u16(op, 0); break;
                    case 0x4457: afterFb = u16(op, 0); break;
                    case 0x6412: {
                        int dya = s16(op, 0), fmult = s16(op, 2);
                        if (fmult != 0) { p.lineKind = 1; p.lineVal = (dya * fmult) / 240.0; }
                        else if (dya < 0) { p.lineKind = 2; p.lineVal = -dya / 20.0; }
                        else if (dya > 0) { p.lineKind = 3; p.lineVal = dya / 20.0; }
                        break;
                    }
                    case 0x9407: if (op.length >= 2) p.rowH = s16(op, 0); break;
                    case 0x2416: p.inTable = op.length >= 1 && op[0] != 0; break;
                    case 0x6649: p.itap = (int) u32(op, 0); break;
                    case 0xD608: {
                        if (op.length >= 3) {
                            int itc = op[2] & 0xFF;
                            int[] centers = new int[itc + 1];
                            boolean okc = itc <= 64;
                            for (int k = 0; okc && k <= itc; k++) {
                                if (3 + k * 2 + 2 <= op.length) centers[k] = s16(op, 3 + k * 2);
                                else okc = false;
                            }
                            if (okc && centers[itc] > centers[0]) p.tdef = centers;
                        }
                        break;
                    }
                    case 0x260A: case 0x460B: p.list = true; break;
                    default: break;
                }
            }
            if (p.after == null) p.after = afterFb;
            if (p.before == null) p.before = beforeFb;
            return p;
        }

        static BChar parseChar(byte[] grp) {
            BChar c = new BChar();
            int ico = -1;
            for (Sprm s : walkSprms(grp, 0, grp.length).list) {
                byte[] op = s.op;
                switch (s.code) {
                    case 0x0835: c.bold = op[0] != 0; break;
                    case 0x0836: c.italic = op[0] != 0; break;
                    case 0x0837: c.strike = op[0] != 0; break;
                    case 0x2A3E: c.underline = op[0] != 0; break;
                    case 0x2A48: c.iss = op[0] & 0xFF; break;
                    case 0x4A43: c.hps = u16(op, 0); break;
                    case 0x4A4F: c.ftc0 = u16(op, 0); break;
                    case 0x4A50: c.ftc1 = u16(op, 0); break;
                    case 0x2A42: ico = op[0] & 0xFF; break;
                    case 0x6870: {
                        long v = u32(op, 0);
                        c.color = String.format(java.util.Locale.US, "#%02x%02x%02x",
                                v & 0xFF, (v >> 8) & 0xFF, (v >> 16) & 0xFF);
                        break;
                    }
                    case 0x2A0C: c.highlight = icoColor(op[0] & 0xFF); break;
                    case 0x6A03: c.picLoc = u32(op, 0); break;
                    case 0x0855: c.spec = op[0] != 0; break;
                    default: break;
                }
            }
            if (c.color == null && ico > 0) c.color = icoColor(ico);
            return c;
        }

        /* ---- FIB / 结构定位 ---- */
        final byte[] wd, tbl, dataStream;
        final List<String> fontNames = new ArrayList<>();
        final List<int[]> pieces = new ArrayList<>();   // {cp0, cp1, fcMasked, compressed?1:0}
        final String text;
        static class Bte { int idx; int[] fcs, pns; }
        static class BParaE { int fc0, fc1, istd; BPara props; }
        static class BRunE { int fc0, fc1; BChar props; }
        final List<BParaE> papx = new ArrayList<>();
        final List<BRunE> chpx = new ArrayList<>();
        // CP 空间段落（展开后）：{cp0, cp1, propsIdx}
        final List<int[]> paraCp = new ArrayList<>();
        final List<BPara> paraProps = new ArrayList<>();
        final List<int[]> runCp = new ArrayList<>();    // {cp0, cp1, propsIdx}
        final List<BChar> runProps = new ArrayList<>();
        int pageW = 794, padT = 64, padR = 72, padB = 64, padL = 72;
        int nParas, nTables, nImages, nBlank, nRowH;
        final File imgDir; final String imgPrefix;

        BinDoc(Ole ole, File imgDir, String imgPrefix) throws Exception {
            this.imgDir = imgDir; this.imgPrefix = imgPrefix;
            wd = ole.stream("WordDocument");
            if (wd == null || wd.length < 512) throw new Exception("WordDocument stream missing");
            int flags = u16(wd, 0x0A);
            tbl = ole.stream((flags & 0x0200) != 0 ? "1Table" : "0Table");
            if (tbl == null) throw new Exception("table stream missing");
            dataStream = ole.stream("Data");
            parsePiecesAndText();
            text = buildText();
            parseFonts();
            parseFormatting();
            parseSection();
        }

        private long pairFc(int i) { return u32(wd, 154 + i * 8); }
        private long pairLcb(int i) { return u32(wd, 158 + i * 8); }

        private void parsePiecesAndText() throws Exception {
            long fcClx = u32(wd, 0x01A2), lcbClx = u32(wd, 0x01A6);
            if (fcClx + lcbClx > tbl.length || lcbClx < 5) throw new Exception("piece table not found");
            int pos = (int) fcClx, end = (int) (fcClx + lcbClx), pcdtOff = -1;
            long pcdtLen = 0;
            while (pos < end) {
                int tag = tbl[pos] & 0xFF;
                if (tag == 0x01) pos += 3 + u16(tbl, pos + 1);
                else if (tag == 0x02) { pcdtLen = u32(tbl, pos + 1); pcdtOff = pos + 5; break; }
                else break;
            }
            if (pcdtOff < 0) throw new Exception("piece table (Pcdt) not found");
            int n = (int) ((pcdtLen - 4) / 12);
            if (n <= 0) throw new Exception("no text pieces");
            for (int i = 0; i < n; i++) {
                int cp0 = (int) u32(tbl, pcdtOff + i * 4);
                int cp1 = (int) u32(tbl, pcdtOff + (i + 1) * 4);
                long fcRaw = u32(tbl, pcdtOff + (n + 1) * 4 + i * 8 + 2);
                boolean comp = (fcRaw & 0x40000000L) != 0;
                pieces.add(new int[]{cp0, cp1, (int) (fcRaw & 0x3FFFFFFFL), comp ? 1 : 0});
            }
        }

        private String buildText() throws Exception {
            java.nio.charset.Charset cp1252 = java.nio.charset.Charset.forName("windows-1252");
            StringBuilder sb = new StringBuilder();
            for (int[] pc : pieces) {
                int chars = pc[1] - pc[0];
                if (chars <= 0) continue;
                if (pc[3] == 1) {
                    int off = pc[2] / 2;
                    int len = Math.min(chars, Math.max(0, wd.length - off));
                    if (len > 0) sb.append(new String(wd, off, len, cp1252));
                } else {
                    int off = pc[2];
                    int len = Math.min(chars, Math.max(0, (wd.length - off) / 2));
                    if (len > 0) sb.append(new String(wd, off, len * 2, "UTF-16LE"));
                }
            }
            return sb.toString();
        }

        private Integer cpOfFc(int fc) {
            for (int[] pc : pieces) {
                int span = 2 * (pc[1] - pc[0]);
                if (pc[2] <= fc && fc < pc[2] + span) return pc[0] + (fc - pc[2]) / 2;
            }
            if (!pieces.isEmpty()) {
                int[] last = pieces.get(pieces.size() - 1);
                if (fc == last[2] + 2 * (last[1] - last[0])) return last[1];
            }
            return null;
        }

        private void parseFonts() {
            for (int idx = 0; idx < 108; idx++) {
                long fc = pairFc(idx), lcb = pairLcb(idx);
                if (lcb < 50 || fc + lcb > tbl.length) continue;
                int cdata = u16(tbl, (int) fc);
                if (cdata < 1 || cdata > 60) continue;
                int off = (int) fc + 4;
                int tEnd = (int) (fc + lcb);
                List<String> names = new ArrayList<>();
                boolean ok = true;
                for (int k = 0; k < cdata; k++) {
                    if (off >= tEnd) { ok = false; break; }
                    int cb = tbl[off] & 0xFF;
                    if (cb < 40 || off + 1 + cb > tEnd + 1) { ok = false; break; }
                    String nm = "";
                    try {
                        String raw = new String(tbl, off + 40, Math.max(0, Math.min(cb + 1 - 40, tEnd - (off + 40))), "UTF-16LE");
                        int z = raw.indexOf('\0');
                        nm = cleanFont(z >= 0 ? raw.substring(0, z) : raw);
                    } catch (Exception ignored) {}
                    names.add(nm);
                    off += 1 + cb;
                }
                int nonEmpty = 0;
                for (String s : names) if (!s.isEmpty()) nonEmpty++;
                if (ok && nonEmpty >= 2) { fontNames.addAll(names); return; }
            }
        }

        private static String cleanFont(String nm) {
            if (nm == null) return "";
            int semi = nm.indexOf(';'); if (semi >= 0) nm = nm.substring(0, semi);
            int us = nm.indexOf('_'); if (us >= 0) nm = nm.substring(0, us);
            return nm.trim();
        }

        private List<Bte> plcCandidates() {
            List<Bte> out = new ArrayList<>();
            for (int idx = 0; idx < 108; idx++) {
                long fc = pairFc(idx), lcb = pairLcb(idx);
                if (lcb < 12 || (lcb - 4) % 8 != 0 || fc + lcb > tbl.length) continue;
                int n = (int) ((lcb - 4) / 8);
                int[] fcs = new int[n + 1], pns = new int[n];
                boolean ok = true;
                for (int i = 0; i <= n; i++) {
                    fcs[i] = (int) u32(tbl, (int) fc + i * 4);
                    if (i > 0 && fcs[i] < fcs[i - 1]) { ok = false; break; }
                }
                if (!ok || fcs[0] < 1024) continue;
                for (int i = 0; i < n; i++) pns[i] = (int) u32(tbl, (int) fc + (n + 1) * 4 + i * 4);
                for (int pn : pns) {
                    if (pn * 512 + 512 > wd.length) { ok = false; break; }
                    int cnt = wd[pn * 512 + 511] & 0xFF;
                    if (cnt <= 0 || cnt > 110) { ok = false; break; }
                    int prev = -1;
                    for (int i = 0; i <= cnt; i++) {
                        int v = (int) u32(wd, pn * 512 + i * 4);
                        if (v < prev) { ok = false; break; }
                        prev = v;
                    }
                    if (!ok) break;
                }
                if (ok) { Bte b = new Bte(); b.idx = idx; b.fcs = fcs; b.pns = pns; out.add(b); }
            }
            return out;
        }

        private double scoreChp(Bte cand) {
            int good = 0, tot = 0;
            for (int pn : cand.pns) {
                int base = pn * 512;
                int cnt = wd[base + 511] & 0xFF;
                for (int i = 0; i < cnt; i++) {
                    tot++;
                    int rgbI = (cnt + 1) * 4 + i;
                    if (rgbI > 511) continue;
                    int o = base + (wd[base + rgbI] & 0xFF) * 2;
                    int cb = wd[o] & 0xFF;
                    if (cb == 0) { good++; continue; }
                    if (o + 1 + cb > base + 511) continue;
                    SprmWalk w = walkSprms(wd, o + 1, cb);
                    if (w.used == cb) good++;
                }
            }
            return tot > 0 ? (double) good / tot : 0;
        }

        private double scorePap(Bte cand) {
            int good = 0, tot = 0;
            for (int pn : cand.pns) {
                int base = pn * 512;
                int cnt = wd[base + 511] & 0xFF;
                for (int i = 0; i < cnt; i++) {
                    tot++;
                    int rgbI = (cnt + 1) * 4 + i * 13;
                    if (rgbI > 510) continue;
                    int o = base + (wd[base + rgbI] & 0xFF) * 2;
                    if (o + 3 > base + 510) continue;
                    int cb = wd[o] & 0xFF, glen, istd, goff;
                    if (cb == 0) { glen = 2 * (wd[o + 1] & 0xFF) - 2; istd = u16(wd, o + 2); goff = o + 4; }
                    else { glen = 2 * cb - 1; istd = u16(wd, o + 1); goff = o + 3; }
                    if (glen < 0 || istd > 1024) continue;
                    SprmWalk w = walkSprms(wd, goff, Math.min(glen, base + 512 - goff));
                    if (w.used >= glen - 2) good++;
                }
            }
            return tot > 0 ? (double) good / tot : 0;
        }

        private void parseFormatting() {
            List<Bte> cands = plcCandidates();
            Bte bestChp = null, bestPap = null;
            double bsC = 0.5, bsP = 0.5;
            for (Bte c : cands) {
                double s = scoreChp(c);
                if (s > bsC) { bsC = s; bestChp = c; }
            }
            for (Bte c : cands) {
                if (bestChp != null && c.idx == bestChp.idx) continue;
                double s = scorePap(c);
                if (s > bsP) { bsP = s; bestPap = c; }
            }
            if (bestPap == null) { // 与 chp 撞车时互让：重选 pap（允许同 pair 兜底）
                for (Bte c : cands) {
                    double s = scorePap(c);
                    if (s > bsP) { bsP = s; bestPap = c; }
                }
            }
            if (bestPap != null) {
                for (int pn : bestPap.pns) {
                    int base = pn * 512;
                    int cnt = wd[base + 511] & 0xFF;
                    int[] rgfc = new int[cnt + 1];
                    for (int i = 0; i <= cnt; i++) rgfc[i] = (int) u32(wd, base + i * 4);
                    for (int i = 0; i < cnt; i++) {
                        int rgbI = (cnt + 1) * 4 + i * 13;
                        if (rgbI > 510) break;
                        int o = base + (wd[base + rgbI] & 0xFF) * 2;
                        if (o + 3 > base + 510) continue;
                        int cb = wd[o] & 0xFF, glen, istd, goff;
                        if (cb == 0) { glen = 2 * (wd[o + 1] & 0xFF) - 2; istd = u16(wd, o + 2); goff = o + 4; }
                        else { glen = 2 * cb - 1; istd = u16(wd, o + 1); goff = o + 3; }
                        if (glen < 0) glen = 0;
                        byte[] grp = Arrays.copyOfRange(wd, goff, Math.min(goff + glen, base + 512));
                        SprmWalk w = walkSprms(grp, 0, grp.length);
                        if (grp.length - w.used > 0 && grp.length - w.used <= 3) grp = Arrays.copyOf(grp, w.used);
                        BParaE e = new BParaE();
                        e.fc0 = rgfc[i]; e.fc1 = rgfc[i + 1]; e.istd = istd; e.props = parsePara(grp);
                        papx.add(e);
                    }
                }
                papx.sort((a, b) -> Integer.compare(a.fc0, b.fc0));
            }
            if (bestChp != null) {
                for (int pn : bestChp.pns) {
                    int base = pn * 512;
                    int cnt = wd[base + 511] & 0xFF;
                    int[] rgfc = new int[cnt + 1];
                    for (int i = 0; i <= cnt; i++) rgfc[i] = (int) u32(wd, base + i * 4);
                    for (int i = 0; i < cnt; i++) {
                        int rgbI = (cnt + 1) * 4 + i;
                        if (rgbI > 511) break;
                        int o = base + (wd[base + rgbI] & 0xFF) * 2;
                        int cb = wd[o] & 0xFF;
                        byte[] grp = cb > 0 ? Arrays.copyOfRange(wd, o + 1, Math.min(o + 1 + cb, base + 512)) : new byte[0];
                        BRunE e = new BRunE();
                        e.fc0 = rgfc[i]; e.fc1 = rgfc[i + 1]; e.props = parseChar(grp);
                        chpx.add(e);
                    }
                }
                chpx.sort((a, b) -> Integer.compare(a.fc0, b.fc0));
            }
            // 展开到 CP 空间：同 props 的合并条目按内部 \r 再分段
            for (BParaE e : papx) {
                Integer a = cpOfFc(e.fc0), b = cpOfFc(e.fc1);
                if (a == null || b == null || b < a) continue;
                int pIdx = paraProps.size();
                paraProps.add(e.props);
                int start = 0;
                int segLen = b - a;
                for (int k = 0; k < segLen; k++) {
                    if (text.charAt(a + k) == '\r') {
                        paraCp.add(new int[]{a + start, a + k, pIdx});
                        start = k + 1;
                    }
                }
                if (start < segLen) paraCp.add(new int[]{a + start, b, pIdx});
            }
            nParas = paraCp.size();
            for (BRunE e : chpx) {
                Integer a = cpOfFc(e.fc0), b = cpOfFc(e.fc1);
                if (a == null || b == null) continue;
                runCp.add(new int[]{a, b, runProps.size()});
                runProps.add(e.props);
            }
        }

        private void parseSection() {
            if (pieces.isEmpty()) return;
            int totalCp = pieces.get(pieces.size() - 1)[1];
            for (int idx = 0; idx < 108; idx++) {
                long fc = pairFc(idx), lcb = pairLcb(idx);
                if (lcb < 20 || (lcb - 4) % 16 != 0 || fc + lcb > tbl.length) continue;
                int n = (int) ((lcb - 4) / 16);
                int cpsLast = (int) u32(tbl, (int) fc + n * 4);
                int cpsFirst = (int) u32(tbl, (int) fc);
                if (cpsFirst != 0 || cpsLast != totalCp) continue;
                boolean mono = true;
                for (int i = 1; i <= n; i++) {
                    if (u32(tbl, (int) fc + i * 4) < u32(tbl, (int) fc + (i - 1) * 4)) { mono = false; break; }
                }
                if (!mono) continue;
                long fcSepx = u32(tbl, (int) fc + (n + 1) * 4 + 2);
                if (fcSepx + 2 > wd.length) continue;
                int cb = u16(wd, (int) fcSepx);
                if (cb < 10 || cb > 400 || fcSepx + cb > wd.length) continue;
                java.util.Map<Integer, Integer> props = new java.util.HashMap<>();
                for (Sprm s : walkSprms(wd, (int) fcSepx + 2, cb - 2).list) {
                    if (s.op.length == 2) {
                        switch (s.code) {
                            case 0xB01F: case 0xB020: case 0xB021: case 0xB022: case 0x9023: case 0x9024:
                                props.put(s.code, u16(s.op, 0)); break;
                            default: break;
                        }
                    }
                }
                if (props.containsKey(0xB01F)) {
                    pageW = clampI(Math.round(props.get(0xB01F) / 15.0f), 600, 1240);
                    padL = clampI(Math.round(props.getOrDefault(0xB021, 1440) / 15.0f), 16, 120);
                    padR = clampI(Math.round(props.getOrDefault(0xB022, 1440) / 15.0f), 16, 120);
                    padT = clampI(Math.round(props.getOrDefault(0x9023, 1440) / 15.0f), 16, 120);
                    padB = clampI(Math.round(props.getOrDefault(0x9024, 1440) / 15.0f), 16, 120);
                    return;
                }
            }
        }

        private static int clampI(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }

        private static String fmtNum(double x) {
            String s = String.format(java.util.Locale.US, "%.2f", x);
            if (s.contains(".")) s = s.replaceAll("0+$", "").replaceAll("\\.$", "");
            return s.isEmpty() ? "0" : s;
        }

        /* ---- 图片抽取 ---- */
        private Object[] extractImage(long loc) {
            if (dataStream == null || loc + 68 > dataStream.length) return null;
            long lcb = u32(dataStream, (int) loc);
            if (lcb < 70 || loc + lcb > dataStream.length) return null;
            int base = (int) loc;
            int dxaGoal = u16(dataStream, base + 28), mx = u16(dataStream, base + 32);
            int widthTwips = (mx > 0 && dxaGoal > 0) ? dxaGoal * mx / 1000 : dxaGoal;
            int segFrom = base + 68, segTo = base + (int) lcb;
            byte[][] magics = {{(byte) 0x89, 'P', 'N', 'G'}, {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF}, {'G', 'I', 'F', '8'}};
            String[] exts = {"png", "jpg", "gif"};
            for (int m = 0; m < magics.length; m++) {
                int at = indexOf(dataStream, magics[m], segFrom, segTo);
                if (at < 0) continue;
                int end = segTo;
                if (m == 0) {
                    int j = indexOf(dataStream, new byte[]{'I', 'E', 'N', 'D'}, at, segTo);
                    if (j >= 0) end = j + 8;
                } else if (m == 1) {
                    int j = lastIndexOf(dataStream, new byte[]{(byte) 0xFF, (byte) 0xD9}, at, segTo);
                    if (j >= 0) end = j + 2;
                } else {
                    while (end > at && dataStream[end - 1] == 0) end--;
                    if (end <= at || dataStream[end - 1] != 0x3B) continue;
                }
                if (end <= at) continue;
                return new Object[]{Arrays.copyOfRange(dataStream, at, end), exts[m], widthTwips};
            }
            return null;
        }

        private static int indexOf(byte[] hay, byte[] needle, int from, int to) {
            outer:
            for (int i = from; i + needle.length <= to; i++) {
                for (int j = 0; j < needle.length; j++) if (hay[i + j] != needle[j]) continue outer;
                return i;
            }
            return -1;
        }

        private static int lastIndexOf(byte[] hay, byte[] needle, int from, int to) {
            outer:
            for (int i = to - needle.length; i >= from; i--) {
                for (int j = 0; j < needle.length; j++) if (hay[i + j] != needle[j]) continue outer;
                return i;
            }
            return -1;
        }

        /* ---- HTML 生成 ---- */
        private BChar charPropsAt(int cp) {
            for (int[] r : runCp) if (r[0] <= cp && cp < r[1]) return runProps.get(r[2]);
            return new BChar();
        }

        private String fontFamily(BChar c) {
            List<String> names = new ArrayList<>();
            int[] ftcs = {c.ftc0, c.ftc1};
            for (int ftc : ftcs) {
                if (ftc >= 0 && ftc < fontNames.size()) {
                    String nm = fontNames.get(ftc);
                    if (!nm.isEmpty() && !names.contains(nm)) names.add(nm);
                }
            }
            if (names.isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < names.size(); i++) {
                if (i > 0) sb.append(',');
                String nm = names.get(i);
                if (nm.contains(" ")) sb.append('\'').append(nm).append('\'');
                else sb.append(nm);
            }
            return sb.toString();
        }

        private String formatRun(String seg, BChar p) {
            int picAt = seg.indexOf('\u0001');
            if (picAt >= 0 && p.picLoc >= 0) {
                Object[] got = extractImage(p.picLoc);
                if (got != null) {
                    nImages++;
                    String name = "img" + nImages + "." + got[1];
                    try {
                        imgDir.mkdirs();
                        try (FileOutputStream out = new FileOutputStream(new File(imgDir, name))) {
                            out.write((byte[]) got[0]);
                        }
                    } catch (Exception ignored) {}
                    int wtw = (Integer) got[2];
                    StringBuilder sb = new StringBuilder();
                    if (picAt > 0) sb.append(formatRun(seg.substring(0, picAt), p));
                    sb.append("<img src=\"").append(imgPrefix).append(name).append("\"");
                    if (wtw > 0) sb.append(" style=\"width:").append(clampI(Math.round(wtw / 15.0f), 24, 1200)).append("px\"");
                    sb.append(" alt=\"\">");
                    if (picAt + 1 < seg.length()) sb.append(formatRun(seg.substring(picAt + 1), p));
                    return sb.toString();
                }
                seg = seg.replace("\u0001", "");
            }
            StringBuilder t = new StringBuilder();
            for (int i = 0; i < seg.length(); i++) {
                char c = seg.charAt(i);
                if (c == '\u000B') t.append("<br>");
                else if (c == '\t') t.append("    ");
                else if (c < ' ') { /* 控制字符丢弃 */ }
                else if (c == '&') t.append("&amp;");
                else if (c == '<') t.append("&lt;");
                else if (c == '>') t.append("&gt;");
                else if (c == '"') t.append("&quot;");
                else t.append(c);
            }
            if (t.length() == 0) return "";
            StringBuilder styles = new StringBuilder();
            String ff = fontFamily(p);
            if (!ff.isEmpty()) styles.append("font-family:").append(ff);
            if (p.hps >= 0) { if (styles.length() > 0) styles.append(';'); styles.append("font-size:").append(fmtNum(p.hps / 2.0)).append("pt"); }
            if (p.color != null) { if (styles.length() > 0) styles.append(';'); styles.append("color:").append(p.color); }
            if (p.highlight != null) { if (styles.length() > 0) styles.append(';'); styles.append("background-color:").append(p.highlight); }
            StringBuilder td = new StringBuilder();
            if (p.underline) td.append("underline");
            if (p.strike) { if (td.length() > 0) td.append(' '); td.append("line-through"); }
            if (td.length() > 0) { if (styles.length() > 0) styles.append(';'); styles.append("text-decoration:").append(td); }
            String inner = t.toString();
            if (p.bold) inner = "<strong>" + inner + "</strong>";
            if (p.italic) inner = "<em>" + inner + "</em>";
            if (p.iss == 1) inner = "<sup>" + inner + "</sup>";
            else if (p.iss == 2) inner = "<sub>" + inner + "</sub>";
            if (styles.length() > 0) return "<span style=\"" + styles + "\">" + inner + "</span>";
            return inner;
        }

        private String runHtml(int cp0, int cp1) {
            // 按 run 边界切分，逐段做字段过滤（\x13..\x14 指令段丢弃），相邻同格式合并
            List<Integer> bounds = new ArrayList<>();
            bounds.add(cp0); bounds.add(cp1);
            for (int[] r : runCp) {
                if (r[0] > cp0 && r[0] < cp1) bounds.add(r[0]);
                if (r[1] > cp0 && r[1] < cp1) bounds.add(r[1]);
            }
            java.util.Collections.sort(bounds);
            StringBuilder out = new StringBuilder();
            StringBuilder pending = new StringBuilder();
            BChar pendingProps = null;
            boolean inInstr = false;
            for (int bi = 0; bi + 1 < bounds.size(); bi++) {
                int a = bounds.get(bi), b = bounds.get(bi + 1);
                if (b <= a) continue;
                BChar props = charPropsAt(a);
                StringBuilder vis = new StringBuilder();
                for (int cp = a; cp < b; cp++) {
                    char c = text.charAt(cp);
                    if (c == '\u0013') { inInstr = true; continue; }
                    if (c == '\u0014' || c == '\u0015') { inInstr = false; continue; }
                    if (inInstr) continue;
                    vis.append(c);
                }
                if (vis.length() == 0) continue;
                if (pendingProps != null && pendingProps.key().equals(props.key())) {
                    pending.append(vis);
                } else {
                    if (pendingProps != null) out.append(formatRun(pending.toString(), pendingProps));
                    pending = new StringBuilder(vis);
                    pendingProps = props;
                }
            }
            if (pendingProps != null) out.append(formatRun(pending.toString(), pendingProps));
            return out.toString();
        }

        private String paraInnerHtml(int cp0, int cp1) {
            if (cp1 > cp0) {
                char last = text.charAt(cp1 - 1);
                if (last == '\r' || last == '\u0007') cp1--;
            }
            if (cp1 <= cp0) return "";
            return runHtml(cp0, cp1);
        }

        private String paraStyle(BPara pp) {
            List<String> st = new ArrayList<>();
            if (pp.jc != null) {
                if (pp.jc == 1) st.add("text-align:center");
                else if (pp.jc == 2) st.add("text-align:right");
                else if (pp.jc == 3) st.add("text-align:justify");
            }
            double ml = pp.dxaL / 20.0, mr = pp.dxaR / 20.0;
            if (pp.dxaFirst < 0) {
                double hang = -pp.dxaFirst / 20.0;
                st.add("margin-left:" + fmtNum(ml + hang) + "pt");
                st.add("text-indent:-" + fmtNum(hang) + "pt");
                if (mr != 0) st.add("margin-right:" + fmtNum(mr) + "pt");
            } else {
                if (ml != 0) st.add("margin-left:" + fmtNum(ml) + "pt");
                if (mr != 0) st.add("margin-right:" + fmtNum(mr) + "pt");
                if (pp.dxaFirst != 0) st.add("text-indent:" + fmtNum(pp.dxaFirst / 20.0) + "pt");
            }
            if (pp.before != null && pp.before != 0) st.add("margin-top:" + fmtNum(pp.before / 20.0) + "pt");
            if (pp.after != null && pp.after != 0) st.add("margin-bottom:" + fmtNum(pp.after / 20.0) + "pt");
            if (pp.lineKind == 1) st.add("line-height:" + fmtNum(Math.round(pp.lineVal * 1000) / 1000.0));
            else if (pp.lineKind == 2 || pp.lineKind == 3) st.add("line-height:" + fmtNum(pp.lineVal) + "pt");
            return String.join(";", st);
        }

        String convert() {
            StringBuilder out = new StringBuilder();
            int i = 0;
            while (i < paraCp.size()) {
                int[] pr = paraCp.get(i);
                BPara pp = paraProps.get(pr[2]);
                if (pp.inTable && pp.itap >= 1) {
                    List<List<List<int[]>>> rows = new ArrayList<>();
                    List<List<int[]>> curRow = new ArrayList<>();
                    List<int[]> curCell = new ArrayList<>();
                    List<BPara> cellProps = new ArrayList<>();   // 与 curCell 平行（取段 props 索引）
                    List<List<BPara>> rowsProps = new ArrayList<>();
                    List<BPara> curRowProps = new ArrayList<>();
                    List<Integer> rowsH = new ArrayList<>(); int curRowHv = 0;
                    int[] centers = null;
                    while (i < paraCp.size()) {
                        int[] q = paraCp.get(i);
                        BPara p2 = paraProps.get(q[2]);
                        if (p2.rowH > curRowHv) curRowHv = p2.rowH;
                        String core = text.substring(q[0], q[1]);
                        boolean isRowmark = core.equals("\u0007")
                                || (p2.tdef != null && (core.isEmpty() || core.equals("\u0007")));
                        if (isRowmark) {
                            if (p2.tdef != null) centers = p2.tdef;
                            if (!curCell.isEmpty()) { curRow.add(curCell); curRowProps.add(cellProps.get(0)); curCell = new ArrayList<>(); cellProps = new ArrayList<>(); }
                            if (!curRow.isEmpty()) { rows.add(curRow); rowsProps.add(curRowProps); rowsH.add(curRowHv); curRowHv = 0; curRow = new ArrayList<>(); curRowProps = new ArrayList<>(); }
                            i++;
                            if (i < paraCp.size()) {
                                BPara nx = paraProps.get(paraCp.get(i)[2]);
                                if (!(nx.inTable && nx.itap >= 1)) break;
                            }
                            continue;
                        }
                        if (!(p2.inTable && p2.itap >= 1)) break;
                        curCell.add(q); cellProps.add(p2);
                        if (core.endsWith("\u0007")) { curRow.add(curCell); curRowProps.add(cellProps.get(0)); curCell = new ArrayList<>(); cellProps = new ArrayList<>(); }
                        i++;
                    }
                    if (!curCell.isEmpty()) { curRow.add(curCell); curRowProps.add(cellProps.get(0)); }
                    if (!curRow.isEmpty()) { rows.add(curRow); rowsProps.add(curRowProps); rowsH.add(curRowHv); curRowHv = 0; }
                    if (!rows.isEmpty()) {
                        nTables++;
                        out.append(tableHtml(rows, rowsProps, centers, rowsH));
                    }
                    continue;
                }
                String body = paraInnerHtml(pr[0], pr[1]);
                if (body.isEmpty()) { body = "&nbsp;"; nBlank++; }
                String sty = paraStyle(pp);
                out.append("<p");
                if (pp.list) out.append(" class=\"doc-li\"");
                if (!sty.isEmpty()) out.append(" style=\"").append(sty).append('"');
                out.append('>');
                if (pp.list) out.append("<span class=\"doc-marker\">•</span>");
                out.append(body).append("</p>");
                i++;
            }
            return out.toString();
        }

        private String tableHtml(List<List<List<int[]>>> rows, List<List<BPara>> rowsProps, int[] centers, List<Integer> rowsH) {
            int ncol = 0;
            for (List<List<int[]>> r : rows) ncol = Math.max(ncol, r.size());
            double[] widths = null;
            if (centers != null && centers.length == ncol + 1) {
                int tot = centers[ncol] - centers[0];
                if (tot > 0) {
                    widths = new double[ncol];
                    for (int k = 0; k < ncol; k++) widths[k] = (centers[k + 1] - centers[k]) * 100.0 / tot;
                }
            }
            StringBuilder sb = new StringBuilder("<table class=\"doc-tbl\">");
            if (widths != null) {
                sb.append("<colgroup>");
                for (double w : widths) sb.append("<col style=\"width:").append(fmtNum(w)).append("%\">");
                sb.append("</colgroup>");
            }
            for (int ri = 0; ri < rows.size(); ri++) {
                int rhTw = ri < rowsH.size() ? rowsH.get(ri) : 0;
                if (rhTw > 0) { sb.append("<tr style=\"height:").append(Math.round(rhTw / 15.0)).append("px\">"); nRowH++; }
                else sb.append("<tr>");
                List<List<int[]>> row = rows.get(ri);
                for (int ci = 0; ci < row.size(); ci++) {
                    List<int[]> cell = row.get(ci);
                    if (cell.size() == 1) {
                        int[] q = cell.get(0);
                        String sty = paraStyle(rowsProps.get(ri).get(ci));
                        sb.append("<td");
                        if (!sty.isEmpty()) sb.append(" style=\"").append(sty).append('"');
                        String ch = paraInnerHtml(q[0], q[1]);
                        if (ch.isEmpty()) { ch = "&nbsp;"; nBlank++; }
                        sb.append('>').append(ch).append("</td>");
                    } else {
                        sb.append("<td>");
                        for (int[] q : cell) {
                            BPara cp2 = paraProps.get(q[2]);
                            String sty = paraStyle(cp2);
                            sb.append("<p");
                            if (!sty.isEmpty()) sb.append(" style=\"").append(sty).append('"');
                            String ph = paraInnerHtml(q[0], q[1]);
                            if (ph.isEmpty()) { ph = "&nbsp;"; nBlank++; }
                            sb.append('>').append(ph).append("</p>");
                        }
                        sb.append("</td>");
                    }
                }
                sb.append("</tr>");
            }
            sb.append("</table>");
            return sb.toString();
        }
    }
}
