package org.aircastify.app.device;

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
import java.io.InputStream;

/** Offers the samples as another app would. In Java, because this app's own process has no Kotlin library. */
public class Files extends ContentProvider {
    @Override
    public boolean onCreate() {
        return true;
    }

    private synchronized File file(Uri address) throws IOException {
        String name = address.getLastPathSegment();
        File file = new File(getContext().getFilesDir(), name);
        if (file.exists()) return file;
        File part = new File(file.getPath() + ".part");
        try (InputStream in = getContext().getAssets().open(name); FileOutputStream out = new FileOutputStream(part)) {
            byte[] buffer = new byte[1 << 16];
            for (int count; (count = in.read(buffer)) > 0; ) out.write(buffer, 0, count);
        }
        if (!part.renameTo(file)) throw new IOException();
        return file;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri address, String mode) throws FileNotFoundException {
        try {
            return ParcelFileDescriptor.open(file(address), ParcelFileDescriptor.MODE_READ_ONLY);
        } catch (IOException error) {
            throw new FileNotFoundException(address.toString());
        }
    }

    @Override
    public Cursor query(Uri address, String[] columns, String where, String[] values, String order) {
        if (columns == null) columns = new String[] {OpenableColumns.DISPLAY_NAME};
        MatrixCursor cursor = new MatrixCursor(columns);
        Object[] row = new Object[columns.length];
        for (int i = 0; i < row.length; i++) if (columns[i].equals(OpenableColumns.DISPLAY_NAME)) row[i] = address.getLastPathSegment();
        cursor.addRow(row);
        return cursor;
    }

    @Override
    public String getType(Uri address) {
        return address.getPath().endsWith(".torrent") ? "application/x-bittorrent" : "video/x-matroska";
    }

    @Override
    public Uri insert(Uri address, ContentValues values) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int delete(Uri address, String where, String[] values) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int update(Uri address, ContentValues values, String where, String[] arguments) {
        throw new UnsupportedOperationException();
    }
}
