package org.hermesmobile.app;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import java.io.FileNotFoundException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/** Private test companion. Grant real read permissions to synthetic identifiers without sharing any file. */
public final class ShareGrantFixtureProvider extends ContentProvider {
    private static final String TARGET = "org.hermesmobile.app.debug";
    private static final String AUTHORITY = "org.hermesmobile.app.test.sharegrant";
    private static final AtomicInteger OPENS = new AtomicInteger();

    static Bundle control(Context context, String caller, String method, String requestedId) {
        int uid = Binder.getCallingUid();
        if (!TARGET.equals(caller) || !(TARGET + ".test").equals(context.getPackageName()) ||
                uid == Process.myUid() ||
                context.getPackageManager().checkSignatures(uid, Process.myUid()) != PackageManager.SIGNATURE_MATCH) {
            throw new SecurityException("Only the instrumented debug app can use this fixture");
        }
        long token = Binder.clearCallingIdentity();
        try {
            Bundle result = new Bundle();
            if ("share-grant".equals(method)) {
                Uri uri = link(UUID.randomUUID());
                context.grantUriPermission(TARGET, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                result.putString("uri", uri.toString());
            } else if ("share-revoke".equals(method)) {
                context.revokeUriPermission(link(UUID.fromString(requestedId)), Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } else if (!"share-check".equals(method)) {
                throw new IllegalArgumentException("Unknown fixture request");
            }
            result.putInt("opens", OPENS.get());
            return result;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private static Uri link(UUID id) {
        return new Uri.Builder().scheme("content").authority(AUTHORITY).appendPath(id.toString()).build();
    }

    @Override public boolean onCreate() { return true; }
    @Override public String getType(Uri uri) { return "image/png"; }
    @Override public Cursor query(Uri uri, String[] columns, String where, String[] args, String order) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String where, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String where, String[] args) { throw new UnsupportedOperationException(); }
    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        OPENS.incrementAndGet();
        throw new FileNotFoundException("Navigation must never open a shared file");
    }
}
