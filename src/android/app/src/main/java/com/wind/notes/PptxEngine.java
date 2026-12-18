package com.wind.notes;

import android.graphics.Path;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * PPTX 解析引擎（v0.36.0）：把 .pptx 解析成与渲染器无关的场景模型。
 * 管线：ZipFile 随机访问各 part → 极简 DOM → 主题（色板/字体）→
 * 母版（背景图形 + txStyles）→ 版式 → 幻灯片逐页合并（占位符继承链）。
 * 场景坐标一律 EMU，渲染器负责缩放。保真边界见 CONVERTER-REQ：
 * 图表/SmartArt/OLE 跳过并计数，效果（阴影等）忽略。
 */
public class PptxEngine {

    /* ================= 场景模型 ================= */

    public static class Fill {
        public int kind = 0; // 0 无填充 1 纯色 2 渐变
        public int color = 0xFF000000;
        public float[] gPos; public int[] gCol; public float gAngleDeg = 0;
    }

    public static class Ln {
        public boolean has = false;
        public int color = 0xFF000000;
        public float wEmu = 12700;
        public String dash = null;
    }

    public static class Run {
        public String t = "";
        public float szPt = 18;
        public boolean b, i, u;
        public int color = 0xFF000000;
        public String font = null;
    }

    public static class Para {
        public List<Run> runs = new ArrayList<>();
        public int align = 0; // 0 左 1 中 2 右 3 两端
        public float lnSpcPct = -1, lnSpcPt = -1; // 行距：百分比（1.0=单倍）或磅值，二选一
        public float spcBefPt = 0, spcAftPt = 0, spcBefPct = 0, spcAftPct = 0;
        public String bullet = null; // null 无项目符号；否则符号串（如 "•" 或 "1."）
        public int bulletColor = 0;
        public boolean bulletColorSet = false;
        public float marL = 0, indent = 0; // EMU；indent 通常为负（悬挂缩进）
    }

    public static class TextBody {
        public List<Para> paras = new ArrayList<>();
        public float inL = 91440, inT = 45720, inR = 91440, inB = 45720;
        public int anchor = 0; // 0 上 1 中 2 下
        public boolean wrap = true;
        public float fontScale = 1f;
    }

    public static class Cell {
        public TextBody text;
        public Fill fill = new Fill();
        public Ln lnL = new Ln(), lnR = new Ln(), lnT = new Ln(), lnB = new Ln();
        public int spanC = 1, spanR = 1;
        public boolean mergeH = false, mergeV = false;
        public float marL = 91440, marT = 45720, marR = 91440, marB = 45720;
        public int anchor = 0;
    }

    public static class Table {
        public float[] colW;
        public float[] rowH;
        public Cell[][] cells;
        public boolean firstRow = false;
        public boolean styleDefault = false; // Office 默认表样式近似（渲染端套配色）
        public int hdrColor = 0xFF4F81BD;
    }

    public static class Sh {
        public int kind = 0; // 0 几何/文本 1 图片 2 表格 3 组（children 已变换到幻灯片坐标）
        public List<Sh> children = null;
        public float x, y, w, h, rot = 0;
        public boolean flipH = false, flipV = false;
        public String preset = "rect";
        public Map<String, Float> adj = new HashMap<>();
        public Path cust = null; public float custW = 0, custH = 0; // custGeom 本地坐标系
        public Fill fill = new Fill();
        public Ln ln = new Ln();
        public TextBody text = null;
        public byte[] img = null;
        public float crL = 0, crT = 0, crR = 0, crB = 0; // 图片裁剪（0..1）
        public Table tbl = null;
    }

    public static class Slide {
        public int bgColor = 0xFFFFFFFF;
        public byte[] bgImg = null;
        public List<Sh> shapes = new ArrayList<>();
    }

    /* ================= 极简 DOM ================= */

    static class X {
        String name;
        Map<String, String> at = new LinkedHashMap<>();
        List<X> ch = new ArrayList<>();
        String text = null;
        X kid(String n) { for (X c : ch) if (c.name.equals(n)) return c; return null; }
        List<X> kids(String n) { List<X> r = new ArrayList<>(); for (X c : ch) if (c.name.equals(n)) r.add(c); return r; }
        String a(String n) { return at.get(n); }
        String a(String n, String def) { String v = at.get(n); return v == null ? def : v; }
        int ai(String n, int def) { try { return Integer.parseInt(at.get(n)); } catch (Exception e) { return def; } }
        long al(String n, long def) { try { return Long.parseLong(at.get(n)); } catch (Exception e) { return def; } }
    }

    static X parseXml(InputStream in) throws Exception {
        XmlPullParserFactory f = XmlPullParserFactory.newInstance();
        f.setNamespaceAware(true);
        XmlPullParser p = f.newPullParser();
        p.setInput(in, "UTF-8");
        X root = null;
        java.util.Deque<X> stack = new java.util.ArrayDeque<>();
        int ev = p.getEventType();
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG) {
                X x = new X(); x.name = p.getName();
                for (int i = 0; i < p.getAttributeCount(); i++) x.at.put(p.getAttributeName(i), p.getAttributeValue(i));
                if (!stack.isEmpty()) stack.peek().ch.add(x); else root = x;
                stack.push(x);
            } else if (ev == XmlPullParser.TEXT) {
                if (!stack.isEmpty()) {
                    String t = p.getText();
                    X top = stack.peek();
                    if (t != null) top.text = top.text == null ? t : top.text + t;
                }
            } else if (ev == XmlPullParser.END_TAG) {
                if (!stack.isEmpty()) stack.pop();
            }
            ev = p.next();
        }
        return root;
    }

    /* ================= 包结构 ================= */

    private final ZipFile zip;
    public int slideW = 12192000, slideH = 6858000; // EMU，默认 16:9
    public final List<String> slideParts = new ArrayList<>();
    public int phGeomInherited = 0; // 诊断（v0.39.0）：几何靠版式/母版继承补齐的幻灯片占位符数
    public final Map<String, Integer> skipped = new LinkedHashMap<>();
    public final List<String> notes = new ArrayList<>();

    private Theme theme = new Theme();
    private MasterInfo master;
    private final Map<String, LayoutInfo> layouts = new HashMap<>();
    private String masterPart;

    static class Theme {
        Map<String, Integer> scheme = new HashMap<>(); // dk1/lt1/accent1.. → ARGB（未应用变换）
        String majorFont = null, minorFont = null, majorEa = null, minorEa = null;
    }

    static class MasterInfo {
        String themePart;
        List<Sh> shapes = new ArrayList<>();
        Map<String, Sh> phByKey = new HashMap<>();
        Map<String, Sh> rawPh = new HashMap<>(); // 原始占位符节点（供几何/样式回退）
        Map<String, X> rawPhX = new HashMap<>();
        int bgColor = 0xFFFFFFFF;
        byte[] bgImg = null;
        TxStyles tx = new TxStyles();
    }

    static class LayoutInfo {
        String name = "";
        List<Sh> shapes = new ArrayList<>();
        Map<String, X> rawPhX = new HashMap<>();
        boolean bgSet = false;
        int bgColor = 0xFFFFFFFF;
        byte[] bgImg = null;
    }

    /** 文本样式层（一层 = 一个可空字段袋，逐层覆盖） */
    static class Bag {
        Float sz; Boolean b, i, u; Integer color; String font;
        Integer align; Float lnSpcPct, lnSpcPt, spcBefPt, spcAftPt, spcBefPct, spcAftPct;
        String buChar; Boolean buNone; String buAutoNum; Integer buColor; Float buSzPct;
        void over(Bag o) {
            if (o == null) return;
            if (o.sz != null) sz = o.sz;
            if (o.b != null) b = o.b;
            if (o.i != null) i = o.i;
            if (o.u != null) u = o.u;
            if (o.color != null) color = o.color;
            if (o.font != null) font = o.font;
            if (o.align != null) align = o.align;
            if (o.lnSpcPct != null) lnSpcPct = o.lnSpcPct;
            if (o.lnSpcPt != null) lnSpcPt = o.lnSpcPt;
            if (o.spcBefPt != null) spcBefPt = o.spcBefPt;
            if (o.spcAftPt != null) spcAftPt = o.spcAftPt;
            if (o.spcBefPct != null) spcBefPct = o.spcBefPct;
            if (o.spcAftPct != null) spcAftPct = o.spcAftPct;
            if (o.buChar != null) buChar = o.buChar;
            if (o.buNone != null) buNone = o.buNone;
            if (o.buAutoNum != null) buAutoNum = o.buAutoNum;
            if (o.buColor != null) buColor = o.buColor;
            if (o.buSzPct != null) buSzPct = o.buSzPct;
        }
    }

    static class TxStyles {
        // style 名（title/body/other）→ level（1..9）→ Bag
        Map<String, Map<Integer, Bag>> byStyle = new HashMap<>();
        Bag get(String style, int lvl) {
            Map<Integer, Bag> m = byStyle.get(style);
            if (m == null) return null;
            Bag b = m.get(lvl);
            return b != null ? b : m.get(1);
        }
    }

    /** 一个 part 的解析上下文 */
    class PC {
        String part;
        Map<String, String> rels = new HashMap<>();
        X root;
    }

    public PptxEngine(File file) throws Exception {
        zip = new ZipFile(file);
    }

    public void close() { try { zip.close(); } catch (Exception ignored) {} }

    void skip(String what) {
        Integer n = skipped.get(what);
        skipped.put(what, n == null ? 1 : n + 1);
    }

    private X readPart(String part) throws Exception {
        ZipEntry e = zip.getEntry(part);
        if (e == null) return null;
        InputStream in = zip.getInputStream(e);
        try { return parseXml(in); } finally { in.close(); }
    }

    private byte[] readBytes(String part) {
        try {
            ZipEntry e = zip.getEntry(part);
            if (e == null) return null;
            InputStream in = zip.getInputStream(e);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[65536]; int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            return bos.toByteArray();
        } catch (Exception e) { return null; }
    }

    private static String dirOf(String part) {
        int i = part.lastIndexOf('/');
        return i < 0 ? "" : part.substring(0, i + 1);
    }

    private static String normalize(String path) {
        java.util.Deque<String> st = new java.util.ArrayDeque<>();
        for (String seg : path.split("/")) {
            if (seg.isEmpty() || seg.equals(".")) continue;
            if (seg.equals("..")) { if (!st.isEmpty()) st.pollLast(); }
            else st.addLast(seg);
        }
        StringBuilder sb = new StringBuilder();
        for (String s : st) { if (sb.length() > 0) sb.append('/'); sb.append(s); }
        return sb.toString();
    }

    private Map<String, String> readRels(String part) throws Exception {
        Map<String, String> map = new HashMap<>();
        String rp = dirOf(part) + "_rels/" + part.substring(part.lastIndexOf('/') + 1) + ".rels";
        X root = readPart(rp);
        if (root == null) return map;
        for (X rel : root.kids("Relationship")) {
            String id = rel.a("Id"), target = rel.a("Target");
            if (id == null || target == null) continue;
            if (target.startsWith("/")) map.put(id, target.substring(1));
            else map.put(id, normalize(dirOf(part) + target));
        }
        return map;
    }

    private PC loadPC(String part) throws Exception {
        PC pc = new PC();
        pc.part = part;
        pc.root = readPart(part);
        pc.rels = readRels(part);
        return pc;
    }

    /* ================= 主题与颜色 ================= */

    private Map<String, String> clrMap = new HashMap<>();

    private void parseTheme(String part) {
        try {
            X root = readPart(part);
            if (root == null) return;
            X els = root.kid("themeElements");
            if (els == null) return;
            X cs = els.kid("clrScheme");
            if (cs != null) for (X c : cs.ch) {
                Integer col = readColorValue(c);
                if (col != null) theme.scheme.put(c.name, col);
            }
            X fs = els.kid("fontScheme");
            if (fs != null) {
                X mj = fs.kid("majorFont"), mn = fs.kid("minorFont");
                if (mj != null) {
                    X l = mj.kid("latin"); if (l != null) theme.majorFont = l.a("typeface");
                    X e = mj.kid("ea"); if (e != null) theme.majorEa = e.a("typeface");
                }
                if (mn != null) {
                    X l = mn.kid("latin"); if (l != null) theme.minorFont = l.a("typeface");
                    X e = mn.kid("ea"); if (e != null) theme.minorEa = e.a("typeface");
                }
            }
        } catch (Exception e) { notes.add("theme parse failed: " + e.getMessage()); }
    }

    /** 读一个颜色持有元素（srgbClr/sysClr/schemeClr 之一）为基础 ARGB（未应用子变换） */
    private Integer readColorValue(X holder) {
        if (holder == null || holder.ch.isEmpty()) return null;
        X c = holder.ch.get(0);
        if (c.name.equals("srgbClr")) {
            try { return 0xFF000000 | (int) Long.parseLong(c.a("val", "000000"), 16); }
            catch (Exception e) { return 0xFF000000; }
        }
        if (c.name.equals("sysClr")) {
            String last = c.a("lastClr");
            if (last != null) try { return 0xFF000000 | (int) Long.parseLong(last, 16); } catch (Exception ignored) {}
            return 0xFF000000;
        }
        if (c.name.equals("schemeClr")) {
            String v = c.a("val", "dk1");
            String mapped = clrMap.get(v);
            Integer col = theme.scheme.get(mapped != null ? mapped : v);
            return col != null ? col : 0xFF000000;
        }
        return null;
    }

    /** 完整颜色解析：基础色 + 子变换（tint/shade/lumMod/lumOff/alpha），按出现顺序应用 */
    Integer resolveColor(X holder) {
        if (holder == null) return null;
        Integer base = readColorValue(holder);
        if (base == null || holder.ch.isEmpty()) return base;
        X c = holder.ch.get(0);
        int argb = base;
        for (X t : c.ch) {
            int v = t.ai("val", Integer.MIN_VALUE);
            if (v == Integer.MIN_VALUE) continue;
            float f = v / 100000f;
            int a = (argb >>> 24) & 0xFF, r = (argb >> 16) & 0xFF, g = (argb >> 8) & 0xFF, b = argb & 0xFF;
            switch (t.name) {
                case "alpha": a = Math.max(0, Math.min(255, Math.round(255 * f))); break;
                case "tint": r = Math.round(r * f + 255 * (1 - f)); g = Math.round(g * f + 255 * (1 - f)); b = Math.round(b * f + 255 * (1 - f)); break;
                case "shade": r = Math.round(r * f); g = Math.round(g * f); b = Math.round(b * f); break;
                case "lumMod": case "lumOff": {
                    float[] hsl = rgbToHsl(r, g, b);
                    float L = hsl[2];
                    if (t.name.equals("lumMod")) L = L * f; else L = L + f;
                    int[] rgb = hslToRgb(hsl[0], hsl[1], Math.max(0, Math.min(1, L)));
                    r = rgb[0]; g = rgb[1]; b = rgb[2];
                    break;
                }
                default: break;
            }
            argb = (a << 24) | (r << 16) | (g << 8) | b;
        }
        return argb;
    }

    static float[] rgbToHsl(int r, int g, int b) {
        float rf = r / 255f, gf = g / 255f, bf = b / 255f;
        float mx = Math.max(rf, Math.max(gf, bf)), mn = Math.min(rf, Math.min(gf, bf));
        float h = 0, s = 0, l = (mx + mn) / 2f;
        if (mx != mn) {
            float d = mx - mn;
            s = l > 0.5f ? d / (2f - mx - mn) : d / (mx + mn);
            if (mx == rf) h = (gf - bf) / d + (gf < bf ? 6 : 0);
            else if (mx == gf) h = (bf - rf) / d + 2;
            else h = (rf - gf) / d + 4;
            h /= 6f;
        }
        return new float[]{h, s, l};
    }

    static int[] hslToRgb(float h, float s, float l) {
        float r, g, b;
        if (s == 0) { r = g = b = l; }
        else {
            float q = l < 0.5f ? l * (1 + s) : l + s - l * s;
            float p = 2 * l - q;
            r = hue2rgb(p, q, h + 1f / 3f); g = hue2rgb(p, q, h); b = hue2rgb(p, q, h - 1f / 3f);
        }
        return new int[]{Math.round(r * 255), Math.round(g * 255), Math.round(b * 255)};
    }

    private static float hue2rgb(float p, float q, float t) {
        if (t < 0) t += 1; if (t > 1) t -= 1;
        if (t < 1f / 6f) return p + (q - p) * 6 * t;
        if (t < 1f / 2f) return q;
        if (t < 2f / 3f) return p + (q - p) * (2f / 3f - t) * 6;
        return p;
    }

    /* ================= 填充与线条 ================= */

    Fill parseFill(X parent) {
        Fill f = new Fill();
        if (parent == null) return f;
        if (parent.kid("noFill") != null) { f.kind = 0; return f; }
        X solid = parent.kid("solidFill");
        if (solid != null) {
            Integer c = resolveColor(solid);
            f.kind = 1; f.color = c != null ? c : 0xFF000000;
            return f;
        }
        X grad = parent.kid("gradFill");
        if (grad != null) {
            X gsLst = grad.kid("gsLst");
            X lin = grad.kid("lin");
            if (gsLst != null) {
                List<X> stops = gsLst.kids("gs");
                f.gPos = new float[stops.size()]; f.gCol = new int[stops.size()];
                for (int k = 0; k < stops.size(); k++) {
                    f.gPos[k] = stops.get(k).ai("pos", 0) / 100000f;
                    Integer c = resolveColor(stops.get(k));
                    f.gCol[k] = c != null ? c : 0xFF000000;
                }
                f.kind = 2;
                if (lin != null) f.gAngleDeg = lin.al("ang", 0) / 60000f;
                return f;
            }
        }
        if (parent.kid("blipFill") != null) skip("fill:image");
        if (parent.kid("pattFill") != null) skip("fill:pattern");
        if (parent.kid("grpFill") != null) skip("fill:group");
        return f;
    }

    Ln parseLn(X lnX) {
        Ln ln = new Ln();
        if (lnX == null) return ln;
        ln.wEmu = lnX.al("w", 12700);
        X solid = lnX.kid("solidFill");
        if (solid != null) {
            Integer c = resolveColor(solid);
            ln.has = true; ln.color = c != null ? c : 0xFF000000;
        }
        if (lnX.kid("noFill") != null) ln.has = false;
        X dash = lnX.kid("prstDash");
        if (dash != null) ln.dash = dash.a("val");
        return ln;
    }

    /* ================= 打开包：presentation / 母版 / 版式 ================= */

    public void open() throws Exception {
        PC pres = loadPC("ppt/presentation.xml");
        if (pres.root == null) throw new Exception("presentation.xml missing (not a pptx?)");
        X sz = pres.root.kid("sldSz");
        if (sz != null) { slideW = sz.ai("cx", slideW); slideH = sz.ai("cy", slideH); }
        // 幻灯片顺序
        X idLst = pres.root.kid("sldIdLst");
        if (idLst != null) for (X id : idLst.kids("sldId")) {
            String rid = id.a("id");
            String part = pres.rels.get(rid);
            if (part != null) slideParts.add(part);
        }
        if (slideParts.isEmpty()) throw new Exception("no slides found");
        // 母版
        X mLst = pres.root.kid("sldMasterIdLst");
        String mRid = mLst != null && mLst.kid("sldMasterId") != null ? mLst.kid("sldMasterId").a("id") : null;
        masterPart = mRid != null ? pres.rels.get(mRid) : null;
        if (masterPart == null) { // 兜底：约定路径
            masterPart = "ppt/slideMasters/slideMaster1.xml";
        }
        loadMaster(masterPart);
    }

    private void loadMaster(String part) throws Exception {
        master = new MasterInfo();
        PC pc = loadPC(part);
        if (pc.root == null) return;
        // 主题：母版 rels 里 type 含 theme 的目标——rels 解析丢了 Type，改走约定（theme/theme1.xml 多数情况）+ 扫描
        for (Map.Entry<String, String> e : pc.rels.entrySet()) {
            if (e.getValue().contains("/theme/") || e.getValue().endsWith("theme1.xml")) master.themePart = e.getValue();
        }
        if (master.themePart == null) master.themePart = "ppt/theme/theme1.xml";
        parseTheme(master.themePart);
        // clrMap
        X cm = pc.root.kid("clrMap");
        if (cm != null) for (Map.Entry<String, String> e : cm.at.entrySet()) clrMap.put(e.getKey(), e.getValue());
        if (!clrMap.containsKey("bg1")) { clrMap.put("bg1", "lt1"); clrMap.put("tx1", "dk1"); clrMap.put("bg2", "lt2"); clrMap.put("tx2", "dk2"); }
        X masterBg = pc.root.kid("bg");
        if (masterBg != null) { int[] c = new int[1]; byte[] im = parseBg(masterBg, pc, c); master.bgColor = c[0]; master.bgImg = im; }
        // txStyles
        X tx = pc.root.kid("txStyles");
        if (tx != null) {
            parseTxStyle(tx.kid("titleStyle"), "title");
            parseTxStyle(tx.kid("bodyStyle"), "body");
            parseTxStyle(tx.kid("otherStyle"), "other");
        }
        // 母版图形
        X cSld = pc.root.kid("cSld");
        X spTree = cSld != null ? cSld.kid("spTree") : null;
        if (spTree != null) {
            for (X child : spTree.ch) {
                if (child.name.equals("nvGrpSpPr") || child.name.equals("grpSpPr")) continue;
                String phKey = phKeyOf(child);
                if (phKey != null) { master.rawPhX.put(phKey, child); continue; }
                Sh sh = parseShape(child, pc, null, null, null, null, false);
                if (sh != null) master.shapes.add(sh);
            }
        }
        // 版式
        for (Map.Entry<String, String> e : pc.rels.entrySet()) {
            String target = e.getValue();
            if (target.contains("/slideLayouts/")) loadLayout(target);
        }
    }

    private void parseTxStyle(X styleX, String name) {
        if (styleX == null) return;
        Map<Integer, Bag> m = new HashMap<>();
        for (int lvl = 1; lvl <= 9; lvl++) {
            X pPr = styleX.kid("lvl" + lvl + "pPr");
            if (pPr != null) m.put(lvl, bagFromPPr(pPr, true));
        }
        master.tx.byStyle.put(name, m);
    }

    private void loadLayout(String part) {
        try {
            PC pc = loadPC(part);
            if (pc.root == null) return;
            LayoutInfo li = new LayoutInfo();
            X cSld = pc.root.kid("cSld");
            if (cSld != null) li.name = cSld.a("name", "");
            X layoutBg = pc.root.kid("bg");
            if (layoutBg != null) { int[] c = new int[1]; byte[] im = parseBg(layoutBg, pc, c); li.bgSet = true; li.bgColor = c[0]; li.bgImg = im; }
            X spTree = cSld != null ? cSld.kid("spTree") : null;
            if (spTree != null) for (X child : spTree.ch) {
                if (child.name.equals("nvGrpSpPr") || child.name.equals("grpSpPr")) continue;
                String phKey = phKeyOf(child);
                if (phKey != null) { li.rawPhX.put(phKey, child); continue; }
                Sh sh = parseShape(child, pc, null, null, null, null, false);
                if (sh != null) li.shapes.add(sh);
            }
            layouts.put(part, li);
        } catch (Exception e) { notes.add("layout parse failed: " + part); }
    }

    /** 返回形状的占位符键（type|idx），非占位符返回 null */
    static String phKeyOf(X shapeX) {
        if (shapeX == null || !shapeX.name.equals("sp")) return null;
        X nv = shapeX.kid("nvSpPr");
        if (nv == null) return null;
        // OOXML 规范：<p:ph> 挂在 <p:nvPr> 下（旧实现误找 cNvSpPr，导致全部占位符识别失效，v0.39.0 修）
        X nvPr = nv.kid("nvPr");
        X ph = nvPr != null ? nvPr.kid("ph") : null;
        if (ph == null) { X cNv = nv.kid("cNvSpPr"); if (cNv != null) ph = cNv.kid("ph"); }
        if (ph == null) return null;
        String type = ph.a("type", "body");
        if (type.equals("ctrTitle")) type = "title";
        return type + "|" + ph.a("idx", "0");
    }

    static String phTypeOf(X shapeX) {
        String k = phKeyOf(shapeX);
        return k == null ? null : k.substring(0, k.indexOf('|'));
    }

    /* ================= 文本样式袋 ================= */

    Bag bagFromRPr(X rPr) {
        Bag b = new Bag();
        if (rPr == null) return b;
        if (rPr.a("sz") != null) b.sz = rPr.ai("sz", 0) / 100f;
        if (rPr.a("b") != null) b.b = "1".equals(rPr.a("b"));
        if (rPr.a("i") != null) b.i = "1".equals(rPr.a("i"));
        if (rPr.a("u") != null) b.u = !"none".equals(rPr.a("u"));
        X solid = rPr.kid("solidFill");
        if (solid != null) b.color = resolveColor(solid);
        X latin = rPr.kid("latin");
        if (latin != null && latin.a("typeface") != null) b.font = latin.a("typeface");
        return b;
    }

    Bag bagFromPPr(X pPr, boolean withDefRPr) {
        Bag b = new Bag();
        if (pPr == null) return b;
        String algn = pPr.a("algn");
        if (algn != null) b.align = algn.equals("ctr") ? 1 : algn.equals("r") ? 2 : algn.equals("just") ? 3 : 0;
        X lnSpc = pPr.kid("lnSpc");
        if (lnSpc != null) {
            X pct = lnSpc.kid("spcPct"); X pts = lnSpc.kid("spcPts");
            if (pct != null) b.lnSpcPct = pct.ai("val", 100000) / 100000f;
            if (pts != null) b.lnSpcPt = pts.ai("val", 0) / 100f;
        }
        X sb = pPr.kid("spcBef");
        if (sb != null) {
            X pct = sb.kid("spcPct"); X pts = sb.kid("spcPts");
            if (pct != null) b.spcBefPct = pct.ai("val", 0) / 100000f;
            if (pts != null) b.spcBefPt = pts.ai("val", 0) / 100f;
        }
        X sa = pPr.kid("spcAft");
        if (sa != null) {
            X pct = sa.kid("spcPct"); X pts = sa.kid("spcPts");
            if (pct != null) b.spcAftPct = pct.ai("val", 0) / 100000f;
            if (pts != null) b.spcAftPt = pts.ai("val", 0) / 100f;
        }
        if (pPr.kid("buNone") != null) b.buNone = true;
        X buChar = pPr.kid("buChar");
        if (buChar != null && buChar.a("char") != null) { b.buChar = buChar.a("char"); b.buNone = false; }
        X buAuto = pPr.kid("buAutoNum");
        if (buAuto != null) { b.buAutoNum = buAuto.a("type", "arabicPeriod"); b.buNone = false; }
        X buClr = pPr.kid("buClr");
        if (buClr != null) b.buColor = resolveColor(buClr);
        X buSz = pPr.kid("buSzPct");
        if (buSz != null) b.buSzPct = buSz.ai("val", 100000) / 100000f;
        if (withDefRPr) {
            X def = pPr.kid("defRPr");
            if (def != null) b.over(bagFromRPr(def));
        }
        return b;
    }

    private String resolveFontName(String f) {
        if (f == null) return null;
        switch (f) {
            case "+mj-lt": return theme.majorFont;
            case "+mn-lt": return theme.minorFont;
            case "+mj-ea": return theme.majorEa != null ? theme.majorEa : theme.majorFont;
            case "+mn-ea": return theme.minorEa != null ? theme.minorEa : theme.minorFont;
            default: return f;
        }
    }

    private static boolean hasCjk(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x2E80 && c <= 0x9FFF || c >= 0xF900 && c <= 0xFAFF) return true;
        }
        return false;
    }

    String autoNumText(String type, int n) {
        if (type == null) type = "arabicPeriod";
        switch (type) {
            case "arabicParenR": return n + ")";
            case "arabicPlain": return String.valueOf(n);
            case "arabicParenB": return "(" + n + ")";
            case "alphaLcPeriod": return (char) ('a' + (n - 1) % 26) + ".";
            case "alphaUcPeriod": return (char) ('A' + (n - 1) % 26) + ".";
            case "alphaLcParenR": return (char) ('a' + (n - 1) % 26) + ")";
            case "alphaUcParenR": return (char) ('A' + (n - 1) % 26) + ")";
            default: return n + ".";
        }
    }

    /** 解析 txBody：baseByLvl 是调用方给的继承层（按 level），形状自身 lstStyle 与段落/游程层依次覆盖 */
    TextBody parseTextBody(X tx, Map<Integer, Bag> baseByLvl, boolean isBodyPh) {
        if (tx == null) return null;
        TextBody tb = new TextBody();
        X bodyPr = tx.kid("bodyPr");
        float fontScale = 1f;
        if (bodyPr != null) {
            tb.inL = bodyPr.al("lIns", 91440); tb.inR = bodyPr.al("rIns", 91440);
            tb.inT = bodyPr.al("tIns", 45720); tb.inB = bodyPr.al("bIns", 45720);
            String anchor = bodyPr.a("anchor", "t");
            tb.anchor = anchor.equals("ctr") ? 1 : anchor.equals("b") ? 2 : 0;
            tb.wrap = !"none".equals(bodyPr.a("wrap"));
            String vert = bodyPr.a("vert");
            if (vert != null && !vert.equals("horz")) skip("text:vertical");
            X naf = bodyPr.kid("normAutofit");
            if (naf != null) fontScale = naf.ai("fontScale", 100000) / 100000f;
        }
        tb.fontScale = fontScale;
        Map<Integer, Bag> lst = new HashMap<>();
        X lstStyle = tx.kid("lstStyle");
        if (lstStyle != null) for (int lvl = 1; lvl <= 9; lvl++) {
            X pPr = lstStyle.kid("lvl" + lvl + "pPr");
            if (pPr != null) lst.put(lvl, bagFromPPr(pPr, true));
        }
        int[] autoCounters = new int[10];
        boolean anyText = false;
        for (X p : tx.kids("p")) {
            X pPr = p.kid("pPr");
            int lvl = (pPr != null ? pPr.ai("lvl", 0) : 0) + 1;
            Bag merged = new Bag();
            if (baseByLvl != null && baseByLvl.get(lvl) != null) merged.over(baseByLvl.get(lvl));
            if (lst.get(lvl) != null) merged.over(lst.get(lvl));
            Bag pBag = bagFromPPr(pPr, true);
            merged.over(pBag);
            Para para = new Para();
            para.align = merged.align != null ? merged.align : 0;
            para.lnSpcPct = merged.lnSpcPct != null ? merged.lnSpcPct : -1;
            para.lnSpcPt = merged.lnSpcPt != null ? merged.lnSpcPt : -1;
            para.spcBefPt = merged.spcBefPt != null ? merged.spcBefPt : 0;
            para.spcAftPt = merged.spcAftPt != null ? merged.spcAftPt : 0;
            para.spcBefPct = merged.spcBefPct != null ? merged.spcBefPct : 0;
            para.spcAftPct = merged.spcAftPct != null ? merged.spcAftPct : 0;
            para.marL = pPr != null ? pPr.al("marL", (lvl - 1) * 228600L) : (lvl - 1) * 228600L;
            para.indent = pPr != null ? pPr.al("indent", 0) : 0;
            // 项目符号
            if (merged.buNone != null && merged.buNone) {
                para.bullet = null;
            } else if (merged.buChar != null) {
                para.bullet = merged.buChar;
            } else if (merged.buAutoNum != null) {
                autoCounters[lvl]++;
                for (int k = lvl + 1; k < 10; k++) autoCounters[k] = 0;
                para.bullet = autoNumText(merged.buAutoNum, autoCounters[lvl]);
            } else if (isBodyPh) {
                para.bullet = "•";
            }
            if (para.bullet != null) {
                if (merged.buColor != null) { para.bulletColor = merged.buColor; para.bulletColorSet = true; }
                if (para.indent == 0) para.indent = -228600;
            }
            for (X node : p.ch) {
                if (node.name.equals("r") || node.name.equals("fld")) {
                    X rPr = node.kid("rPr");
                    Bag rb = new Bag();
                    rb.over(merged);
                    rb.over(bagFromRPr(rPr));
                    X t = node.kid("t");
                    String txt = t != null && t.text != null ? t.text : "";
                    Run run = new Run();
                    run.t = txt;
                    run.szPt = (rb.sz != null ? rb.sz : 18f) * fontScale;
                    run.b = rb.b != null && rb.b;
                    run.i = rb.i != null && rb.i;
                    run.u = rb.u != null && rb.u;
                    run.color = rb.color != null ? rb.color : 0xFF000000;
                    String font = rb.font;
                    if (rPr != null) {
                        X ea = rPr.kid("ea");
                        if (ea != null && ea.a("typeface") != null && hasCjk(txt)) font = ea.a("typeface");
                    }
                    run.font = resolveFontName(font);
                    if (!txt.isEmpty()) anyText = true;
                    para.runs.add(run);
                } else if (node.name.equals("br")) {
                    Run brRun = new Run();
                    brRun.t = "\n";
                    brRun.szPt = (merged.sz != null ? merged.sz : 18f) * fontScale;
                    para.runs.add(brRun);
                }
            }
            tb.paras.add(para);
        }
        return anyText || !tb.paras.isEmpty() ? tb : tb;
    }

    /** 从原始形状节点提取 lstStyle 层（占位符继承用） */
    Map<Integer, Bag> lstBagsOf(X shapeX) {
        Map<Integer, Bag> m = new HashMap<>();
        if (shapeX == null) return m;
        X tx = shapeX.kid("txBody");
        if (tx == null) return m;
        X lstStyle = tx.kid("lstStyle");
        if (lstStyle == null) return m;
        for (int lvl = 1; lvl <= 9; lvl++) {
            X pPr = lstStyle.kid("lvl" + lvl + "pPr");
            if (pPr != null) m.put(lvl, bagFromPPr(pPr, true));
        }
        return m;
    }

    /** 合并多层 level→Bag（后层覆盖先层），返回新表 */
    static Map<Integer, Bag> mergeLvlBags(List<Map<Integer, Bag>> layers) {
        Map<Integer, Bag> out = new HashMap<>();
        for (Map<Integer, Bag> layer : layers) {
            if (layer == null) continue;
            for (Map.Entry<Integer, Bag> e : layer.entrySet()) {
                Bag cur = out.get(e.getKey());
                if (cur == null) { cur = new Bag(); out.put(e.getKey(), cur); }
                cur.over(e.getValue());
            }
        }
        return out;
    }

    /** 母版 txStyles 按占位符类型取一整套 level 表 */
    Map<Integer, Bag> txStyleBags(String phType) {
        String style = "other";
        if ("title".equals(phType) || "ctrTitle".equals(phType)) style = "title";
        else if ("body".equals(phType) || "subTitle".equals(phType)) style = "body";
        Map<Integer, Bag> m = master != null ? master.tx.byStyle.get(style) : null;
        return m != null ? m : new HashMap<>();
    }

    /* ================= 背景 ================= */

    /** 解析 p:bg → outColor[0] 写颜色；返回背景图字节（无图为 null） */
    byte[] parseBg(X bg, PC pc, int[] outColor) {
        outColor[0] = 0xFFFFFFFF;
        if (bg == null) return null;
        X bgPr = bg.kid("bgPr");
        if (bgPr != null) {
            X solid = bgPr.kid("solidFill");
            if (solid != null) { Integer c = resolveColor(solid); if (c != null) outColor[0] = c; return null; }
            X blip = bgPr.kid("blipFill");
            if (blip != null) {
                X b = blip.kid("blip");
                String rid = b != null ? b.a("embed") : null;
                String part = rid != null ? pc.rels.get(rid) : null;
                if (part != null) return readBytes(part);
            }
            X grad = bgPr.kid("gradFill");
            if (grad != null) {
                Fill f = parseFill(bgPr);
                if (f.kind == 2 && f.gCol != null && f.gCol.length > 0) outColor[0] = f.gCol[0];
                else if (f.kind == 1) outColor[0] = f.color;
                return null;
            }
            return null;
        }
        X bgRef = bg.kid("bgRef");
        if (bgRef != null) {
            Integer c = resolveColor(bgRef);
            if (c != null) outColor[0] = c;
        }
        return null;
    }

    /* ================= 形状解析 ================= */

    int curSlideNo = 1;

    /** xfrm → {x, y, w, h, rotDeg, flipH, flipV}；无 xfrm 返回 null */
    static float[] xfrmOf(X holder) {
        if (holder == null) return null;
        X xfrm = holder.kid("xfrm");
        if (xfrm == null) return null;
        X off = xfrm.kid("off"), ext = xfrm.kid("ext");
        float[] r = new float[7];
        r[0] = off != null ? off.al("x", 0) : 0;
        r[1] = off != null ? off.al("y", 0) : 0;
        r[2] = ext != null ? ext.al("cx", 0) : 0;
        r[3] = ext != null ? ext.al("cy", 0) : 0;
        r[4] = xfrm.ai("rot", 0) / 60000f;
        r[5] = "1".equals(xfrm.a("flipH")) ? 1 : 0;
        r[6] = "1".equals(xfrm.a("flipV")) ? 1 : 0;
        return r;
    }

    private static boolean hasFillEl(X spPr) {
        return spPr != null && (spPr.kid("solidFill") != null || spPr.kid("noFill") != null
                || spPr.kid("gradFill") != null || spPr.kid("blipFill") != null || spPr.kid("pattFill") != null);
    }

    private void applyXfrm(Sh sh, float[] xf, float[] tf) {
        if (xf == null) return;
        if (tf == null) {
            sh.x = xf[0]; sh.y = xf[1]; sh.w = xf[2]; sh.h = xf[3];
        } else {
            sh.x = tf[2] + xf[0] * tf[0];
            sh.y = tf[3] + xf[1] * tf[1];
            sh.w = xf[2] * tf[0];
            sh.h = xf[3] * tf[1];
        }
        sh.rot = xf[4];
        sh.flipH = xf[5] == 1; sh.flipV = xf[6] == 1;
    }

    /**
     * 解析一个 spTree 子元素。tf = {sx, sy, tx, ty} 组变换（null 恒等）；
     * fallback = 占位符继承来源（版式/母版同键占位符原始节点，供几何/填充回退）；
     * bases = 文本继承层；isBodyPh = 正文占位符（缺省项目符号判定用）。
     */
    Sh parseShape(X el, PC pc, float[] tf, X fallback, X fallback2, Map<Integer, Bag> bases, boolean isBodyPh) {
        try {
            switch (el.name) {
                case "sp": return parseSp(el, pc, tf, fallback, fallback2, bases, isBodyPh);
                case "pic": return parsePic(el, pc, tf);
                case "cxnSp": return parseCxn(el, pc, tf);
                case "graphicFrame": return parseFrame(el, pc, tf);
                case "grpSp": return parseGroup(el, pc, tf);
                default: skip("element:" + el.name); return null;
            }
        } catch (Exception e) {
            skip("shape-error:" + el.name);
            return null;
        }
    }

    private Sh parseSp(X el, PC pc, float[] tf, X fallback, X fallback2, Map<Integer, Bag> bases, boolean isBodyPh) {
        Sh sh = new Sh();
        X spPr = el.kid("spPr");
        X fbSpPr = fallback != null ? fallback.kid("spPr") : null;
        X fb2SpPr = fallback2 != null ? fallback2.kid("spPr") : null;
        // 位置三级继承：本形状 → 版式占位符 → 母版占位符（版式占位符常无 spPr、位置只在母版，v0.39.0 补链）
        float[] xf = xfrmOf(spPr);
        if (xf == null) xf = xfrmOf(fbSpPr);
        if (xf == null) xf = xfrmOf(fb2SpPr);
        applyXfrm(sh, xf, tf);
        // 填充/线条（回退到版式/母版同键占位符）
        X fillSrc = hasFillEl(spPr) ? spPr : (hasFillEl(fbSpPr) ? fbSpPr : (hasFillEl(fb2SpPr) ? fb2SpPr : spPr));
        sh.fill = parseFill(fillSrc);
        X lnSrc = spPr != null && spPr.kid("ln") != null ? spPr
                : (fbSpPr != null && fbSpPr.kid("ln") != null ? fbSpPr : fb2SpPr);
        sh.ln = parseLn(lnSrc != null ? lnSrc.kid("ln") : null);
        // 几何
        X geomSrc = spPr != null && (spPr.kid("prstGeom") != null || spPr.kid("custGeom") != null) ? spPr
                : (fbSpPr != null && (fbSpPr.kid("prstGeom") != null || fbSpPr.kid("custGeom") != null) ? fbSpPr : fb2SpPr);
        if (geomSrc != null) {
            X prst = geomSrc.kid("prstGeom");
            X cust = geomSrc.kid("custGeom");
            if (prst != null) {
                sh.preset = prst.a("prst", "rect");
                X av = prst.kid("avLst");
                if (av != null) for (X gd : av.kids("gd")) {
                    String fmla = gd.a("fmla", "");
                    if (fmla.startsWith("val ")) {
                        try { sh.adj.put(gd.a("name"), Float.parseFloat(fmla.substring(4)) / 100000f); } catch (Exception ignored) {}
                    }
                }
            } else if (cust != null) {
                parseCustGeom(cust, sh);
            }
        }
        // 文本
        X txBody = el.kid("txBody");
        if (txBody == null && fallback != null) {
            // 幻灯片占位符没有 txBody 时不借版式文本（编辑提示语不进成品）
            txBody = null;
        }
        if (txBody != null) {
            Map<Integer, Bag> useBases = bases != null ? bases : txStyleBags("other");
            sh.text = parseTextBody(txBody, useBases, isBodyPh);
            String phType = phTypeOf(el);
            if ("sldNum".equals(phType) && !textHasContent(sh.text)) {
                TextBody tb = new TextBody();
                Para p = new Para();
                Run r = new Run(); r.t = String.valueOf(curSlideNo); r.szPt = 12;
                p.runs.add(r); tb.paras.add(p);
                sh.text = tb;
            }
        }
        return sh;
    }

    static boolean textHasContent(TextBody tb) {
        if (tb == null) return false;
        for (Para p : tb.paras) for (Run r : p.runs) if (r.t != null && !r.t.trim().isEmpty()) return true;
        return false;
    }

    private void parseCustGeom(X cust, Sh sh) {
        X lst = cust.kid("pathLst");
        if (lst == null) return;
        Path path = new Path();
        boolean first = true;
        for (X pth : lst.kids("path")) {
            if (first) { sh.custW = pth.al("w", 0); sh.custH = pth.al("h", 0); first = false; }
            for (X op : pth.ch) {
                switch (op.name) {
                    case "moveTo": { X pt = op.kid("pt"); if (pt != null) path.moveTo(pt.al("x", 0), pt.al("y", 0)); break; }
                    case "lnTo": { X pt = op.kid("pt"); if (pt != null) path.lineTo(pt.al("x", 0), pt.al("y", 0)); break; }
                    case "cubicBezTo": {
                        List<X> pts = op.kids("pt");
                        if (pts.size() == 3) path.cubicTo(pts.get(0).al("x", 0), pts.get(0).al("y", 0),
                                pts.get(1).al("x", 0), pts.get(1).al("y", 0), pts.get(2).al("x", 0), pts.get(2).al("y", 0));
                        break; }
                    case "quadBezTo": {
                        List<X> pts = op.kids("pt");
                        if (pts.size() == 2) path.quadTo(pts.get(0).al("x", 0), pts.get(0).al("y", 0), pts.get(1).al("x", 0), pts.get(1).al("y", 0));
                        break; }
                    case "close": path.close(); break;
                    default: break;
                }
            }
        }
        sh.cust = path;
        sh.preset = "cust";
    }

    private Sh parsePic(X el, PC pc, float[] tf) {
        Sh sh = new Sh();
        sh.kind = 1;
        X spPr = el.kid("spPr");
        applyXfrm(sh, xfrmOf(spPr), tf);
        sh.ln = parseLn(spPr != null ? spPr.kid("ln") : null);
        X blipFill = el.kid("blipFill");
        if (blipFill != null) {
            X blip = blipFill.kid("blip");
            String rid = blip != null ? blip.a("embed") : null;
            String part = rid != null ? pc.rels.get(rid) : null;
            if (part != null) sh.img = readBytes(part);
            X srcRect = blipFill.kid("srcRect");
            if (srcRect != null) {
                sh.crL = srcRect.ai("l", 0) / 100000f; sh.crT = srcRect.ai("t", 0) / 100000f;
                sh.crR = srcRect.ai("r", 0) / 100000f; sh.crB = srcRect.ai("b", 0) / 100000f;
            }
        }
        if (sh.img == null) { skip("pic:missing-image"); return null; }
        return sh;
    }

    private Sh parseCxn(X el, PC pc, float[] tf) {
        Sh sh = new Sh();
        X spPr = el.kid("spPr");
        applyXfrm(sh, xfrmOf(spPr), tf);
        sh.preset = "line";
        if (spPr != null) {
            X prst = spPr.kid("prstGeom");
            if (prst != null) sh.preset = prst.a("prst", "line");
            sh.ln = parseLn(spPr.kid("ln"));
        }
        if (!sh.ln.has) { sh.ln.has = true; sh.ln.color = 0xFF000000; }
        return sh;
    }

    private Sh parseFrame(X el, PC pc, float[] tf) {
        X graphic = el.kid("graphic");
        X gData = graphic != null ? graphic.kid("graphicData") : null;
        String uri = gData != null ? gData.a("uri", "") : "";
        float[] xf = xfrmOf(el);
        if (gData != null && gData.kid("tbl") != null) {
            Sh sh = new Sh();
            sh.kind = 2;
            applyXfrm(sh, xf, tf);
            sh.tbl = parseTable(gData.kid("tbl"), pc, sh.w);
            return sh;
        }
        if (uri.contains("chart")) skip("chart");
        else if (uri.contains("diagram")) skip("smartart");
        else skip("ole/embed");
        return null;
    }

    private Sh parseGroup(X el, PC pc, float[] tf) {
        X grpPr = el.kid("grpSpPr");
        X xfrm = grpPr != null ? grpPr.kid("xfrm") : null;
        float ox = 0, oy = 0, ex = 1, ey = 1, chx = 0, chy = 0, chEx = 1, chEy = 1;
        if (xfrm != null) {
            X off = xfrm.kid("off"), ext = xfrm.kid("ext"), chOff = xfrm.kid("chOff"), chExt = xfrm.kid("chExt");
            if (off != null) { ox = off.al("x", 0); oy = off.al("y", 0); }
            if (ext != null) { ex = ext.al("cx", 1); ey = ext.al("cy", 1); }
            if (chOff != null) { chx = chOff.al("x", 0); chy = chOff.al("y", 0); }
            if (chExt != null) { chEx = Math.max(1, chExt.al("cx", 1)); chEy = Math.max(1, chExt.al("cy", 1)); }
        }
        float kx = ex / chEx, ky = ey / chEy;
        float psx = tf != null ? tf[0] : 1, psy = tf != null ? tf[1] : 1;
        float ptx = tf != null ? tf[2] : 0, pty = tf != null ? tf[3] : 0;
        float[] childTf = new float[]{
                kx * psx, ky * psy,
                ptx + (ox - chx * kx) * psx,
                pty + (oy - chy * ky) * psy };
        Sh grp = new Sh();
        grp.kind = 3;
        grp.children = new ArrayList<>();
        for (X child : el.ch) {
            if (child.name.equals("grpSpPr") || child.name.equals("nvGrpSpPr")) continue;
            Sh s = parseShape(child, pc, childTf, null, null, null, false);
            if (s != null) grp.children.add(s);
        }
        return grp.children.isEmpty() ? null : grp;
    }

    Table parseTable(X tblX, PC pc, float frameW) {
        Table t = new Table();
        X tblPr = tblX.kid("tblPr");
        if (tblPr != null) {
            t.firstRow = "1".equals(tblPr.a("firstRow"));
            X sid = tblPr.kid("tableStyleId");
            if (sid != null && sid.text != null && sid.text.contains("5C22544A-7EE6-4342-B048-85BDC9FD1C3A")) {
                t.firstRow = true; // Office 默认表样式（Medium Style 2 Accent 1）：渲染端套近似配色
                t.styleDefault = true;
                Integer ac = theme.scheme.get("accent1");
                if (ac != null) t.hdrColor = ac;
            }
        }
        X grid = tblX.kid("tblGrid");
        List<Float> cols = new ArrayList<>();
        if (grid != null) for (X gc : grid.kids("gridCol")) cols.add((float) gc.al("w", 0));
        List<X> trs = tblX.kids("tr");
        t.colW = new float[cols.size()];
        for (int i = 0; i < cols.size(); i++) t.colW[i] = cols.get(i);
        t.rowH = new float[trs.size()];
        t.cells = new Cell[trs.size()][];
        for (int r = 0; r < trs.size(); r++) {
            X tr = trs.get(r);
            t.rowH[r] = tr.al("h", 0);
            List<X> tcs = tr.kids("tc");
            t.cells[r] = new Cell[tcs.size()];
            for (int c = 0; c < tcs.size(); c++) {
                X tc = tcs.get(c);
                Cell cell = new Cell();
                cell.spanC = tc.ai("gridSpan", 1);
                cell.spanR = tc.ai("rowSpan", 1);
                cell.mergeH = "1".equals(tc.a("hMerge"));
                cell.mergeV = "1".equals(tc.a("vMerge"));
                cell.text = parseTextBody(tc.kid("txBody"), null, false);
                X tcPr = tc.kid("tcPr");
                if (tcPr != null) {
                    cell.fill = parseFill(tcPr);
                    cell.lnL = parseLn(tcPr.kid("lnL"));
                    cell.lnR = parseLn(tcPr.kid("lnR"));
                    cell.lnT = parseLn(tcPr.kid("lnT"));
                    cell.lnB = parseLn(tcPr.kid("lnB"));
                    cell.marL = tcPr.al("marL", 91440); cell.marR = tcPr.al("marR", 91440);
                    cell.marT = tcPr.al("marT", 45720); cell.marB = tcPr.al("marB", 45720);
                    String an = tcPr.a("anchor", "t");
                    cell.anchor = an.equals("ctr") ? 1 : an.equals("b") ? 2 : 0;
                }
                t.cells[r][c] = cell;
            }
        }
        return t;
    }

    /* ================= 逐页合并 ================= */

    public Slide parseSlide(int idx) throws Exception {
        String part = slideParts.get(idx);
        PC pc = loadPC(part);
        curSlideNo = idx + 1;
        Slide out = new Slide();
        if (pc.root == null) return out;
        String layoutPart = null;
        for (String v : pc.rels.values()) if (v.contains("/slideLayouts/")) { layoutPart = v; break; }
        LayoutInfo li = layoutPart != null ? layouts.get(layoutPart) : null;
        // 背景：slide → layout → master
        X bgX = pc.root.kid("bg");
        if (bgX != null) { int[] c = new int[1]; byte[] im = parseBg(bgX, pc, c); out.bgColor = c[0]; out.bgImg = im; }
        else if (li != null && li.bgSet) { out.bgColor = li.bgColor; out.bgImg = li.bgImg; }
        else if (master != null) { out.bgColor = master.bgColor; out.bgImg = master.bgImg; }
        // 图形层：母版 → 版式 → 本页
        if (master != null) out.shapes.addAll(master.shapes);
        if (li != null) out.shapes.addAll(li.shapes);
        X cSld = pc.root.kid("cSld");
        X spTree = cSld != null ? cSld.kid("spTree") : null;
        if (spTree != null) for (X child : spTree.ch) {
            if (child.name.equals("nvGrpSpPr") || child.name.equals("grpSpPr")) continue;
            String key = phKeyOf(child);
            if (key == null) {
                Sh s = parseShape(child, pc, null, null, null, null, false);
                if (s != null) out.shapes.add(s);
                continue;
            }
            String type = key.substring(0, key.indexOf('|'));
            if (type.equals("dt") || type.equals("ftr")) { skip("ph:date/footer"); continue; }
            X fbL = li != null ? li.rawPhX.get(key) : null;
            X fbM = master != null ? master.rawPhX.get(key) : null;
            List<Map<Integer, Bag>> layers = new ArrayList<>();
            layers.add(txStyleBags(type));
            layers.add(lstBagsOf(fbM));
            layers.add(lstBagsOf(fbL));
            Map<Integer, Bag> bases = mergeLvlBags(layers);
            boolean ownXf = xfrmOf(child.kid("spPr")) != null;
            Sh s = parseShape(child, pc, null, fbL, fbM, bases, type.equals("body"));
            if (s == null) continue;
            if (!ownXf && (s.w > 0 || s.h > 0)) phGeomInherited++;
            // 空占位符（无文本、无填充、无图）不进成品
            boolean empty = s.kind == 0 && !textHasContent(s.text) && s.fill.kind == 0;
            if (!empty) out.shapes.add(s);
        }
        return out;
    }
}
