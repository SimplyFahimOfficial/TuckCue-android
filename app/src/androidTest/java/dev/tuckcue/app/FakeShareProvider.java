package dev.tuckcue.app;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.OperationCanceledException;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Stands in for another app:
 * {@code content://dev.tuckcue.testshare/<behaviour>/<name>}: ok, denied, missing, slow, stall, cooperative,
 * trickle and bounded, plus truncation cases: short (a pipe that ends after 3 of a reported 10 bytes),
 * shortbounded (a descriptor declaring 10 bytes that ends after 3), empty, unknownpipe (a complete pipe
 * with no reported size), bigger and smaller (a complete file whose reported size is wrong).
 * {@code getType(.../release/x)} lets stalled calls return; {@code .../signalled/x} reports whether a
 * cooperative open was told to cancel.
 * Java on purpose. It runs in the test APK's own process, which has no Kotlin runtime.
 */
public class FakeShareProvider extends ContentProvider {
    private static volatile CountDownLatch release = new CountDownLatch(1);
    private static volatile boolean signalled;
    private static final List<ParcelFileDescriptor> OPEN_WRITERS = new ArrayList<>();

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public String getType(Uri uri) {
        String behaviour = uri.getPathSegments().get(0);
        if (behaviour.equals("signalled")) return signalled ? "yes" : "no";
        if (behaviour.equals("release")) {
            release.countDown();
            release = new CountDownLatch(1);
            closeWriters();
            return "released";
        }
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
        cursor.addRow(new Object[] {uri.getLastPathSegment(), reportedSize(uri)});
        return cursor;
    }

    private static Long reportedSize(Uri uri) {
        switch (uri.getPathSegments().get(0)) {
            case "short":
            case "shortbounded":
                return 10L;
            case "unknownpipe":
                return null;
            case "bigger":
                return content(uri).length + 1000L;
            case "smaller":
                return 1L;
            default:
                return (long) content(uri).length;
        }
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        String behaviour = uri.getPathSegments().get(0);
        if (behaviour.equals("denied")) throw new SecurityException("synthetic denial");
        if (behaviour.equals("missing")) throw new FileNotFoundException("synthetic");
        if (behaviour.equals("slow")) android.os.SystemClock.sleep(15_000);
        // Long enough for a script to kill TuckCue while it is still opening this file.
        if (behaviour.equals("stall")) await();
        if (behaviour.equals("trickle")) return trickle();
        if (behaviour.equals("short")) return endedPipe(3);
        if (behaviour.equals("unknownpipe")) return endedPipe(content(uri).length);
        File file = new File(getContext().getCacheDir(), uri.getLastPathSegment());
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(content(uri));
        } catch (IOException e) {
            throw new FileNotFoundException(e.getMessage());
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    /** Honours cancellation the way a document provider does. */
    @Override
    public AssetFileDescriptor openTypedAssetFile(Uri uri, String filter, Bundle options, CancellationSignal signal)
            throws FileNotFoundException {
        // Declares three bytes, sends them and keeps the pipe open: the length marks the end.
        if (uri.getPathSegments().get(0).equals("bounded")) return new AssetFileDescriptor(trickle(), 0, 3);
        if (uri.getPathSegments().get(0).equals("shortbounded")) return new AssetFileDescriptor(endedPipe(3), 0, 10);
        if (!uri.getPathSegments().get(0).equals("cooperative")) return super.openTypedAssetFile(uri, filter, options, signal);
        signalled = false;
        for (int i = 0; i < 1800 && !signal.isCanceled(); i++) android.os.SystemClock.sleep(100);
        signalled = signal.isCanceled();
        throw new OperationCanceledException();
    }

    private static void await() {
        try {
            release.await(180, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** A pipe that delivers [count] bytes and then ends. */
    private static ParcelFileDescriptor endedPipe(int count) throws FileNotFoundException {
        try {
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            try (FileOutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                out.write(new byte[count]);
            }
            return pipe[0];
        } catch (IOException e) {
            throw new FileNotFoundException(e.getMessage());
        }
    }

    /** A pipe that delivers a few bytes and then stays open and silent. */
    private static synchronized ParcelFileDescriptor trickle() throws FileNotFoundException {
        try {
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            new FileOutputStream(pipe[1].getFileDescriptor()).write(new byte[] {1, 2, 3});
            OPEN_WRITERS.add(pipe[1]);
            return pipe[0];
        } catch (IOException e) {
            throw new FileNotFoundException(e.getMessage());
        }
    }

    private static synchronized void closeWriters() {
        for (ParcelFileDescriptor writer : OPEN_WRITERS) {
            try {
                writer.close();
            } catch (IOException ignored) {
                // Already gone.
            }
        }
        OPEN_WRITERS.clear();
    }

    private static byte[] content(Uri uri) {
        if (uri.getPathSegments().get(0).equals("empty")) return new byte[0];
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
