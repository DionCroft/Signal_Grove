package org.hermesmobile.app;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.provider.DocumentsContract;
import android.provider.DocumentsProvider;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.UUID;

/** Main debug test companion only. Exposes no roots and accepts no paths or non-fixture files. */
public final class DocumentFixtureProvider extends DocumentsProvider {
    private static final String AUTHORITY = "org.hermesmobile.app.debug.test.documentfixture";
    private static final String TARGET = "org.hermesmobile.app.debug";
    private static final int GRANT = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private static File file;
    private static String id;
    private static int writes;

    // Called inside the test companion by its existing fixture RPC, never from a production component.
    static synchronized Bundle control(Context context, String caller, String method, String requestedId) {
        int uid = Binder.getCallingUid();
        if (!TARGET.equals(caller) || !(TARGET + ".test").equals(context.getPackageName()) ||
                uid == Process.myUid() ||
                context.getPackageManager().checkSignatures(uid, Process.myUid()) != PackageManager.SIGNATURE_MATCH) {
            throw new SecurityException("This fixture requires its own instrumented debug target");
        }
        long token = Binder.clearCallingIdentity();
        try {
            Bundle result = new Bundle();
            if ("document-create".equals(method)) {
                clear(context);
                file = File.createTempFile("synthetic-document-", ".txt", context.getCacheDir());
                id = UUID.randomUUID().toString();
                writes = 0;
                Uri uri = DocumentsContract.buildDocumentUri(AUTHORITY, id);
                context.grantUriPermission(TARGET, uri, GRANT);
                result.putString("uri", uri.toString());
            } else {
                if (id == null || !id.equals(requestedId)) throw new IllegalArgumentException("Unknown document");
                if ("document-revoke".equals(method)) {
                    context.revokeUriPermission(DocumentsContract.buildDocumentUri(AUTHORITY, id), GRANT);
                } else if ("document-check".equals(method)) {
                    result.putInt("writes", writes);
                    result.putLong("length", file.length());
                } else if ("document-close".equals(method)) {
                    clear(context);
                } else {
                    throw new IllegalArgumentException("Unknown fixture request");
                }
            }
            return result;
        } catch (IOException e) {
            throw new IllegalStateException("Fixture file unavailable");
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private static void clear(Context context) throws IOException {
        if (id != null) context.revokeUriPermission(DocumentsContract.buildDocumentUri(AUTHORITY, id), GRANT);
        if (file != null && file.exists() && !file.delete()) throw new IOException("Fixture cleanup failed");
        id = null;
        file = null;
    }

    @Override public boolean onCreate() { return true; }

    @Override public Cursor queryRoots(String[] projection) {
        return new MatrixCursor(projection == null ? new String[] { DocumentsContract.Root.COLUMN_ROOT_ID } : projection);
    }

    @Override public Cursor queryDocument(String key, String[] projection) throws FileNotFoundException {
        throw new FileNotFoundException();
    }

    @Override public Cursor queryChildDocuments(String key, String[] projection, String sort) throws FileNotFoundException {
        throw new FileNotFoundException();
    }

    @Override public ParcelFileDescriptor openDocument(String key, String mode, CancellationSignal signal)
            throws FileNotFoundException {
        synchronized (DocumentFixtureProvider.class) {
            if (id == null || !id.equals(key)) throw new FileNotFoundException();
            if ("r".equals(mode)) return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
            if (!"rw".equals(mode)) throw new FileNotFoundException();
            writes++;
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE);
        }
    }
}
