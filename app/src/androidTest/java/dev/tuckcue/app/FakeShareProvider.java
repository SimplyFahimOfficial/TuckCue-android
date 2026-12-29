package dev.tuckcue.app;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Stands in for another app: {@code content://dev.tuckcue.testshare/<ok|denied|missing|slow|stall>/<name>}.
 * Java on purpose. It runs in the test APK's own process, which has no Kotlin runtime.
 */
public class FakeShareProvider extends ContentProvider {
    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public String getType(Uri uri) {
        String name = uri.getLastPathSegment();
        if (name.endsWith(".png")) return "image/png";
        if (name.endsWith(".pdf")) return "application/pdf";
        if (name.endsWith(".m4a")) return "audio/mp4";
        if (name.endsWith(".mp4")) return "video/mp4";
        return "application/octet-stream";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        MatrixCursor cursor = new MatrixCursor(new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        cursor.addRow(new Object[] {uri.getLastPathSegment(), content(uri).length});
        return cursor;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        String behaviour = uri.getPathSegments().get(0);
        if (behaviour.equals("denied")) throw new SecurityException("synthetic denial");
        if (behaviour.equals("missing")) throw new FileNotFoundException("synthetic");
        if (behaviour.equals("slow")) android.os.SystemClock.sleep(15_000);
        // Long enough for a script to kill TuckCue while it is still opening this file.
        if (behaviour.equals("stall")) android.os.SystemClock.sleep(180_000);
        File file = new File(getContext().getCacheDir(), uri.getLastPathSegment());
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(content(uri));
        } catch (IOException e) {
            throw new FileNotFoundException(e.getMessage());
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    private static byte[] content(Uri uri) {
        return ("synthetic bytes of " + uri.getLastPathSegment()).getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] args) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] args) {
        return 0;
    }
}
