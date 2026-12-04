package com.mohamed.health;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/** Read-only access to generated report files so other apps can open or share them. */
public class ReportProvider extends ContentProvider {
    static final String AUTH = "com.mohamed.health.reports";

    static Uri uriFor(String name) { return Uri.parse("content://" + AUTH + "/" + Uri.encode(name)); }

    private File fileFor(Uri uri) throws FileNotFoundException {
        String n = ReportFiles.safeName(uri.getLastPathSegment());
        File f = new File(ReportFiles.dir(getContext()), n);
        if (!f.exists()) throw new FileNotFoundException(n);
        return f;
    }

    @Override public boolean onCreate() { return true; }

    @Override public String getType(Uri uri) { return ReportFiles.mime(String.valueOf(uri.getLastPathSegment())); }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        return ParcelFileDescriptor.open(fileFor(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(Uri uri, String[] proj, String sel, String[] args, String sort) {
        MatrixCursor c = new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        try {
            File f = fileFor(uri);
            c.addRow(new Object[]{f.getName(), f.length()});
        } catch (Exception ignored) { }
        return c;
    }

    @Override public Uri insert(Uri uri, ContentValues v) { return null; }
    @Override public int delete(Uri uri, String s, String[] a) { return 0; }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { return 0; }
}
