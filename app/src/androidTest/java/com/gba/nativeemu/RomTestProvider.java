package com.gba.nativeemu;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

// This component runs in the test APK's own process, without the target APK's
// Kotlin runtime. Keep the provider independent of target-app dependencies.
public class RomTestProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }
    @Override public String getType(Uri uri) { return "application/octet-stream"; }
    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
        throw new UnsupportedOperationException("ROM import must not depend on a display-name query");
    }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] args) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { return 0; }
    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        final ParcelFileDescriptor[] pipe;
        try { pipe = ParcelFileDescriptor.createPipe(); }
        catch (IOException e) { throw new FileNotFoundException(e.toString()); }
        new Thread(() -> {
            try (ParcelFileDescriptor.AutoCloseOutputStream output = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                if ("slow".equals(uri.getLastPathSegment())) SystemClock.sleep(2500);
                byte[] rom = new byte[4096];
                rom[0] = 0x2E; rom[3] = (byte) 0xEA; rom[0xB2] = (byte) 0x96;
                byte[] title = "IMPORT TEST".getBytes(StandardCharsets.US_ASCII);
                System.arraycopy(title, 0, rom, 0xA0, title.length);
                rom[0xC0] = (byte) 0xFE; rom[0xC1] = (byte) 0xFF;
                rom[0xC2] = (byte) 0xFF; rom[0xC3] = (byte) 0xEA;
                output.write(rom);
            } catch (IOException ignored) { }
        }, "ROM-provider-fixture").start();
        return pipe[0];
    }
}
