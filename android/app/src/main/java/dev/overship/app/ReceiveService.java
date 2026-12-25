package dev.overship.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;

import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Keeps the phone "online" for Overship in the background: polls the laptop hub the app is
 * connected to, pops a notification with Accept / Decline for every incoming file, and — when you
 * tap Accept — downloads the file straight into Downloads. Runs as a foreground service with a
 * quiet persistent notification, so it survives the app being closed or the screen turning off.
 *
 * While MainActivity is on screen the service stands by: the app polls faster and shows its own
 * Accept / Decline pop-up instead.
 */
public class ReceiveService extends Service {
  public static final String ACTION_START = "dev.overship.app.action.START";
  public static final String ACTION_STOP = "dev.overship.app.action.STOP";
  public static final String ACTION_ACCEPT = "dev.overship.app.action.ACCEPT";
  public static final String ACTION_DECLINE = "dev.overship.app.action.DECLINE";
  public static final String EXTRA_OFFER = "offer";

  static final String CH_BG = "overship_bg";
  static final String CH_OFFERS = "overship_offers";
  static final String CH_DONE = "overship_done";
  static final String CH_PROGRESS = "overship_progress";
  static final int NOTIF_BG = 41001;
  static final int NOTIF_DL = 41002;
  static final int NOTIF_PROGRESS = 41003;

  /** True while MainActivity is on screen (it polls itself and shows its own pop-up). */
  static volatile boolean activityVisible = false;
  /** Set while the service exists, so the app can refresh the status notification. */
  static volatile ReceiveService instance;

  /** Offers answered in the app UI; the service then never notifies them. */
  static final Set<String> answeredInApp = Collections.synchronizedSet(new HashSet<String>());
  /** Offer id → notification id, for prompts currently showing. */
  static final Map<String, Integer> offerNotif = Collections.synchronizedMap(new HashMap<String, Integer>());

  /** Queued button taps: {action, offerId}. */
  private final ArrayDeque<String[]> commands = new ArrayDeque<>();
  private final Object lock = new Object();
  /** Offers we have prompted for, so a notification isn't reposted every poll. */
  private final Map<String, HubClient.Incoming> known = new HashMap<>();

  private SharedPreferences prefs;
  private NotificationManager nm;
  private ExecutorService dl;
  private Thread worker;
  private volatile boolean stopping;
  private HubClient hub;
  private String clientId;
  private boolean joined;
  private String connState = "starting";
  private int nextNotifId = 42000;

  // ---- lifecycle ------------------------------------------------------------
  @Override
  public void onCreate() {
    super.onCreate();
    prefs = getSharedPreferences("overship", MODE_PRIVATE);
    nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
    dl = Executors.newSingleThreadExecutor();
    createChannels();
    instance = this;
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    String action = intent != null && intent.getAction() != null ? intent.getAction() : ACTION_START;
    if (ACTION_STOP.equals(action)) {
      prefs.edit().putBoolean("background", false).apply();
      prefs.edit().putBoolean("bg_touched", true).apply();
      stopping = true;
      stopForeground(true);
      stopSelf();
      return START_NOT_STICKY;
    }
    String offer = intent != null ? intent.getStringExtra(EXTRA_OFFER) : null;
    if ((ACTION_ACCEPT.equals(action) || ACTION_DECLINE.equals(action)) && offer != null && offer.matches("[a-f0-9]{4,32}")) {
      synchronized (lock) {
        commands.add(new String[]{ACTION_ACCEPT.equals(action) ? "accept" : "decline", offer});
        lock.notifyAll();
      }
    } else if (ACTION_START.equals(action) || intent == null) {
      // started from the app, boot or a restart
      prefs.edit().putBoolean("background", true).apply();
    }
    goForeground();
    if (worker == null || !worker.isAlive()) {
      stopping = false;
      worker = new Thread(new Runnable() {
        @Override
        public void run() {
          loop();
        }
      }, "overship-receive");
      worker.start();
    }
    return START_STICKY;
  }

  @Override
  public void onDestroy() {
    stopping = true;
    synchronized (lock) {
      lock.notifyAll();
    }
    if (worker != null) worker.interrupt();
    dl.shutdownNow();
    if (instance == this) instance = null;
    super.onDestroy();
  }

  // ---- notifications ----------------------------------------------------------
  void createChannels() {
    if (nm == null) return;
    NotificationChannel bg = new NotificationChannel(CH_BG, "Background receiving", NotificationManager.IMPORTANCE_LOW);
    bg.setDescription("Shown while Overship can receive files in the background");
    bg.setShowBadge(false);
    bg.setSound(null, null);
    nm.createNotificationChannel(bg);

    NotificationChannel offers = new NotificationChannel(CH_OFFERS, "Incoming files", NotificationManager.IMPORTANCE_HIGH);
    offers.setDescription("Asks you to accept or decline a file someone wants to send you");
    offers.enableVibration(true);
    nm.createNotificationChannel(offers);

    NotificationChannel done = new NotificationChannel(CH_DONE, "Received files", NotificationManager.IMPORTANCE_DEFAULT);
    done.setDescription("Tells you when a file has been saved to Downloads");
    nm.createNotificationChannel(done);

    // Progress of an accepted download: visible in the shade, but never rings or vibrates —
    // the "Received files" notification that follows is the one that alerts.
    NotificationChannel progress = new NotificationChannel(CH_PROGRESS, "Download progress", NotificationManager.IMPORTANCE_LOW);
    progress.setDescription("Shows a progress bar while an accepted file is being downloaded");
    progress.setShowBadge(false);
    progress.setSound(null, null);
    progress.enableVibration(false);
    nm.createNotificationChannel(progress);
  }

  Notification.Builder builder(String channel) {
    return new Notification.Builder(this, channel);
  }

  PendingIntent openApp(int requestCode) {
    Intent i = new Intent(this, MainActivity.class);
    i.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
    return PendingIntent.getActivity(this, requestCode, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
  }

  PendingIntent servicePI(int requestCode, String action, String offerId) {
    Intent i = new Intent(this, ReceiveService.class).setAction(action);
    if (offerId != null) i.putExtra(EXTRA_OFFER, offerId);
    return PendingIntent.getService(this, requestCode, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
  }

  String stateText() {
    String hn = prefs.getString("hub_name", "");
    if ("connected".equals(connState) || (activityVisible && prefs.getString("hub_host", null) != null)) {
      return (hn.isEmpty() ? "Connected" : "Connected to " + hn) + " — ready to receive";
    }
    if ("waiting".equals(connState)) return "Looking for your laptop…";
    if ("nohub".equals(connState)) return "Open Overship once to connect to your laptop";
    return "Starting…";
  }

  Notification bgNotification() {
    Notification.Builder b = builder(CH_BG)
        .setSmallIcon(R.drawable.ic_stat_overship)
        .setContentTitle("Overship is ready to receive")
        .setContentText(stateText())
        .setOngoing(true)
        .setShowWhen(false)
        .setCategory(Notification.CATEGORY_SERVICE)
        .setContentIntent(openApp(0));
    b.addAction(new Notification.Action.Builder(R.drawable.ic_stat_overship, "Turn off", servicePI(1, ACTION_STOP, null)).build());
    return b.build();
  }

  void goForeground() {
    Notification n = bgNotification();
    try {
      if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_BG, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
      else startForeground(NOTIF_BG, n);
    } catch (Exception e) {
      try {
        startForeground(NOTIF_BG, n);
      } catch (Exception ignored) {
      }
    }
  }

  void setState(String s) {
    if (s == null || s.equals(connState)) return;
    connState = s;
    updateBg();
  }

  void updateBg() {
    if (nm == null) return;
    try {
      nm.notify(NOTIF_BG, bgNotification());
    } catch (Exception ignored) {
    }
  }

  /** Tells the running service to refresh its status line (called when the app connects). */
  static void refresh(Context ctx) {
    ReceiveService s = instance;
    if (s != null) {
      // The app on screen means the service is standing by and the hub is alive.
      if (activityVisible) s.connState = s.prefs.getString("hub_host", null) != null ? "connected" : s.connState;
      s.updateBg();
    }
  }

  /** Cancels the prompt for an offer the user already answered inside the app. */
  static void dismissOffer(Context ctx, String offerId) {
    if (offerId == null) return;
    answeredInApp.add(offerId);
    Integer nid = offerNotif.remove(offerId);
    if (nid != null && ctx != null) {
      try {
        NotificationManager m = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (m != null) m.cancel(nid);
      } catch (Exception ignored) {
      }
    }
  }

  void notifyOffer(final HubClient.Incoming o, final HubClient h) {
    if (nm == null) return;
    final int nid = ++nextNotifId;
    offerNotif.put(o.id, nid);
    known.put(o.id, o);
    // Text prompt at once, so the sound and vibration are not held up by the picture.
    postOffer(o, nid, null);
    if (!o.hasPreview || h == null) return;
    // A picture came with the offer: fetch its tiny preview and show it in the expanded card.
    final String offerId = o.id;
    try {
      new Thread(new Runnable() {
        @Override
        public void run() {
          try {
            byte[] jpeg = h.preview(offerId);
            final Bitmap bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
            if (bmp == null) return;
            Integer current = offerNotif.get(offerId);
            // Answered, declined or gone while the picture was loading: do not bring it back.
            if (current == null || current != nid) return;
            postOffer(o, nid, bmp);
          } catch (Exception ignored) {
          }
        }
      }, "overship-preview").start();
    } catch (Exception ignored) {
    }
  }

  /**
   * One incoming-file prompt. Deliberately not auto-cancel: tapping the body opens the app (with
   * its own Accept / Decline sheet) and the prompt stays in the shade as a reminder until it is
   * answered in the app ({@link #dismissOffer}) or the offer disappears from the hub.
   * {@code picture} is the preview of a picture offer, added by a second, silent post.
   */
  void postOffer(HubClient.Incoming o, int nid, Bitmap picture) {
    if (nm == null) return;
    String size = MainActivity.fmt(o.size);
    Notification.Builder b = builder(CH_OFFERS)
        .setSmallIcon(R.drawable.ic_stat_overship)
        .setContentTitle("Incoming file: " + o.file)
        .setContentText("from " + o.from + " · " + size + " — accept to save it to Downloads?")
        .setPriority(Notification.PRIORITY_HIGH)
        .setCategory(Notification.CATEGORY_MESSAGE)
        .setWhen(System.currentTimeMillis())
        .setShowWhen(true)
        .setContentIntent(openApp(100 + nid))
        .addAction(new Notification.Action.Builder(R.drawable.ic_stat_overship, "Accept", servicePI(1000 + nid, ACTION_ACCEPT, o.id)).build())
        .addAction(new Notification.Action.Builder(R.drawable.ic_stat_overship, "Decline", servicePI(2000 + nid, ACTION_DECLINE, o.id)).build());
    if (picture != null) {
      // Same notification id: the picture only replaces the text (no second sound or vibration).
      b.setStyle(new Notification.BigPictureStyle().bigPicture(picture).bigLargeIcon((Bitmap) null))
          .setOnlyAlertOnce(true);
    } else {
      b.setStyle(new Notification.BigTextStyle().bigText("from " + o.from + " · " + size
          + "\nAccept saves it to Downloads/" + o.file));
    }
    try {
      nm.notify(nid, b.build());
    } catch (Exception ignored) {
    }
  }

  void cancelOffer(String offerId) {
    Integer nid = offerNotif.remove(offerId);
    if (nid != null && nm != null) {
      try {
        nm.cancel(nid);
      } catch (Exception ignored) {
      }
    }
  }

  void postResult(String title, String text) {
    if (nm == null) return;
    try {
      // The download is over (saved or failed): the progress bar gives way to the result.
      nm.cancel(NOTIF_PROGRESS);
    } catch (Exception ignored) {
    }
    Notification n = builder(CH_DONE)
        .setSmallIcon(R.drawable.ic_stat_overship)
        .setContentTitle(title)
        .setContentText(text)
        .setStyle(new Notification.BigTextStyle().bigText(text))
        .setAutoCancel(true)
        .setContentIntent(openApp(3))
        .build();
    try {
      nm.notify(NOTIF_DL, n);
    } catch (Exception ignored) {
    }
  }

  // ---- worker thread ------------------------------------------------------------
  void loop() {
    while (!stopping) {
      try {
        String[] cmd = null;
        synchronized (lock) {
          if (!commands.isEmpty()) cmd = commands.poll();
        }
        if (cmd != null) {
          handleCommand(cmd[0], cmd[1]);
          continue;
        }
        if (activityVisible) {
          Thread.sleep(400);
          continue;
        }
        // The app may have switched to another laptop (or connected for the first time).
        String ph = prefs.getString("hub_host", null);
        int pp = prefs.getInt("hub_port", 0);
        if (hub != null && (ph == null || !ph.equals(hub.host) || pp != hub.port)) {
          hub = null;
          joined = false;
          clientId = null;
          connState = "starting";
          updateBg();
        }
        HubClient h = ensureConnected();
        if (h == null) {
          Thread.sleep(1500);
          continue;
        }
        HubClient.State st;
        try {
          st = h.state(clientId);
        } catch (Exception e) {
          // Link dropped: keep retrying at the same address, then fall back to discovery if we can.
          setState("waiting");
          joined = false;
          Thread.sleep(1500);
          continue;
        }
        if (st == null) {
          // 410: the hub forgot us (it restarted or we were away too long) — join again with the same id.
          joined = false;
          try {
            joinExisting(h);
          } catch (Exception ignored) {
          }
          Thread.sleep(300);
          continue;
        }
        handleIncoming(st, h);
        Thread.sleep(1400);
      } catch (InterruptedException ie) {
        break;
      } catch (Exception e) {
        try {
          Thread.sleep(1500);
        } catch (InterruptedException ie) {
          break;
        }
      }
    }
  }

  HubClient ensureConnected() {
    if (hub != null && joined && clientId != null && !clientId.isEmpty()) return hub;
    String host = prefs.getString("hub_host", null);
    int port = prefs.getInt("hub_port", 0);
    if (host == null || host.isEmpty() || port <= 0) {
      setState("nohub");
      return null;
    }
    try {
      if (hub == null || !host.equals(hub.host) || port != hub.port) {
        hub = new HubClient(host, port);
        joined = false;
      }
      return joinExisting(hub) ? hub : null;
    } catch (Exception e) {
      setState("waiting");
      return null;
    }
  }

  boolean joinExisting(HubClient h) throws Exception {
    JSONObject st = h.status(3000);
    String dev = st.optString("device", "laptop");
    String name = prefs.getString("name", null);
    if (name == null || name.trim().isEmpty()) {
      String m = Build.MODEL == null ? "" : Build.MODEL.trim();
      name = m.isEmpty() || "sdk".equalsIgnoreCase(m) ? "Android phone" : m;
    }
    HubClient.Resp r = h.join(name, prefs.getString("id", null));
    if (!r.ok()) {
      setState("waiting");
      return false;
    }
    String id = r.json().optString("id", "");
    if (id.isEmpty()) {
      setState("waiting");
      return false;
    }
    clientId = id;
    joined = true;
    SharedPreferences.Editor ed = prefs.edit().putString("id", id).putString("hub_name", dev);
    String nmn = r.json().optString("name", "");
    if (!nmn.isEmpty()) ed.putString("name", nmn);
    ed.apply();
    setState("connected");
    return true;
  }

  void handleIncoming(HubClient.State st, HubClient h) {
    Set<String> pendingNow = new HashSet<>();
    for (HubClient.Incoming o : st.incoming) {
      pendingNow.add(o.id);
      if (answeredInApp.contains(o.id) || offerNotif.containsKey(o.id)) continue;
      // Someone is trying to send a file to this phone: pop a high-priority prompt (sound + vibration).
      notifyOffer(o, h);
    }
    // Prompts for offers that are gone (expired, declined elsewhere, answered in the app) disappear.
    java.util.List<String> gone = new java.util.ArrayList<>();
    synchronized (offerNotif) {
      for (String id : offerNotif.keySet()) {
        if (!pendingNow.contains(id)) gone.add(id);
      }
    }
    for (String id : gone) {
      cancelOffer(id);
      known.remove(id);
    }
    // Forget offers the hub no longer lists so their ids can be reused cleanly.
    answeredInApp.retainAll(pendingNow);
  }

  void handleCommand(final String action, final String offerId) {
    // Answered from the shade: the prompt must not come back while the answer is on its way to the hub.
    answeredInApp.add(offerId);
    cancelOffer(offerId);
    HubClient.Incoming o = known.remove(offerId);
    if ("decline".equals(action)) {
      try {
        HubClient h = ensureConnected();
        if (h != null) h.offerAction(offerId, "decline");
      } catch (Exception ignored) {
      }
      return;
    }
    // Accept: fetch the name/size if we never prompted for it (e.g. after a restart), then download.
    HubClient h = ensureConnected();
    if (h == null) {
      postResult("Couldn't receive the file", "Not connected to your laptop right now. Open Overship and try again from the laptop.");
      return;
    }
    if (o == null) {
      try {
        HubClient.Resp r = h.offerStatus(offerId);
        if (!r.ok()) {
          postResult("Couldn't receive the file", r.error());
          return;
        }
        JSONObject j = r.json();
        o = new HubClient.Incoming();
        o.id = offerId;
        o.file = j.optString("file", "file");
        o.from = j.optString("from", j.optString("from_name", prefs.getString("hub_name", "your laptop")));
        o.size = j.optLong("size", 0);
      } catch (Exception e) {
        postResult("Couldn't receive the file", "The laptop is not reachable right now.");
        return;
      }
    }
    final HubClient.Incoming offer = o;
    final HubClient client = h;
    try {
      dl.execute(new Runnable() {
        @Override
        public void run() {
          download(offer, client);
        }
      });
    } catch (Exception e) {
      postResult("Couldn't receive the file", "The receiver is shutting down.");
    }
  }

  void download(final HubClient.Incoming o, final HubClient h) {
    final long started = System.currentTimeMillis();
    final int[] lastPct = {-1};
    final long[] lastPost = {0};
    Uri uri;
    try {
      uri = Saver.downloadToDownloads(this, h, o.id, o.file, new Saver.Progress() {
        @Override
        public void onProgress(long done, long total) {
          if (total <= 0) return;
          int pct = (int) Math.min(100, done * 100 / total);
          long now = System.currentTimeMillis();
          if (pct == lastPct[0] && now - lastPost[0] < 400) return;
          lastPct[0] = pct;
          lastPost[0] = now;
          if (nm == null) return;
          Notification n = builder(CH_PROGRESS)
              .setSmallIcon(R.drawable.ic_stat_overship)
              .setContentTitle("Saving " + o.file)
              .setContentText("Downloading " + pct + "% · " + MainActivity.fmt(done) + " of " + MainActivity.fmt(total))
              .setProgress(100, pct, false)
              .setOngoing(true)
              .setOnlyAlertOnce(true)
              .setContentIntent(openApp(2))
              .build();
          // Quiet channel: the progress bar must not ring — "Saved to Downloads/…" (CH_DONE) is what alerts.
          try {
            nm.notify(NOTIF_PROGRESS, n);
          } catch (Exception ignored) {
          }
        }
      });
    } catch (Exception e) {
      String msg = e.getMessage() == null ? "download failed" : e.getMessage();
      postResult("Couldn't receive " + o.file, "Not saved — " + msg);
      return;
    }
    postResult("Saved to Downloads/" + o.file, "from " + o.from + " · " + MainActivity.fmt(o.size)
        + " · took " + String.format(java.util.Locale.US, "%.1fs", (System.currentTimeMillis() - started) / 1000.0));
  }

}
