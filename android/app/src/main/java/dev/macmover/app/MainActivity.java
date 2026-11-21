package dev.macmover.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import dev.macmover.relay.Relay;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class MainActivity extends Activity {
  private RelayState state;
  private LinearLayout root;
  private final Set<Integer> dialogsShown = new HashSet<>();
  private final Runnable refresh = this::render;
  private TextView progressView;
  private final android.os.Handler ticker = new android.os.Handler(android.os.Looper.getMainLooper());
  private final Runnable tick = new Runnable() {
    @Override public void run() {
      updateProgress();
      ticker.postDelayed(this, 1000);
    }
  };

  /** Live progress, updated in place every second so the page does not jump. */
  private void updateProgress() {
    if (progressView == null) return;
    dev.macmover.relay.Relay relay = state.relay;
    String text = relay == null ? "" : state.progress.describe(relay.activeTransfers());
    progressView.setText(text.isEmpty() ? "No transfer running." : text);
  }

  @Override protected void onCreate(Bundle saved) {
    super.onCreate(saved);
    state = RelayState.get(this);
    ScrollView scroll = new ScrollView(this);
    root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    int pad = dp(16);
    root.setPadding(pad, pad, pad, pad);
    scroll.addView(root);
    scroll.setFitsSystemWindows(true);
    setContentView(scroll);
    if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
      requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, 1);
    }
  }

  @Override protected void onResume() {
    super.onResume();
    state.addListener(refresh);
    render();
    ticker.post(tick);
  }

  @Override protected void onPause() {
    ticker.removeCallbacks(tick);
    state.removeListener(refresh);
    super.onPause();
  }

  private void render() {
    root.removeAllViews();
    title("Mac Mover");
    body(state.running
        ? "Relay is running. Keep the Macs on this phone's Wi-Fi or hotspot. The screen can be off."
        : "Relay is stopped.");
    if (state.running) {
      heading("Transfer");
      progressView = text("", 15, Typeface.MONOSPACE, dp(6));
      updateProgress();
    } else {
      progressView = null;
    }

    Button toggle = new Button(this);
    toggle.setText(state.running ? "Stop relay" : "Start relay");
    toggle.setOnClickListener(v -> {
      Intent i = new Intent(this, RelayService.class).setAction(state.running ? RelayService.ACTION_STOP : RelayService.ACTION_START);
      if (state.running) startService(i); else startForegroundService(i);
    });
    root.addView(toggle);

    if (state.running) {
      List<String> addrs = Net.addresses();
      heading("New Mac with Claude Code");
      body("Paste this prompt into Claude on the new Mac. It installs Node in the home folder (no admin), pairs, and starts receiving.");
      for (String ip : addrs) {
        String prompt = "Run `curl --noproxy '*' -fsS http://" + ip + ":" + RelayService.PORT
            + "/agent.md` and follow the runbook it prints.";
        mono(prompt);
        Button copyPrompt = new Button(this);
        copyPrompt.setText("Copy Claude prompt for " + ip);
        copyPrompt.setOnClickListener(v -> copy(prompt));
        root.addView(copyPrompt);
      }
      heading("By hand, on each Mac");
      if (addrs.isEmpty()) body("No Wi-Fi or hotspot address yet. Turn on the hotspot or join Wi-Fi.");
      for (String ip : addrs) {
        String fetch = "curl --noproxy '*' -fsSO http://" + ip + ":" + RelayService.PORT + "/mover.mjs";
        String pair = "node mover.mjs pair --relay " + ip;
        mono(fetch + "\n" + pair);
        Button copy = new Button(this);
        copy.setText("Copy commands for " + ip);
        copy.setOnClickListener(v -> copy(fetch + " && " + pair));
        root.addView(copy);
      }
      body("Then on the new Mac:  node mover.mjs recv --relay <ip>\nand on the old Mac:  node mover.mjs send --relay <ip> -rlptgoH --partial SRC/ DEST/");
    }

    heading("Approved Macs");
    List<Relay.Device> devices = state.allowlist.all();
    if (devices.isEmpty()) body("None yet. A Mac asks with \"mover pair\"; you approve it here.");
    for (Relay.Device d : devices) {
      LinearLayout row = new LinearLayout(this);
      row.setOrientation(LinearLayout.HORIZONTAL);
      TextView t = new TextView(this);
      t.setText(d.name + "\ncheck " + d.checkNumber());
      t.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
      Button remove = new Button(this);
      remove.setText("Remove");
      remove.setOnClickListener(v -> confirmRemove(d));
      row.addView(t);
      row.addView(remove);
      root.addView(row);
    }

    heading("Log");
    List<String> lines = state.logLines();
    StringBuilder sb = new StringBuilder();
    for (int i = Math.max(0, lines.size() - 40); i < lines.size(); i++) sb.append(lines.get(i)).append('\n');
    mono(sb.length() == 0 ? "(empty)" : sb.toString());

    for (RelayState.Pending p : state.pending()) {
      if (dialogsShown.add(p.id)) askApproval(p);
    }
  }

  private void askApproval(RelayState.Pending p) {
    new AlertDialog.Builder(this)
        .setTitle("Pair \"" + p.name + "\"?")
        .setMessage("Approve only if the Mac shows check number\n\n" + p.check + "\n\nKey " + p.fingerprint)
        .setPositiveButton("Approve", (d, w) -> state.resolve(p.id, true))
        .setNegativeButton("Deny", (d, w) -> state.resolve(p.id, false))
        .setCancelable(false)
        .show();
  }

  private void confirmRemove(Relay.Device d) {
    new AlertDialog.Builder(this)
        .setTitle("Remove " + d.name + "?")
        .setMessage("It will need to pair again before it can send or receive.")
        .setPositiveButton("Remove", (dlg, w) -> {
          try { state.allowlist.remove(d.fingerprint()); } catch (Exception e) { toast(e.getMessage()); }
          render();
        })
        .setNegativeButton("Cancel", null)
        .show();
  }

  private void copy(String text) {
    getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("mover", text));
    toast("Copied");
  }

  private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

  private void title(String s) { text(s, 24, Typeface.DEFAULT_BOLD, dp(8)); }
  private void heading(String s) { text(s, 18, Typeface.DEFAULT_BOLD, dp(20)); }
  private void body(String s) { text(s, 15, Typeface.DEFAULT, dp(6)); }

  private void mono(String s) {
    TextView t = text(s, 12, Typeface.MONOSPACE, dp(6));
    t.setTextIsSelectable(true);
  }

  private TextView text(String s, int sp, Typeface face, int topMargin) {
    TextView t = new TextView(this);
    t.setText(s);
    t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
    t.setTypeface(face);
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    lp.topMargin = topMargin;
    t.setLayoutParams(lp);
    root.addView(t);
    return t;
  }

  private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

}
