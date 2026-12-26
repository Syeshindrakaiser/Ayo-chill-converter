package com.yohydrogen.app;

import android.app.*;
import android.content.*;
import android.database.Cursor;
import android.graphics.*;
import android.graphics.pdf.*;
import android.net.Uri;
import android.os.*;
import android.provider.*;
import android.text.*;
import android.widget.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.regex.*;
import java.util.zip.*;

public class MainActivity extends Activity {
    private TextView status;
    private Button pick;

    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(48, 96, 48, 48);
        TextView title = new TextView(this);
        title.setText("YO HYDROGEN\nOffline converter\n");
        title.setTextSize(24);
        pick = new Button(this);
        pick.setText("Choose file");
        status = new TextView(this);
        status.setText("Images, PDF, TXT, DOCX. Files never leave your phone.");
        root.addView(title); root.addView(pick); root.addView(status);
        setContentView(root);
        pick.setOnClickListener(v -> startActivityForResult(
            new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 1));
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        if (req != 1 || res != RESULT_OK || data == null) return;
        Uri uri = data.getData();
        String name = "file";
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst())
                name = c.getString(c.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME));
        }
        String low = name.toLowerCase(java.util.Locale.ROOT);
        String to = low.matches(".*\\.(jpg|jpeg|png|webp|bmp|txt)") ? "PDF"
                  : low.endsWith(".pdf") ? "PNG images"
                  : low.endsWith(".docx") ? "TXT" : null;
        if (to == null) { status.setText("Not supported on Android yet: " + name); return; }
        final String file = name;
        new AlertDialog.Builder(this).setTitle("Convert " + file)
            .setItems(new String[]{to}, (d, i) -> run(uri, file)).show();
    }

    private void run(Uri uri, String name) {
        pick.setEnabled(false);
        status.setText("Converting...");
        new Thread(() -> {
            String msg;
            try { convert(uri, name); msg = "Done. Saved in Downloads/YO HYDROGEN"; }
            catch (Exception | OutOfMemoryError e) { msg = "Failed: " + e.getMessage(); }
            String m = msg;
            runOnUiThread(() -> { status.setText(m); pick.setEnabled(true); });
        }).start();
    }

    private void convert(Uri uri, String name) throws Exception {
        if (Build.VERSION.SDK_INT < 29) throw new IOException("Android 10 or newer is required");
        String base = name.substring(0, name.lastIndexOf('.'));
        String low = name.toLowerCase(java.util.Locale.ROOT);
        if (low.endsWith(".pdf")) {
            try (ParcelFileDescriptor fd = getContentResolver().openFileDescriptor(uri, "r");
                 PdfRenderer r = new PdfRenderer(fd)) {
                for (int i = 0; i < r.getPageCount(); i++) {
                    try (PdfRenderer.Page p = r.openPage(i)) {
                        Bitmap bm = Bitmap.createBitmap(p.getWidth() * 2, p.getHeight() * 2, Bitmap.Config.ARGB_8888);
                        bm.eraseColor(Color.WHITE);
                        p.render(bm, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT);
                        ByteArrayOutputStream o = new ByteArrayOutputStream();
                        bm.compress(Bitmap.CompressFormat.PNG, 100, o);
                        save(base + "_page" + (i + 1) + ".png", "image/png", o.toByteArray());
                        bm.recycle();
                    }
                }
            }
        } else if (low.endsWith(".docx")) {
            save(base + ".txt", "text/plain", docxText(uri).getBytes(StandardCharsets.UTF_8));
        } else if (low.endsWith(".txt")) {
            byte[] raw;
            try (InputStream in = getContentResolver().openInputStream(uri)) { raw = readAll(in); }
            textPdf(base, new String(raw, StandardCharsets.UTF_8));
        } else {
            Bitmap bm = ImageDecoder.decodeBitmap(ImageDecoder.createSource(getContentResolver(), uri),
                (dec, info, src) -> {
                    dec.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                    int big = Math.max(info.getSize().getWidth(), info.getSize().getHeight());
                    if (big > 3000) dec.setTargetSampleSize((big + 2999) / 3000);
                });
            PdfDocument doc = new PdfDocument();
            PdfDocument.Page p = doc.startPage(new PdfDocument.PageInfo.Builder(bm.getWidth(), bm.getHeight(), 1).create());
            p.getCanvas().drawColor(Color.WHITE);
            p.getCanvas().drawBitmap(bm, 0, 0, null);
            doc.finishPage(p);
            savePdf(base, doc);
        }
    }

    private void textPdf(String base, String text) throws IOException {
        TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        paint.setTextSize(12);
        StaticLayout l = StaticLayout.Builder.obtain(text, 0, text.length(), paint, 451).build();
        PdfDocument doc = new PdfDocument();
        int line = 0, page = 1;
        do {
            int top = l.getLineTop(line), end = line;
            while (end < l.getLineCount() && l.getLineBottom(end) - top <= 698) end++;
            if (end == line) end++;
            PdfDocument.Page p = doc.startPage(new PdfDocument.PageInfo.Builder(595, 842, page++).create());
            Canvas c = p.getCanvas();
            c.translate(72, 72);
            c.clipRect(0, 0, 451, l.getLineBottom(end - 1) - top);
            c.translate(0, -top);
            l.draw(c);
            doc.finishPage(p);
            line = end;
        } while (line < l.getLineCount());
        savePdf(base, doc);
    }

    private String docxText(Uri uri) throws IOException {
        try (ZipInputStream z = new ZipInputStream(getContentResolver().openInputStream(uri))) {
            for (ZipEntry e; (e = z.getNextEntry()) != null; ) {
                if (!e.getName().equals("word/document.xml")) continue;
                String xml = new String(readAll(z), StandardCharsets.UTF_8);
                Matcher m = Pattern.compile("<w:t(?: [^>]*)?>([^<]*)</w:t>|</w:p>|<w:tab/>|<w:br/>").matcher(xml);
                StringBuilder s = new StringBuilder();
                while (m.find()) {
                    if (m.group(1) != null) s.append(m.group(1));
                    else s.append(m.group().equals("<w:tab/>") ? "\t" : "\n");
                }
                return s.toString().replace("&lt;", "<").replace("&gt;", ">")
                        .replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&");
            }
        }
        throw new IOException("Not a valid DOCX");
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int n; (n = in.read(buf)) > 0; ) o.write(buf, 0, n);
        return o.toByteArray();
    }

    private void savePdf(String base, PdfDocument doc) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        doc.writeTo(o);
        doc.close();
        save(base + ".pdf", "application/pdf", o.toByteArray());
    }

    private void save(String name, String mime, byte[] bytes) throws IOException {
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/YO HYDROGEN");
        Uri u = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (u == null) throw new IOException("Cannot create output file");
        try (OutputStream o = getContentResolver().openOutputStream(u)) { o.write(bytes); }
    }
}
