package dev.macmover.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import dev.macmover.relay.Relay;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/** Foreground service that keeps the relay alive with the screen off. */
public final class RelayService extends Service {
  static final String ACTION_START = "dev.macmover.START";
  static final String ACTION_STOP = "dev.macmover.STOP";
  static final int PORT = 7177;
  private static final String CHANNEL_RUN = "relay";
  private static final String CHANNEL_PAIR = "pairing";
  private static final int NOTE_RUN = 1;

  private Relay relay;
  private PowerManager.WakeLock wakeLock;
  private WifiManager.WifiLock wifiLock;

  @Override public IBinder onBind(Intent intent) { return null; }

  @Override public int onStartCommand(Intent intent, int flags, int startId) {
    String action = intent == null ? ACTION_START : intent.getAction();
    if (ACTION_STOP.equals(action)) {
      shutdown();
      stopSelf();
      return START_NOT_STICKY;
    }
    createChannels();
    Notification n = runningNotification("Starting...");
    if (Build.VERSION.SDK_INT >= 34) {
      startForeground(NOTE_RUN, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
    } else {
      startForeground(NOTE_RUN, n);
    }
    if (relay == null) startRelay();
    return START_STICKY;
  }

  private void startRelay() {
    RelayState state = RelayState.get(this);
    Relay.Approver approver = (name, check, fp, timeoutMs) -> {
      RelayState.Pending p = state.addPending(name, check, fp);
      showPairingNotification(p);
      try {
        return state.await(p, timeoutMs);
      } finally {
        getSystemService(NotificationManager.class).cancel(1000 + p.id);
      }
    };
    Relay.Files files = name -> {
      if (!name.equals("mover.mjs") && !name.equals("agent.md")) return null;
      try (InputStream in = getAssets().open(name)) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
      }
    };
    Relay.Listener listener = new Relay.Listener() {
      @Override public void log(String line) { state.log(line); }
      @Override public void transferStarted(String from, String to) {
        state.activeTransfer = from + " → " + to;
        updateNotification();
      }
      @Override public void transferEnded(String from, String to, long up, long down) {
        state.activeTransfer = null;
        updateNotification();
      }
    };
    relay = new Relay(PORT, Build.MODEL, state.allowlist, approver, files, listener);
    if (DownloadsStore.supported()) {
      try {
        relay.setPhoneFiles(new dev.macmover.relay.PhoneFiles(state.phoneIdentity(), new DownloadsStore(this), listener));
      } catch (IOException | java.security.GeneralSecurityException e) {
        state.log("phone files off: " + e.getMessage());
      }
    }
    try {
      relay.start();
      state.relay = relay;
      state.running = true;
      acquireLocks();
      updateNotification();
      ticker.postDelayed(tick, 2000);
    } catch (IOException e) {
      state.log("cannot start: " + e.getMessage());
      relay = null;
      stopSelf();
    }
    state.changed();
  }

  private void acquireLocks() {
    PowerManager pm = getSystemService(PowerManager.class);
    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "macmover:relay");
    wakeLock.acquire();
    WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
    int mode = Build.VERSION.SDK_INT >= 29 ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
    wifiLock = wm.createWifiLock(mode, "macmover:relay");
    wifiLock.acquire();
  }

  /** Refreshes the notification's progress while transfers run, so it shows on the lock screen. */
  private final android.os.Handler ticker = new android.os.Handler(android.os.Looper.getMainLooper());
  private final Runnable tick = new Runnable() {
    @Override public void run() {
      if (relay == null) return;
      if (!relay.activeTransfers().isEmpty()) updateNotification();
      ticker.postDelayed(this, 2000);
    }
  };

  private void shutdown() {
    ticker.removeCallbacks(tick);
    if (relay != null) relay.stop();
    relay = null;
    RelayState.get(this).relay = null;
    if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
    if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
    RelayState state = RelayState.get(this);
    state.running = false;
    state.activeTransfer = null;
    state.log("relay stopped");
  }

  @Override public void onDestroy() {
    shutdown();
    super.onDestroy();
  }

  private void createChannels() {
    NotificationManager nm = getSystemService(NotificationManager.class);
    nm.createNotificationChannel(new NotificationChannel(CHANNEL_RUN, "Relay running", NotificationManager.IMPORTANCE_LOW));
    nm.createNotificationChannel(new NotificationChannel(CHANNEL_PAIR, "Pairing requests", NotificationManager.IMPORTANCE_HIGH));
  }

  private PendingIntent openApp() {
    Intent i = new Intent(this, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
    return PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
  }

  private Notification runningNotification(String text, int percent) {
    Intent stop = new Intent(this, RelayService.class).setAction(ACTION_STOP);
    PendingIntent stopPi = PendingIntent.getService(this, 1, stop, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    Notification.Builder b = new Notification.Builder(this, CHANNEL_RUN)
        .setSmallIcon(R.drawable.ic_stat_mover)
        .setContentTitle("Mac Mover relay")
        .setContentText(text.replace('\n', ' '))
        .setStyle(new Notification.BigTextStyle().bigText(text))
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(openApp())
        .addAction(new Notification.Action.Builder(null, "Stop", stopPi).build());
    if (percent != Integer.MIN_VALUE) b.setProgress(100, Math.max(0, percent), percent < 0);
    return b.build();
  }

  private Notification runningNotification(String text) { return runningNotification(text, Integer.MIN_VALUE); }

  private void updateNotification() {
    RelayState state = RelayState.get(this);
    java.util.List<Relay.Transfer> active = relay == null ? java.util.Collections.emptyList() : relay.activeTransfers();
    Notification n;
    if (!active.isEmpty()) {
      n = runningNotification(state.progress.describe(active), Progress.percent(active.get(0)));
    } else {
      n = runningNotification("Listening on " + String.join(", ", Net.addresses(this)) + " port " + PORT);
    }
    getSystemService(NotificationManager.class).notify(NOTE_RUN, n);
  }

  private void showPairingNotification(RelayState.Pending p) {
    PendingIntent yes = PendingIntent.getBroadcast(this, 2 * p.id,
        ApprovalReceiver.intent(this, p.id, true), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    PendingIntent no = PendingIntent.getBroadcast(this, 2 * p.id + 1,
        ApprovalReceiver.intent(this, p.id, false), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    Notification n = new Notification.Builder(this, CHANNEL_PAIR)
        .setSmallIcon(R.drawable.ic_stat_mover)
        .setContentTitle("Pair \"" + p.name + "\"?")
        .setContentText("Approve only if the Mac shows check number " + p.check)
        .setStyle(new Notification.BigTextStyle().bigText(
            "Approve only if the Mac shows check number " + p.check + ".\nKey " + p.fingerprint))
        .setCategory(Notification.CATEGORY_CALL)
        .setContentIntent(openApp())
        .setAutoCancel(true)
        .addAction(new Notification.Action.Builder(null, "Approve", yes).build())
        .addAction(new Notification.Action.Builder(null, "Deny", no).build())
        .build();
    getSystemService(NotificationManager.class).notify(1000 + p.id, n);
  }
}
