package dev.macmover.app;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.widget.Toast;
import dev.macmover.relay.PhoneFiles;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * "Share to Mac Mover": copies the shared files into Download/Mac Mover, where a paired Mac lists
 * and fetches them with `mover phone ls` / `get`. The copy starts at once, because the permission
 * to read a shared file can end when this screen does.
 */
public final class ShareActivity extends Activity {
  @Override protected void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    List<Uri> uris = new ArrayList<>();
    Intent in = getIntent();
    if (Intent.ACTION_SEND.equals(in.getAction())) {
      Uri u = in.getParcelableExtra(Intent.EXTRA_STREAM);
      if (u != null) uris.add(u);
    } else if (Intent.ACTION_SEND_MULTIPLE.equals(in.getAction())) {
      ArrayList<Uri> list = in.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
      if (list != null) uris.addAll(list);
    }
    if (uris.isEmpty() || !DownloadsStore.supported()) {
      Toast.makeText(this, uris.isEmpty() ? "Nothing to share" : "Phone files need Android 10 or later", Toast.LENGTH_LONG).show();
      finish();
      return;
    }
    RelayState state = RelayState.get(this);
    DownloadsStore store = new DownloadsStore(this);
    new Thread(() -> {
      int ok = 0;
      String last = "";
      for (Uri u : uris) {
        String name = displayName(u);
        try (InputStream is = getContentResolver().openInputStream(u)) {
          if (is == null) throw new java.io.IOException("cannot read " + name);
          PhoneFiles.Upload up = store.create(name);
          try {
            byte[] buf = new byte[64 * 1024];
            for (int n; (n = is.read(buf)) > 0; ) up.out().write(buf, 0, n);
            up.out().close();
            last = up.commit();
            ok++;
            state.log("shared " + last + " for the Macs");
          } catch (Exception e) {
            try { up.out().close(); } catch (Exception ignored) {}
            up.abort();
            throw e;
          }
        } catch (Exception e) {
          state.log("could not share " + name + ": " + e.getMessage());
        }
      }
      state.changed();
      final int n = ok;
      final String one = last;
      runOnUiThread(() -> {
        Toast.makeText(this, n == 0 ? "Could not share that" : n == 1 ? "Ready for your Macs: " + one
            : n + " files ready for your Macs", Toast.LENGTH_LONG).show();
        finish();
      });
    }, "mover-share").start();
  }

  private String displayName(Uri u) {
    try (Cursor c = getContentResolver().query(u, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
      if (c != null && c.moveToFirst() && c.getString(0) != null) return c.getString(0);
    } catch (Exception ignored) {
      // fall back to the path's last part
    }
    String p = u.getLastPathSegment();
    return p == null || p.isEmpty() ? "shared file" : p;
  }
}
