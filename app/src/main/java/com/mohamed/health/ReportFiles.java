package com.mohamed.health;

import android.content.ContentValues;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.pdf.PdfDocument;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextDirectionHeuristic;
import android.text.TextDirectionHeuristics;
import android.text.TextPaint;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/** Builds report files (PDF natively, other formats from bytes sent by the page) and saves them. */
class ReportFiles {
    static final int W = 595, H = 842, M = 40;
    static final int BRAND = Color.rgb(17, 17, 17), INK = Color.rgb(16, 32, 30), MUTED = Color.rgb(83, 98, 95), LINE = Color.rgb(220, 228, 226);

    static File dir(Context c) {
        File d = new File(c.getCacheDir(), "reports");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    static String safeName(String n) {
        n = n == null ? "report" : n.replaceAll("[\\\\/:*?\"<>|]", "_");
        return n.isEmpty() ? "report" : n;
    }

    static String mime(String name) {
        String n = name.toLowerCase();
        if (n.endsWith(".pdf")) return "application/pdf";
        if (n.endsWith(".docx")) return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
        if (n.endsWith(".txt")) return "text/plain";
        return "application/octet-stream";
    }

    static String writeBytes(Context c, String name, String b64) {
        name = safeName(name);
        try (FileOutputStream o = new FileOutputStream(new File(dir(c), name))) {
            o.write(Base64.decode(b64, Base64.DEFAULT));
            return name;
        } catch (Exception e) { return ""; }
    }

    private static TextPaint paint(float size, boolean bold, int color) {
        TextPaint p = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        p.setTextSize(size);
        p.setColor(color);
        p.setTypeface(Typeface.create(Typeface.DEFAULT, bold ? Typeface.BOLD : Typeface.NORMAL));
        return p;
    }

    private static StaticLayout lay(String s, TextPaint p, int w, TextDirectionHeuristic dir) {
        return StaticLayout.Builder.obtain(s, 0, s.length(), p, w)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setTextDirection(dir)
                .setLineSpacing(0, 1.18f)
                .setIncludePad(false)
                .build();
    }

    /** json: {rtl:bool, name:"file.pdf", footer:"...", blocks:[{k:"title|sub|h|h3|p|li|kv", t:"...", v:"..."}]} */
    static String makePdf(Context c, String json) {
        try {
            JSONObject o = new JSONObject(json);
            boolean rtl = o.optBoolean("rtl");
            TextDirectionHeuristic dir = rtl ? TextDirectionHeuristics.RTL : TextDirectionHeuristics.LTR;
            String name = safeName(o.optString("name", "report.pdf"));
            String footer = o.optString("footer", "Health");
            JSONArray bl = o.getJSONArray("blocks");
            PdfDocument doc = new PdfDocument();
            int cw = W - 2 * M;
            int[] pageNo = {0};
            PdfDocument.Page[] page = {null};
            float y;

            TextPaint pTitle = paint(22, true, Color.WHITE), pSub = paint(11, false, Color.rgb(210, 210, 210));
            TextPaint pH = paint(14, true, BRAND), pH3 = paint(11.5f, true, INK), pP = paint(10.5f, false, INK);
            TextPaint pKey = paint(10.5f, false, MUTED), pVal = paint(10.5f, true, INK), pFoot = paint(8.5f, false, MUTED);
            Paint line = new Paint(); line.setColor(LINE); line.setStrokeWidth(0.8f);
            Paint band = new Paint(); band.setColor(BRAND);

            // header contents
            String title = "", sub = "";
            for (int i = 0; i < bl.length(); i++) {
                JSONObject b = bl.getJSONObject(i);
                if ("title".equals(b.optString("k"))) title = b.optString("t");
                if ("sub".equals(b.optString("k")) && sub.isEmpty()) sub = b.optString("t");
            }

            page[0] = newPage(doc, ++pageNo[0]);
            Canvas cv = page[0].getCanvas();
            StaticLayout lt = lay(title, pTitle, cw, dir), ls = lay(sub, pSub, cw, dir);
            float bandH = 28 + lt.getHeight() + 6 + ls.getHeight() + 24;
            cv.drawRect(0, 0, W, bandH, band);
            cv.save(); cv.translate(M, 28); lt.draw(cv); cv.translate(0, lt.getHeight() + 6); ls.draw(cv); cv.restore();
            y = bandH + 18;

            for (int i = 0; i < bl.length(); i++) {
                JSONObject b = bl.getJSONObject(i);
                String k = b.optString("k"), t = b.optString("t");
                if ("title".equals(k) || "sub".equals(k)) continue;
                float before = 0;
                StaticLayout L, L2 = null;
                int indent = 0;
                switch (k) {
                    case "h": before = 16; L = lay(t, pH, cw, dir); break;
                    case "h3": before = 10; L = lay(t, pH3, cw, dir); break;
                    case "li": before = 3; indent = 12; L = lay(t, pP, cw - indent, dir); break;
                    case "kv":
                        before = 4;
                        L = lay(t, pKey, cw / 2 - 8, dir);
                        L2 = lay(b.optString("v"), pVal, cw / 2 - 8, dir);
                        break;
                    default: before = 5; L = lay(t, pP, cw, dir);
                }
                float hgt = Math.max(L.getHeight(), L2 != null ? L2.getHeight() : 0) + ("h".equals(k) ? 8 : 0);
                if (y + before + hgt > H - M - 18) {
                    drawFooter(page[0].getCanvas(), footer, pageNo[0], pFoot, dir);
                    doc.finishPage(page[0]);
                    page[0] = newPage(doc, ++pageNo[0]);
                    y = M;
                    before = 0;
                }
                cv = page[0].getCanvas();
                y += before;
                cv.save();
                if ("kv".equals(k)) {
                    // key on the reading-start side, value on the other side
                    float keyX = rtl ? M + cw / 2f + 8 : M;
                    float valX = rtl ? M : M + cw / 2f + 8;
                    cv.translate(keyX, y); L.draw(cv); cv.restore(); cv.save();
                    cv.translate(valX, y); L2.draw(cv);
                    cv.restore();
                    float ly = y + hgt + 3;
                    cv.drawLine(M, ly, W - M, ly, line);
                    y += hgt + 4;
                    continue;
                }
                if ("li".equals(k)) {
                    Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG); dot.setColor(BRAND);
                    float dx = rtl ? W - M - 4 : M + 4;
                    cv.drawCircle(dx, y + pP.getTextSize() * 0.62f, 2.2f, dot);
                    cv.translate(rtl ? M : M + indent, y);
                } else cv.translate(M, y);
                L.draw(cv);
                cv.restore();
                if ("h".equals(k)) cv.drawLine(M, y + L.getHeight() + 4, W - M, y + L.getHeight() + 4, line);
                y += hgt;
            }
            drawFooter(page[0].getCanvas(), footer, pageNo[0], pFoot, dir);
            doc.finishPage(page[0]);
            try (FileOutputStream out = new FileOutputStream(new File(dir(c), name))) { doc.writeTo(out); }
            doc.close();
            return name;
        } catch (Exception e) {
            return "";
        }
    }

    private static PdfDocument.Page newPage(PdfDocument d, int n) {
        return d.startPage(new PdfDocument.PageInfo.Builder(W, H, n).create());
    }

    private static void drawFooter(Canvas cv, String text, int n, TextPaint p, TextDirectionHeuristic dir) {
        String s = text + "  ·  " + n;
        StaticLayout l = StaticLayout.Builder.obtain(s, 0, s.length(), p, W - 2 * M)
                .setAlignment(Layout.Alignment.ALIGN_CENTER).setTextDirection(dir).build();
        cv.save(); cv.translate(M, H - M + 6); l.draw(cv); cv.restore();
    }

    /** API 29+: copy to Downloads/Health. Returns true when saved. */
    static boolean saveToDownloads(Context c, String name) {
        if (Build.VERSION.SDK_INT < 29) return false;
        File f = new File(dir(c), safeName(name));
        if (!f.exists()) return false;
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, f.getName());
            v.put(MediaStore.MediaColumns.MIME_TYPE, mime(f.getName()));
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Health");
            Uri u = c.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (u == null) return false;
            copy(f, c.getContentResolver().openOutputStream(u));
            return true;
        } catch (Exception e) { return false; }
    }

    static void copy(File f, OutputStream out) throws Exception {
        try (InputStream in = new FileInputStream(f); OutputStream o = out) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
        }
    }
}
