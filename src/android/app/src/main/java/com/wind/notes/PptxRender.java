package com.wind.notes;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.pdf.PdfDocument;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * PPTX 渲染器（v0.36.0）：把 PptxEngine 的场景模型画到 Canvas。
 * 转换路径 = 逐页画进 PdfDocument（文字以 drawText 落盘，保持文字层，
 * 与 WPS 的 Skia/PDF 路线同理）。坐标系：画布预缩放，内部一律 EMU。
 */
public class PptxRender {

    static final float EMU_PER_PT = 12700f;

    public interface Progress { void onSlide(int done, int total); }

    static class Stats {
        int shapes, texts, pics, tables;
    }

    /* ================= 转换驱动 ================= */

    public static JSONObject convert(File pptx, File outPdf, Progress cb, AtomicBoolean cancel) {
        JSONObject rep = new JSONObject();
        PptxEngine eng = null;
        PdfDocument pdf = null;
        long t0 = System.currentTimeMillis();
        try {
            eng = new PptxEngine(pptx);
            eng.open();
            rep.put("slides", eng.slideParts.size());
            rep.put("slideW", eng.slideW);
            rep.put("slideH", eng.slideH);
            pdf = new PdfDocument();
            Stats stats = new Stats();
            int pageWpt = Math.max(72, Math.round(eng.slideW / EMU_PER_PT));
            int pageHpt = Math.max(72, Math.round(eng.slideH / EMU_PER_PT));
            for (int i = 0; i < eng.slideParts.size(); i++) {
                if (cancel != null && cancel.get()) {
                    rep.put("ok", false); rep.put("error", "cancelled");
                    return rep;
                }
                PptxEngine.Slide slide;
                try { slide = eng.parseSlide(i); }
                catch (Exception e) {
                    eng.skip("slide-parse-error");
                    slide = new PptxEngine.Slide();
                }
                PdfDocument.PageInfo info = new PdfDocument.PageInfo.Builder(pageWpt, pageHpt, i).create();
                PdfDocument.Page page = pdf.startPage(info);
                Canvas c = page.getCanvas();
                c.scale(1f / EMU_PER_PT, 1f / EMU_PER_PT);
                renderSlide(c, slide, eng.slideW, eng.slideH, stats);
                pdf.finishPage(page);
                if (cb != null) cb.onSlide(i + 1, eng.slideParts.size());
            }
            try (FileOutputStream out = new FileOutputStream(outPdf)) {
                pdf.writeTo(out);
            }
            rep.put("ok", true);
            rep.put("shapes", stats.shapes); rep.put("texts", stats.texts);
            rep.put("phGeomInherited", eng.phGeomInherited);
            rep.put("pics", stats.pics); rep.put("tables", stats.tables);
            JSONObject sk = new JSONObject();
            for (Map.Entry<String, Integer> e : eng.skipped.entrySet()) sk.put(e.getKey(), e.getValue());
            rep.put("skipped", sk);
            rep.put("pdfBytes", outPdf.length());
            rep.put("ms", System.currentTimeMillis() - t0);
            return rep;
        } catch (Exception e) {
            try {
                rep.put("ok", false);
                rep.put("error", String.valueOf(e.getMessage() != null ? e.getMessage() : e));
                if (eng != null) {
                    JSONObject sk = new JSONObject();
                    for (Map.Entry<String, Integer> en : eng.skipped.entrySet()) sk.put(en.getKey(), en.getValue());
                    rep.put("skipped", sk);
                }
            } catch (Exception ignored) {}
            if (outPdf.exists() && (rep.optBoolean("ok", false) == false)) outPdf.delete();
            return rep;
        } finally {
            if (pdf != null) try { pdf.close(); } catch (Exception ignored) {}
            if (eng != null) eng.close();
        }
    }

    /* ================= 幻灯片渲染 ================= */

    public static void renderSlide(Canvas c, PptxEngine.Slide s, int slideW, int slideH, Stats stats) {
        Paint bg = new Paint();
        bg.setColor(s.bgColor);
        bg.setStyle(Paint.Style.FILL);
        c.drawRect(0, 0, slideW, slideH, bg);
        if (s.bgImg != null) {
            Bitmap bm = BitmapFactory.decodeByteArray(s.bgImg, 0, s.bgImg.length);
            if (bm != null) {
                c.drawBitmap(bm, new Rect(0, 0, bm.getWidth(), bm.getHeight()), new RectF(0, 0, slideW, slideH), null);
                bm.recycle();
            }
        }
        for (PptxEngine.Sh sh : s.shapes) drawShape(c, sh, stats);
    }

    static void drawShape(Canvas c, PptxEngine.Sh sh, Stats stats) {
        if (sh.kind == 3) {
            if (sh.children != null) for (PptxEngine.Sh ch : sh.children) drawShape(c, ch, stats);
            return;
        }
        if (stats != null) stats.shapes++;
        c.save();
        if (sh.rot != 0 || sh.flipH || sh.flipV) {
            float cx = sh.x + sh.w / 2f, cy = sh.y + sh.h / 2f;
            c.translate(cx, cy);
            if (sh.rot != 0) c.rotate(sh.rot);
            if (sh.flipH || sh.flipV) c.scale(sh.flipH ? -1 : 1, sh.flipV ? -1 : 1);
            c.translate(-cx, -cy);
        }
        try {
            if (sh.kind == 1) drawPic(c, sh, stats);
            else if (sh.kind == 2) drawTable(c, sh, stats);
            else {
                drawGeo(c, sh);
                if (sh.text != null && PptxEngine.textHasContent(sh.text)) {
                    if (stats != null) stats.texts++;
                    drawTextBody(c, sh.text, sh.x, sh.y, sh.w, sh.h);
                }
            }
        } catch (Exception ignored) {}
        c.restore();
    }

    /* ================= 几何 ================= */

    static Path presetPath(String preset, Map<String, Float> adj, float x, float y, float w, float h) {
        Path p = new Path();
        float a1 = adjVal(adj, "adj", adjVal(adj, "adj1", Float.NaN));
        switch (preset) {
            case "ellipse": case "oval":
                p.addOval(new RectF(x, y, x + w, y + h), Path.Direction.CW);
                break;
            case "roundRect": {
                float r = (Float.isNaN(a1) ? 0.16667f : a1) * Math.min(w, h);
                p.addRoundRect(new RectF(x, y, x + w, y + h), r, r, Path.Direction.CW);
                break;
            }
            case "triangle": {
                float ax = x + (Float.isNaN(a1) ? 0.5f : a1) * w;
                p.moveTo(ax, y); p.lineTo(x + w, y + h); p.lineTo(x, y + h); p.close();
                break;
            }
            case "rtTriangle":
                p.moveTo(x, y); p.lineTo(x + w, y + h); p.lineTo(x, y + h); p.close();
                break;
            case "diamond":
                p.moveTo(x + w / 2, y); p.lineTo(x + w, y + h / 2); p.lineTo(x + w / 2, y + h); p.lineTo(x, y + h / 2); p.close();
                break;
            case "parallelogram": {
                float dx = (Float.isNaN(a1) ? 0.25f : a1) * w;
                p.moveTo(x + dx, y); p.lineTo(x + w, y); p.lineTo(x + w - dx, y + h); p.lineTo(x, y + h); p.close();
                break;
            }
            case "trapezoid": {
                float dx = (Float.isNaN(a1) ? 0.2f : a1) * w;
                p.moveTo(x + dx, y); p.lineTo(x + w - dx, y); p.lineTo(x + w, y + h); p.lineTo(x, y + h); p.close();
                break;
            }
            case "pentagon":
                for (int i = 0; i < 5; i++) {
                    double ang = -Math.PI / 2 + i * 2 * Math.PI / 5;
                    float px = x + w / 2 + (float) Math.cos(ang) * w / 2;
                    float py = y + h / 2 + (float) Math.sin(ang) * h / 2;
                    if (i == 0) p.moveTo(px, py); else p.lineTo(px, py);
                }
                p.close();
                break;
            case "homePlate": {
                float dx = (Float.isNaN(a1) ? 0.5f : a1) * h;
                p.moveTo(x, y); p.lineTo(x + w - dx, y); p.lineTo(x + w, y + h / 2); p.lineTo(x + w - dx, y + h); p.lineTo(x, y + h); p.close();
                break;
            }
            case "chevron": {
                float dx = (Float.isNaN(a1) ? 0.5f : a1) * h;
                p.moveTo(x, y); p.lineTo(x + w - dx, y); p.lineTo(x + w, y + h / 2); p.lineTo(x + w - dx, y + h); p.lineTo(x, y + h); p.lineTo(x + dx, y + h / 2); p.close();
                break;
            }
            case "rightArrow": case "leftArrow": case "upArrow": case "downArrow":
                arrowPath(p, preset, adj, x, y, w, h);
                break;
            case "plus": {
                float t = (Float.isNaN(a1) ? 0.25f : a1);
                float tx = t * w, ty = t * h;
                p.moveTo(x + (w - tx) / 2, y); p.lineTo(x + (w + tx) / 2, y); p.lineTo(x + (w + tx) / 2, y + (h - ty) / 2);
                p.lineTo(x + w, y + (h - ty) / 2); p.lineTo(x + w, y + (h + ty) / 2); p.lineTo(x + (w + tx) / 2, y + (h + ty) / 2);
                p.lineTo(x + (w + tx) / 2, y + h); p.lineTo(x + (w - tx) / 2, y + h); p.lineTo(x + (w - tx) / 2, y + (h + ty) / 2);
                p.lineTo(x, y + (h + ty) / 2); p.lineTo(x, y + (h - ty) / 2); p.lineTo(x + (w - tx) / 2, y + (h - ty) / 2); p.close();
                break;
            }
            case "star5": case "star4": case "star6": case "star": {
                int n = preset.equals("star4") ? 4 : preset.equals("star6") ? 6 : 5;
                float cx = x + w / 2, cy = y + h / 2, ro = Math.min(w, h) / 2, ri = ro * 0.55f;
                for (int i = 0; i < n * 2; i++) {
                    double ang = -Math.PI / 2 + i * Math.PI / n;
                    float rr = i % 2 == 0 ? ro : ri;
                    float px = cx + (float) Math.cos(ang) * rr, py = cy + (float) Math.sin(ang) * rr;
                    if (i == 0) p.moveTo(px, py); else p.lineTo(px, py);
                }
                p.close();
                break;
            }
            case "donut": {
                p.addOval(new RectF(x, y, x + w, y + h), Path.Direction.CW);
                float t = (Float.isNaN(a1) ? 0.25f : a1) * Math.min(w, h);
                p.addOval(new RectF(x + t, y + t, x + w - t, y + h - t), Path.Direction.CCW);
                p.setFillType(Path.FillType.EVEN_ODD);
                break;
            }
            default:
                p.addRect(new RectF(x, y, x + w, y + h), Path.Direction.CW);
                break;
        }
        return p;
    }

    static float adjVal(Map<String, Float> adj, String key, float def) {
        Float v = adj != null ? adj.get(key) : null;
        return v != null ? v : def;
    }

    static void arrowPath(Path p, String kind, Map<String, Float> adj, float x, float y, float w, float h) {
        float a1 = adjVal(adj, "adj1", 0.5f); // 箭身厚度占比
        float a2 = adjVal(adj, "adj2", 0.5f); // 箭头长度占比
        switch (kind) {
            case "rightArrow": {
                float shaft = a1 * h, head = a2 * w, my = y + h / 2;
                p.moveTo(x, my - shaft / 2); p.lineTo(x + w - head, my - shaft / 2); p.lineTo(x + w - head, y);
                p.lineTo(x + w, my); p.lineTo(x + w - head, y + h); p.lineTo(x + w - head, my + shaft / 2); p.lineTo(x, my + shaft / 2); p.close();
                break;
            }
            case "leftArrow": {
                float shaft = a1 * h, head = a2 * w, my = y + h / 2;
                p.moveTo(x + w, my - shaft / 2); p.lineTo(x + head, my - shaft / 2); p.lineTo(x + head, y);
                p.lineTo(x, my); p.lineTo(x + head, y + h); p.lineTo(x + head, my + shaft / 2); p.lineTo(x + w, my + shaft / 2); p.close();
                break;
            }
            case "upArrow": {
                float shaft = a1 * w, head = a2 * h, mx = x + w / 2;
                p.moveTo(mx - shaft / 2, y + h); p.lineTo(mx - shaft / 2, y + head); p.lineTo(x, y + head);
                p.lineTo(mx, y); p.lineTo(x + w, y + head); p.lineTo(mx + shaft / 2, y + head); p.lineTo(mx + shaft / 2, y + h); p.close();
                break;
            }
            case "downArrow": {
                float shaft = a1 * w, head = a2 * h, mx = x + w / 2;
                p.moveTo(mx - shaft / 2, y); p.lineTo(mx - shaft / 2, y + h - head); p.lineTo(x, y + h - head);
                p.lineTo(mx, y + h); p.lineTo(x + w, y + h - head); p.lineTo(mx + shaft / 2, y + h - head); p.lineTo(mx + shaft / 2, y); p.close();
                break;
            }
        }
    }

    static void drawGeo(Canvas c, PptxEngine.Sh sh) {
        boolean isLine = sh.preset != null && (sh.preset.equals("line") || sh.preset.contains("onnector"));
        if (isLine) {
            if (sh.ln.has) {
                Paint lp = linePaint(sh.ln);
                float x1 = sh.x, y1 = sh.y, x2 = sh.x + sh.w, y2 = sh.y + sh.h;
                if (sh.flipH) { float t = x1; x1 = x2; x2 = t; }
                if (sh.flipV) { float t = y1; y1 = y2; y2 = t; }
                c.drawLine(x1, y1, x2, y2, lp);
            }
            return;
        }
        Path path;
        if (sh.cust != null) {
            path = new Path(sh.cust);
            android.graphics.Matrix m = new android.graphics.Matrix();
            float sx = sh.custW > 0 ? sh.w / sh.custW : 1f;
            float sy = sh.custH > 0 ? sh.h / sh.custH : 1f;
            m.setScale(sx, sy);
            m.postTranslate(sh.x, sh.y);
            path.transform(m);
        } else {
            path = presetPath(sh.preset != null ? sh.preset : "rect", sh.adj, sh.x, sh.y, sh.w, sh.h);
        }
        if (sh.fill.kind == 1) {
            Paint fp = new Paint(Paint.ANTI_ALIAS_FLAG);
            fp.setStyle(Paint.Style.FILL);
            fp.setColor(sh.fill.color);
            c.drawPath(path, fp);
        } else if (sh.fill.kind == 2 && sh.fill.gCol != null && sh.fill.gCol.length > 0) {
            Paint fp = new Paint(Paint.ANTI_ALIAS_FLAG);
            fp.setStyle(Paint.Style.FILL);
            if (sh.fill.gCol.length == 1) {
                fp.setColor(sh.fill.gCol[0]);
            } else {
                double rad = Math.toRadians(sh.fill.gAngleDeg);
                float dx = (float) Math.cos(rad), dy = (float) Math.sin(rad);
                float cx = sh.x + sh.w / 2, cy = sh.y + sh.h / 2;
                float len = Math.abs(sh.w * dx) + Math.abs(sh.h * dy);
                fp.setShader(new LinearGradient(cx - dx * len / 2, cy - dy * len / 2, cx + dx * len / 2, cy + dy * len / 2,
                        sh.fill.gCol, sh.fill.gPos, Shader.TileMode.CLAMP));
            }
            c.drawPath(path, fp);
        }
        if (sh.ln.has) {
            Paint lp = linePaint(sh.ln);
            c.drawPath(path, lp);
        }
    }

    static Paint linePaint(PptxEngine.Ln ln) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.STROKE);
        p.setColor(ln.color);
        p.setStrokeWidth(Math.max(1f, ln.wEmu));
        p.setStrokeCap(Paint.Cap.BUTT);
        if (ln.dash != null) {
            float w = Math.max(1f, ln.wEmu);
            float[] iv = null;
            switch (ln.dash) {
                case "dash": iv = new float[]{4 * w, 3 * w}; break;
                case "dot": case "sysDot": iv = new float[]{0.1f * w + 1, 2 * w}; p.setStrokeCap(Paint.Cap.ROUND); break;
                case "sysDash": iv = new float[]{3 * w, 2 * w}; break;
                case "lgDash": iv = new float[]{8 * w, 3 * w}; break;
                case "dashDot": iv = new float[]{4 * w, 3 * w, 0.1f * w + 1, 3 * w}; p.setStrokeCap(Paint.Cap.ROUND); break;
                case "lgDashDot": iv = new float[]{8 * w, 3 * w, 0.1f * w + 1, 3 * w}; p.setStrokeCap(Paint.Cap.ROUND); break;
                default: break;
            }
            if (iv != null) p.setPathEffect(new DashPathEffect(iv, 0));
        }
        return p;
    }

    static void drawPic(Canvas c, PptxEngine.Sh sh, Stats stats) {
        if (stats != null) stats.pics++;
        Bitmap bm = BitmapFactory.decodeByteArray(sh.img, 0, sh.img.length);
        if (bm == null) return;
        try {
            int bw = bm.getWidth(), bh = bm.getHeight();
            Rect src = new Rect(
                    Math.round(sh.crL * bw), Math.round(sh.crT * bh),
                    Math.round((1 - sh.crR) * bw), Math.round((1 - sh.crB) * bh));
            RectF dst = new RectF(sh.x, sh.y, sh.x + sh.w, sh.y + sh.h);
            Paint p = new Paint(Paint.FILTER_BITMAP_FLAG);
            c.drawBitmap(bm, src, dst, p);
            if (sh.ln.has) c.drawRect(dst, linePaint(sh.ln));
        } finally { bm.recycle(); }
    }

    /* ================= 文本排版 ================= */

    private static final Map<String, Paint> PAINTS = new HashMap<>();

    static Paint paintFor(PptxEngine.Run r) {
        String key = (r.font != null ? r.font : "") + "|" + Math.round(r.szPt * 4) + "|" + (r.b ? 1 : 0) + (r.i ? 1 : 0);
        synchronized (PAINTS) {
            Paint p = PAINTS.get(key);
            if (p == null) {
                p = new Paint(Paint.ANTI_ALIAS_FLAG);
                p.setTypeface(typefaceFor(r.font, r.b, r.i));
                p.setTextSize(Math.max(1f, r.szPt * EMU_PER_PT));
                if (PAINTS.size() > 200) PAINTS.clear();
                PAINTS.put(key, p);
            }
            return new Paint(p);
        }
    }

    static Typeface typefaceFor(String name, boolean b, boolean i) {
        int style = (b ? Typeface.BOLD : 0) | (i ? Typeface.ITALIC : 0);
        Typeface base = Typeface.SANS_SERIF;
        if (name != null) {
            String n = name.toLowerCase();
            if (n.contains("simsun") || n.contains("song") || n.contains("fangsong") || n.contains("kai")
                    || n.contains("times") || n.contains("georgia") || n.contains("cambria")) base = Typeface.SERIF;
            else if (n.contains("mono") || n.contains("consolas") || n.contains("courier")) base = Typeface.MONOSPACE;
            else base = Typeface.SANS_SERIF;
        }
        try { return Typeface.create(base, style); } catch (Exception e) { return Typeface.defaultFromStyle(style); }
    }

    static class Atom {
        String text; Paint paint; float w; int color; boolean underline; boolean space; boolean forceBreak;
    }

    static class Line {
        List<Atom> atoms = new ArrayList<>();
        float width, ascent, lineH, spaceBefore, spaceAfter, marL, indent;
        int align;
        String bullet; Paint bulletPaint; int bulletColor;
        boolean firstOfPara;
    }

    static class Layout {
        List<Line> lines = new ArrayList<>();
        float totalH;
    }

    static boolean isCjk(int cp) {
        return (cp >= 0x2E80 && cp <= 0x9FFF) || (cp >= 0xF900 && cp <= 0xFAFF)
                || (cp >= 0xFF00 && cp <= 0xFFEF) || cp >= 0x20000;
    }

    static List<Atom> tokenize(PptxEngine.Run run, float innerW, Integer colorOverride) {
        List<Atom> out = new ArrayList<>();
        Paint paint = paintFor(run);
        String s = run.t != null ? run.t : "";
        String[] segs = s.split("\n", -1);
        for (int si = 0; si < segs.length; si++) {
            if (si > 0) { Atom br = new Atom(); br.forceBreak = true; br.paint = paint; out.add(br); }
            String seg = segs[si];
            int i = 0;
            while (i < seg.length()) {
                int cp = seg.codePointAt(i);
                int cplen = Character.charCount(cp);
                if (cp == ' ' || cp == '　') {
                    int j = i;
                    while (j < seg.length() && (seg.charAt(j) == ' ' || seg.charAt(j) == '　')) j++;
                    Atom a = mkAtom(seg.substring(i, j), run, paint, colorOverride);
                    a.space = true;
                    out.add(a);
                    i = j;
                } else if (isCjk(cp)) {
                    out.add(mkAtom(seg.substring(i, i + cplen), run, paint, colorOverride));
                    i += cplen;
                } else {
                    int j = i;
                    while (j < seg.length()) {
                        int cp2 = seg.codePointAt(j);
                        if (cp2 == ' ' || cp2 == '　' || isCjk(cp2)) break;
                        j += Character.charCount(cp2);
                    }
                    String word = seg.substring(i, j);
                    if (word.length() > 1 && paint.measureText(word) > innerW && innerW > 0) {
                        for (int k = 0; k < word.length(); k++) out.add(mkAtom(word.substring(k, k + 1), run, paint, colorOverride));
                    } else {
                        out.add(mkAtom(word, run, paint, colorOverride));
                    }
                    i = j;
                }
            }
        }
        return out;
    }

    static Atom mkAtom(String text, PptxEngine.Run run, Paint paint, Integer colorOverride) {
        Atom a = new Atom();
        a.text = text; a.paint = paint;
        a.w = paint.measureText(text);
        a.color = colorOverride != null ? colorOverride : run.color;
        a.underline = run.u;
        return a;
    }

    static Layout layoutParas(PptxEngine.TextBody tb, float innerW, Integer colorOverride) {
        Layout lay = new Layout();
        float effW = tb.wrap ? Math.max(1000f, innerW) : Float.MAX_VALUE / 4;
        for (PptxEngine.Para para : tb.paras) {
            List<Atom> atoms = new ArrayList<>();
            for (PptxEngine.Run r : para.runs) atoms.addAll(tokenize(r, effW, colorOverride));
            // 切行
            List<List<Atom>> rawLines = new ArrayList<>();
            List<Atom> cur = new ArrayList<>();
            float curW = 0;
            float avail = effW - para.marL;
            for (Atom a : atoms) {
                if (a.forceBreak) { rawLines.add(cur); cur = new ArrayList<>(); curW = 0; continue; }
                if (cur.isEmpty() && a.space) continue;
                if (!cur.isEmpty() && curW + a.w > avail && avail > 0) {
                    rawLines.add(cur); cur = new ArrayList<>(); curW = 0;
                    if (a.space) continue;
                }
                cur.add(a); curW += a.w;
            }
            rawLines.add(cur);
            for (int li = 0; li < rawLines.size(); li++) {
                List<Atom> latoms = rawLines.get(li);
                Line line = new Line();
                line.firstOfPara = li == 0;
                line.marL = para.marL;
                line.indent = para.indent;
                line.align = para.align;
                // 行尾空格不计宽
                float wsum = 0;
                int lastNonSpace = -1;
                for (int k = 0; k < latoms.size(); k++) {
                    wsum += latoms.get(k).w;
                    if (!latoms.get(k).space) lastNonSpace = k;
                }
                float tw = 0;
                for (int k = 0; k <= lastNonSpace && k < latoms.size(); k++) tw += latoms.get(k).w;
                line.width = lastNonSpace >= 0 ? tw : 0;
                line.atoms = latoms;
                float asc = 0, desc = 0;
                for (Atom a : latoms) {
                    Paint.FontMetrics fm = a.paint.getFontMetrics();
                    asc = Math.max(asc, -fm.ascent);
                    desc = Math.max(desc, fm.descent);
                }
                if (latoms.isEmpty()) { asc = 18 * EMU_PER_PT * 0.9f; desc = 18 * EMU_PER_PT * 0.3f; }
                line.ascent = asc;
                float baseH = asc + desc;
                if (para.lnSpcPt > 0) line.lineH = para.lnSpcPt * EMU_PER_PT;
                else if (para.lnSpcPct >= 0) line.lineH = baseH * para.lnSpcPct;
                else line.lineH = baseH;
                if (li == 0) {
                    line.spaceBefore = para.spcBefPt * EMU_PER_PT + para.spcBefPct * line.lineH;
                    if (para.bullet != null && !latoms.isEmpty()) {
                        line.bullet = para.bullet;
                        line.bulletPaint = latoms.get(0).paint;
                        line.bulletColor = para.bulletColorSet ? para.bulletColor
                                : (colorOverride != null ? colorOverride : latoms.get(0).color);
                    }
                }
                if (li == rawLines.size() - 1) line.spaceAfter = para.spcAftPt * EMU_PER_PT + para.spcAftPct * line.lineH;
                lay.totalH += line.spaceBefore + line.lineH + line.spaceAfter;
                lay.lines.add(line);
            }
        }
        return lay;
    }

    static void drawTextInner(Canvas c, PptxEngine.TextBody tb, float ix, float iy, float iw, float ih, int anchor, Integer colorOverride) {
        Layout lay = layoutParas(tb, iw, colorOverride);
        float startY = iy;
        if (anchor == 1) startY += Math.max(0, (ih - lay.totalH) / 2);
        else if (anchor == 2) startY += Math.max(0, ih - lay.totalH);
        float curY = startY;
        for (Line line : lay.lines) {
            curY += line.spaceBefore;
            float baseline = curY + line.ascent;
            float avail = iw - line.marL;
            float xOff = 0;
            if (line.align == 1) xOff = Math.max(0, (avail - line.width) / 2);
            else if (line.align == 2) xOff = Math.max(0, avail - line.width);
            else if (line.align == 3 && line.width > 0 && avail > line.width) xOff = 0; // 两端：近似左对齐
            float x = ix + line.marL + xOff;
            if (line.bullet != null) {
                Paint bp = line.bulletPaint;
                int oldColor = bp.getColor();
                boolean oldU = bp.isUnderlineText();
                bp.setColor(line.bulletColor); bp.setUnderlineText(false);
                c.drawText(line.bullet, ix + line.marL + line.indent, baseline, bp);
                bp.setColor(oldColor); bp.setUnderlineText(oldU);
            }
            float cxp = x;
            for (Atom a : line.atoms) {
                Paint p = a.paint;
                p.setColor(a.color);
                p.setUnderlineText(a.underline);
                c.drawText(a.text, cxp, baseline, p);
                cxp += a.w;
            }
            curY += line.lineH + line.spaceAfter;
        }
    }

    static void drawTextBody(Canvas c, PptxEngine.TextBody tb, float x, float y, float w, float h) {
        drawTextInner(c, tb, x + tb.inL, y + tb.inT, Math.max(0, w - tb.inL - tb.inR), Math.max(0, h - tb.inT - tb.inB), tb.anchor, null);
    }

    /* ================= 表格 ================= */

    static int mixWhite(int color, float whiteFrac) {
        int r = (color >> 16) & 0xFF, g = (color >> 8) & 0xFF, b = color & 0xFF;
        r = Math.round(r + (255 - r) * whiteFrac);
        g = Math.round(g + (255 - g) * whiteFrac);
        b = Math.round(b + (255 - b) * whiteFrac);
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    static void drawTable(Canvas c, PptxEngine.Sh sh, Stats stats) {
        if (stats != null) stats.tables++;
        PptxEngine.Table t = sh.tbl;
        if (t == null || t.cells.length == 0 || t.colW.length == 0) return;
        int rows = t.cells.length, cols = t.colW.length;
        float sumW = 0;
        for (float w : t.colW) sumW += w;
        float sx = sumW > 0 ? sh.w / sumW : 1f;
        float[] cw = new float[cols], cx = new float[cols + 1];
        cx[0] = sh.x;
        for (int i = 0; i < cols; i++) { cw[i] = t.colW[i] * sx; cx[i + 1] = cx[i] + cw[i]; }
        // 行高：声明值为下限，内容更高则撑开（仅未纵向合并的格参与本行计算）
        float[] rh = new float[rows], cy = new float[rows + 1];
        for (int r = 0; r < rows; r++) {
            rh[r] = Math.max(t.rowH[r], 0);
            for (int ci = 0; ci < t.cells[r].length && ci < cols; ci++) {
                PptxEngine.Cell cell = t.cells[r][ci];
                if (cell == null || cell.mergeH || cell.mergeV || cell.text == null || cell.spanR != 1) continue;
                float cellW = 0;
                for (int k = 0; k < cell.spanC && ci + k < cols; k++) cellW += cw[ci + k];
                float need = layoutParas(cell.text, Math.max(1000f, cellW - cell.marL - cell.marR), null).totalH + cell.marT + cell.marB;
                if (need > rh[r]) rh[r] = need;
            }
            if (rh[r] <= 0) rh[r] = 254000; // 0.2 inch 兜底
        }
        cy[0] = sh.y;
        for (int i = 0; i < rows; i++) cy[i + 1] = cy[i] + rh[i];
        Paint fp = new Paint();
        fp.setStyle(Paint.Style.FILL);
        // 填充 + 边框
        for (int r = 0; r < rows; r++) {
            for (int ci = 0; ci < t.cells[r].length && ci < cols; ci++) {
                PptxEngine.Cell cell = t.cells[r][ci];
                if (cell == null || cell.mergeH || cell.mergeV) continue;
                float x2 = cx[Math.min(cols, ci + cell.spanC)], y2 = cy[Math.min(rows, r + cell.spanR)];
                RectF rect = new RectF(cx[ci], cy[r], x2, y2);
                Integer fillCol = null;
                if (cell.fill.kind == 1) fillCol = cell.fill.color;
                else if (cell.fill.kind == 2 && cell.fill.gCol != null && cell.fill.gCol.length > 0) fillCol = cell.fill.gCol[0];
                else if (t.styleDefault) {
                    if (r == 0 && t.firstRow) fillCol = t.hdrColor;
                    else fillCol = (r % 2 == 0) ? mixWhite(t.hdrColor, 0.88f) : 0xFFFFFFFF;
                }
                if (fillCol != null) { fp.setColor(fillCol); c.drawRect(rect, fp); }
                drawCellBorder(c, rect, cell.lnT, 0);
                drawCellBorder(c, rect, cell.lnB, 1);
                drawCellBorder(c, rect, cell.lnL, 2);
                drawCellBorder(c, rect, cell.lnR, 3);
                if (t.styleDefault && !cell.lnT.has && !cell.lnB.has && !cell.lnL.has && !cell.lnR.has) {
                    Paint wp = new Paint();
                    wp.setStyle(Paint.Style.STROKE); wp.setColor(0xFFFFFFFF); wp.setStrokeWidth(9525);
                    c.drawRect(rect, wp);
                }
            }
        }
        // 文本
        for (int r = 0; r < rows; r++) {
            for (int ci = 0; ci < t.cells[r].length && ci < cols; ci++) {
                PptxEngine.Cell cell = t.cells[r][ci];
                if (cell == null || cell.mergeH || cell.mergeV || cell.text == null) continue;
                if (!PptxEngine.textHasContent(cell.text)) continue;
                float x2 = cx[Math.min(cols, ci + cell.spanC)], y2 = cy[Math.min(rows, r + cell.spanR)];
                Integer override = null;
                if (cell.fill.kind == 0 && t.styleDefault && r == 0 && t.firstRow) override = 0xFFFFFFFF;
                drawTextInner(c, cell.text, cx[ci] + cell.marL, cy[r] + cell.marT,
                        Math.max(0, x2 - cx[ci] - cell.marL - cell.marR),
                        Math.max(0, y2 - cy[r] - cell.marT - cell.marB), cell.anchor, override);
            }
        }
    }

    static void drawCellBorder(Canvas c, RectF rect, PptxEngine.Ln ln, int side) {
        if (ln == null || !ln.has) return;
        Paint p = linePaint(ln);
        switch (side) {
            case 0: c.drawLine(rect.left, rect.top, rect.right, rect.top, p); break;
            case 1: c.drawLine(rect.left, rect.bottom, rect.right, rect.bottom, p); break;
            case 2: c.drawLine(rect.left, rect.top, rect.left, rect.bottom, p); break;
            case 3: c.drawLine(rect.right, rect.top, rect.right, rect.bottom, p); break;
        }
    }
}
