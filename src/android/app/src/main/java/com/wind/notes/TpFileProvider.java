package com.wind.notes;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * Telepic 拍照专用文件提供者（自研极简版，替代 androidx FileProvider——
 * 本工程手工管线只有 android.jar）。把 content://com.wind.notes.fileprovider/<name>
 * 映射到 files/plugins/telepic/<name>，供系统相机经 EXTRA_OUTPUT 直写照片文件。
 * 仅单段文件名，强制规范路径包含校验，防目录穿越。
 */
public class TpFileProvider extends ContentProvider {
    public static final String AUTH = "com.wind.notes.fileprovider";

    public static Uri uriFor(String name) {
        return new Uri.Builder().scheme("content").authority(AUTH).appendPath(name).build();
    }

    /** 导出留存文件：content://…/exports/<name> → files/exports/<name>（v0.38.1） */
    public static Uri uriForExport(String name) {
        return new Uri.Builder().scheme("content").authority(AUTH).appendPath("exports").appendPath(name).build();
    }

    /** 在线更新安装包：content://…/updates/<name> → files/updates/<name>（v1.8.233） */
    public static Uri uriForUpdate(String name) {
        return new Uri.Builder().scheme("content").authority(AUTH).appendPath("updates").appendPath(name).build();
    }

    private File baseDir() {
        return new File(new File(getContext().getFilesDir(), "plugins"), "telepic");
    }

    private File resolve(Uri uri) throws FileNotFoundException {
        String name = uri.getLastPathSegment();
        if (name == null || name.contains("/") || name.contains("..")) throw new FileNotFoundException("bad name");
        java.util.List<String> segs = uri.getPathSegments();
        File dir;
        if (segs.size() == 2 && "exports".equals(segs.get(0))) {
            dir = new File(getContext().getFilesDir(), "exports");
        } else if (segs.size() == 2 && "updates".equals(segs.get(0))) {
            dir = new File(getContext().getFilesDir(), "updates");
        } else {
            dir = baseDir();
        }
        if (!dir.exists()) dir.mkdirs();
        File f = new File(dir, name);
        try {
            String baseCanon = dir.getCanonicalPath();
            String prefix = baseCanon.endsWith(File.separator) ? baseCanon : baseCanon + File.separator;
            if (!f.getCanonicalPath().startsWith(prefix)) throw new FileNotFoundException("escape");
        } catch (java.io.IOException e) {
            throw new FileNotFoundException("io");
        }
        return f;
    }

    @Override
    public boolean onCreate() { return true; }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File f = resolve(uri);
        int m = ParcelFileDescriptor.MODE_READ_ONLY;
        if (mode != null && mode.indexOf('w') >= 0) {
            m = ParcelFileDescriptor.MODE_READ_WRITE | ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_TRUNCATE;
        }
        return ParcelFileDescriptor.open(f, m);
    }

    @Override
    public String getType(Uri uri) {
        String n = uri.getLastPathSegment();
        if (n != null && n.endsWith(".apk")) return "application/vnd.android.package-archive";
        if (n != null && n.endsWith(".pdf")) return "application/pdf";
        if (n != null && n.endsWith(".png")) return "image/png";
        return "image/jpeg";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        try {
            File f = resolve(uri);
            String[] cols = (projection != null && projection.length > 0)
                    ? projection
                    : new String[]{ android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE };
            android.database.MatrixCursor cur = new android.database.MatrixCursor(cols, 1);
            Object[] row = new Object[cols.length];
            for (int i = 0; i < cols.length; i++) {
                if (android.provider.OpenableColumns.DISPLAY_NAME.equals(cols[i])) row[i] = f.getName();
                else if (android.provider.OpenableColumns.SIZE.equals(cols[i])) row[i] = f.length();
                else row[i] = null;
            }
            cur.addRow(row);
            return cur;
        } catch (Throwable e) {
            return null;
        }
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) { return null; }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { return 0; }
}
