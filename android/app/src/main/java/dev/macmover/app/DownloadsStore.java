package dev.macmover.app;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import dev.macmover.relay.PhoneFiles;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * The phone's Download/Mac Mover folder through MediaStore, so files land where the Files app and
 * other apps find them, with no storage permission. Android 10 or later: MediaStore.Downloads does
 * not exist before it. Android shows this app only the files it wrote itself; files from other apps
 * get here by sharing them to Mac Mover, which copies them in.
 */
final class DownloadsStore implements PhoneFiles.FileStore {
  static final String FOLDER = "Download/Mac Mover/";

  private final ContentResolver cr;

  DownloadsStore(Context context) { this.cr = context.getApplicationContext().getContentResolver(); }

  static boolean supported() { return Build.VERSION.SDK_INT >= 29; }

  private static void requireSupported() throws IOException {
    if (!supported()) throw new IOException("phone files need Android 10 or later");
  }

  private static Uri collection() { return MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY); }

  @Override public List<PhoneFiles.Entry> list() throws IOException {
    requireSupported();
    List<PhoneFiles.Entry> out = new ArrayList<>();
    String[] cols = {MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED};
    try (Cursor c = cr.query(collection(), cols,
        MediaStore.MediaColumns.RELATIVE_PATH + "=? AND " + MediaStore.MediaColumns.IS_PENDING + "=0",
        new String[] {FOLDER}, MediaStore.MediaColumns.DISPLAY_NAME + " ASC")) {
      while (c != null && c.moveToNext()) {
        out.add(new PhoneFiles.Entry(c.getString(0), c.getLong(1), c.getLong(2) * 1000L));
      }
    }
    return out;
  }

  /** The row for a name list() returned, or null. */
  private Uri find(String name) {
    try (Cursor c = cr.query(collection(), new String[] {MediaStore.MediaColumns._ID},
        MediaStore.MediaColumns.RELATIVE_PATH + "=? AND " + MediaStore.MediaColumns.DISPLAY_NAME + "=? AND "
            + MediaStore.MediaColumns.IS_PENDING + "=0",
        new String[] {FOLDER, name}, null)) {
      if (c != null && c.moveToFirst()) return ContentUris.withAppendedId(collection(), c.getLong(0));
    }
    return null;
  }

  @Override public PhoneFiles.Upload create(String name) throws IOException {
    requireSupported();
    ContentValues v = new ContentValues();
    v.put(MediaStore.MediaColumns.DISPLAY_NAME, PhoneFiles.safeName(name));
    v.put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER);
    v.put(MediaStore.MediaColumns.IS_PENDING, 1);
    Uri uri = cr.insert(collection(), v);
    if (uri == null) throw new IOException("cannot create " + name + " in " + FOLDER);
    OutputStream os = cr.openOutputStream(uri, "w");
    if (os == null) { cr.delete(uri, null, null); throw new IOException("cannot write " + name); }
    return new PhoneFiles.Upload() {
      @Override public OutputStream out() { return os; }
      @Override public String commit() throws IOException {
        ContentValues done = new ContentValues();
        done.put(MediaStore.MediaColumns.IS_PENDING, 0);
        cr.update(uri, done, null, null);
        // Android may have renamed it ("a (1).txt") when the name was taken.
        try (Cursor c = cr.query(uri, new String[] {MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null)) {
          if (c != null && c.moveToFirst()) return c.getString(0);
        }
        return name;
      }
      @Override public void abort() { cr.delete(uri, null, null); }
    };
  }

  @Override public InputStream open(String name) throws IOException {
    requireSupported();
    Uri uri = find(name);
    return uri == null ? null : cr.openInputStream(uri);
  }
}
