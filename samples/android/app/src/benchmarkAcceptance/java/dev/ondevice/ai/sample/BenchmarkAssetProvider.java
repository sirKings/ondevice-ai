package dev.ondevice.ai.sample;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.OsConstants;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileNotFoundException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Standalone TEST-process component. Dependencies are Android and Java framework classes only. */
public final class BenchmarkAssetProvider extends ContentProvider {
    private static final String HOST = "dev.ondevice.ai.sample.testhost";
    private static final String TEST = HOST + ".test";
    private static final String AUTHORITY = TEST + ".benchmark-files";
    private static final Set<String> NAMES = new HashSet<>(Arrays.asList(
            "model.litertlm", "conversion-card.md", "upstream-card.md", "LICENSE"));

    @Override
    public boolean onCreate() {
        Context owner = getContext();
        return owner != null && TEST.equals(owner.getPackageName())
                && (owner.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
    }

    private File checkedFile(Uri uri) throws FileNotFoundException {
        Context owner = getContext();
        if (owner == null) throw new SecurityException("Benchmark provider unavailable");
        boolean allowed;
        try {
            allowed = TEST.equals(owner.getPackageName())
                    && Binder.getCallingUid() == owner.getPackageManager().getApplicationInfo(HOST, 0).uid
                    && owner.getPackageManager().checkSignatures(HOST, TEST) == PackageManager.SIGNATURE_MATCH;
        } catch (Exception ignored) {
            allowed = false;
        }
        if (!allowed) throw new SecurityException("Benchmark reader is not authorized");
        List<String> parts = uri.getPathSegments();
        if (!"content".equals(uri.getScheme()) || !AUTHORITY.equals(uri.getAuthority())
                || uri.getQuery() != null || uri.getFragment() != null || parts.size() != 2
                || !"weights".equals(parts.get(0)) || !NAMES.contains(parts.get(1))) {
            throw new FileNotFoundException("Unsupported benchmark asset");
        }
        File root = new File(owner.getFilesDir(), "benchmark-assets");
        File file = new File(root, parts.get(1));
        if (!root.isDirectory() || Files.isSymbolicLink(root.toPath())
                || !file.isFile() || Files.isSymbolicLink(file.toPath())) {
            throw new FileNotFoundException("Benchmark asset unavailable");
        }
        return file;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new SecurityException("Benchmark assets are read only");
        File file = checkedFile(uri);
        FileDescriptor descriptor = null;
        try {
            descriptor = Os.open(file.getPath(), OsConstants.O_RDONLY | OsConstants.O_CLOEXEC | OsConstants.O_NOFOLLOW, 0);
            if (!OsConstants.S_ISREG(Os.fstat(descriptor).st_mode)) {
                throw new FileNotFoundException("Unsupported benchmark asset");
            }
            return ParcelFileDescriptor.dup(descriptor);
        } catch (Exception ignored) {
            throw new FileNotFoundException("Benchmark asset unavailable");
        } finally {
            if (descriptor != null) {
                try {
                    Os.close(descriptor);
                } catch (Exception ignored) {
                    // Never expose filesystem/native error text across the provider boundary.
                }
            }
        }
    }

    @Override
    public String getType(Uri uri) throws IllegalArgumentException {
        try {
            checkedFile(uri);
        } catch (FileNotFoundException ignored) {
            throw new IllegalArgumentException("Unsupported benchmark asset");
        }
        return "application/octet-stream";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        throw new UnsupportedOperationException("Benchmark queries are unsupported");
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("Benchmark writes are unsupported");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("Benchmark writes are unsupported");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("Benchmark writes are unsupported");
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        throw new UnsupportedOperationException("Benchmark calls are unsupported");
    }
}
