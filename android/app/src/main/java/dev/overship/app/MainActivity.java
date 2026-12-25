package dev.overship.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.Typeface;
import android.net.Uri;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.StyleSpan;
import android.util.Base64;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Overship for Android — the same device/offer flow as the browser page, as a native app.
 * Finds laptops on the Wi-Fi over mDNS (_overship._tcp), joins the chosen laptop's hub,
 * lets you pick who to send to, and asks Accept/Decline for incoming files.
 */
public class MainActivity extends Activity {

  // ---- constants ----------------------------------------------------------
  static final String NSD_TYPE = "_overship._tcp.";
  static final int DISCOVERY_PORT = 53317;
  static final String DISCOVERY_MAGIC = "OVERSHIP_DISCOVER_V1";
  static final int REQ_PICK = 41;
  static final int REQ_GALLERY = 42;
  static final int REQ_CAMERA_PHOTO = 43;
  static final int REQ_CAMERA_VIDEO = 44;
  static final int REQ_NOTIF = 45;
  // Upload queue states. An item goes: queued -> offering -> waiting (for Accept) -> uploading -> sent.
  // Nothing but the request (metadata + preview) is sent before the recipient accepts.
  static final int ST_QUEUED = 0, ST_UPLOADING = 1, ST_SENT = 2, ST_FAILED = 3, ST_OFFERING = 4, ST_WAITING = 5;
  static final int MAX = ViewGroup.LayoutParams.MATCH_PARENT;
  static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;

  // ---- small models -------------------------------------------------------
  static final class Found {
    String serviceName, name, host, via;
    int port;
    long seenAt; // elapsedRealtime of the last UDP reply; 0 for mDNS results (not pruned)
  }

  static final class Dl {
    String id, file;
    volatile long done, total;
    boolean active;
  }

  static final class Up {
    String name;
    long size;
    Uri uri;
    byte[] data;
    String targetId, targetName, offerId, error;
    int state = ST_QUEUED;
    volatile long done;
    boolean uploading;      // bytes are on their way right now
    int missPolls;          // polls in a row where the hub no longer listed our offer
    Bitmap thumb;           // small preview of a picture we are sending
    ProgressBar barView;
    TextView statusView;
  }

  /** A tiny JPEG preview made on the phone: the bitmap for the screen, base64 for the offer. */
  static final class Thumb {
    Bitmap bitmap;
    String b64;
  }

  static final class IncHolder {
    String id;
    LinearLayout card, buttons;
    ProgressBar bar;
    TextView status;
  }

  // ---- state --------------------------------------------------------------
  SharedPreferences prefs;
  HubClient hub;
  String clientId, clientName = "", hubDevice = "";
  boolean connected, connecting, linkDown, rejoining, polling, activityResumed;
  int pollFails = 0;
  List<HubClient.Device> devices = new ArrayList<>();
  String selected;
  List<HubClient.Incoming> incoming = new ArrayList<>();
  List<HubClient.Sent> sent = new ArrayList<>();
  final ArrayList<Up> queue = new ArrayList<>();
  boolean offerBusy = false;
  // Small preview pictures, kept for this run only (never more than a few KB each):
  final HashMap<String, Bitmap> sentThumbs = new HashMap<>();     // our offers (queue + sent list)
  final HashMap<String, Bitmap> incomingThumbs = new HashMap<>(); // incoming pictures, shown before Accept
  final HashSet<String> incomingThumbTried = new HashSet<>();
  final HashMap<String, Dl> downloads = new HashMap<>();
  final HashMap<String, IncHolder> incHolders = new HashMap<>();
  // Offers we've already answered: skipped when rendering so an answered card can never flicker
  // back while a poll that started before the answer is still in flight.
  final HashSet<String> handled = new HashSet<>();
  // Accepted offers whose download is still running (they leave st.incoming the moment they're accepted).
  final LinkedHashMap<String, HubClient.Incoming> activeAccepts = new LinkedHashMap<>();

  // discovery
  NsdManager nsd;
  boolean discovering, resolving;
  final ArrayDeque<NsdServiceInfo> resolveQueue = new ArrayDeque<>();
  final LinkedHashMap<String, Found> found = new LinkedHashMap<>();
  WifiManager.MulticastLock multicastLock;
  boolean chooserOpen = false;
  boolean autoTried = false;
  long lastAutoTry = 0, foundFirstAt = 0;

  // incoming-pop-up queue: one bottom sheet at a time, asking Accept / Decline
  final ArrayDeque<HubClient.Incoming> promptQueue = new ArrayDeque<>();
  final HashSet<String> prompted = new HashSet<>();
  Dialog promptDialog;
  String promptOfferId;
  long promptClosedAt = 0;
  // attach sheet
  Dialog attachDialog;
  // camera / video capture output: a file in our own cache, handed to the camera app through
  // CaptureProvider (a private content:// address only the camera app is granted for that shot).
  Uri pendingCapture;
  int pendingCaptureKind = 0; // 1 = photo, 2 = video
  final ArrayList<String> captureGrants = new ArrayList<>(); // packages we granted the capture Uri to
  boolean askedNotif = false;
  // preview slot on the incoming sheet, filled when the tiny preview arrives
  ImageView promptPreview;
  String promptPreviewId;

  // views
  LinearLayout content, hubBox, identityBox, dropBox, queueBox, incomingWrap, incomingBox, sentWrap, sentBox;
  TextView sendHint;
  FlowLayout chipsBox;
  TextView dropArrow, dropTitle, dropSub;

  // signatures to avoid rebuilding unchanged sections
  String lastSigTargets = "", lastSigIncoming = "", lastSigSent = "";

  final Handler main = new Handler(Looper.getMainLooper());
  final ExecutorService net = Executors.newSingleThreadExecutor();
  final ExecutorService io = Executors.newSingleThreadExecutor();
  final ExecutorService up = Executors.newSingleThreadExecutor();
  final ExecutorService udpExec = Executors.newSingleThreadExecutor();
  final ExecutorService previewExec = Executors.newSingleThreadExecutor();
  boolean udpScanning;
  boolean darkMode;

  final Runnable pollTask = new Runnable() {
    @Override
    public void run() {
      if (connected && !polling) doPoll();
    }
  };

  // UDP broadcast discovery runs only while the laptop chooser is on screen.
  final Runnable udpTick = new Runnable() {
    @Override
    public void run() {
      if (!activityResumed) return;
      if (!connected || chooserOpen) udpScan();
      if (!connected && !chooserOpen) maybeAutoConnect();
      main.postDelayed(this, 4000);
    }
  };

  // ---- lifecycle ----------------------------------------------------------
  @Override
  protected void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    Ui.init(this);
    prefs = getSharedPreferences("overship", MODE_PRIVATE);
    darkMode = resolveDark();
    Ui.applyTheme(darkMode);
    nsd = (NsdManager) getSystemService(Context.NSD_SERVICE);
    buildUi();
    renderAll();
    String host = prefs.getString("hub_host", null);
    int port = prefs.getInt("hub_port", 0);
    if (host != null && port > 0) {
      // Reconnect to the laptop we used last time straight away — no tapping needed.
      autoTried = true;
      connectTo(host, port, true);
    } else {
      // First run: stay in "searching" mode; the first laptop found is connected automatically.
      renderHub();
    }
    if (prefs.getBoolean("background", true)) startReceiveService();
    askNotificationPermissionOnce();
  }

  void askNotificationPermissionOnce() {
    if (askedNotif || prefs.getBoolean("asked_notif", false)) return;
    askedNotif = true;
    if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
      prefs.edit().putBoolean("asked_notif", true).apply();
      try {
        requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
      } catch (Exception ignored) {
      }
    }
  }

  @Override
  public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
    super.onRequestPermissionsResult(requestCode, permissions, grantResults);
    if (requestCode == REQ_NOTIF && grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
      ReceiveService.refresh(this);
    }
  }

  @Override
  protected void onResume() {
    super.onResume();
    activityResumed = true;
    ReceiveService.activityVisible = true;
    if (prefs.getBoolean("background", true)) startReceiveService();
    acquireMulticast();
    startDiscovery();
    main.removeCallbacks(udpTick);
    main.post(udpTick);
    if (connected) schedulePoll(0);
    else maybeAutoConnect();
  }

  @Override
  protected void onPause() {
    super.onPause();
    activityResumed = false;
    ReceiveService.activityVisible = false;
    ReceiveService.refresh(this);
    dismissPromptSheet();
    main.removeCallbacks(pollTask);
    main.removeCallbacks(udpTick);
    stopDiscovery();
    releaseMulticast();
  }

  @Override
  protected void onSaveInstanceState(Bundle outState) {
    super.onSaveInstanceState(outState);
    if (pendingCapture != null) outState.putString("pending_capture", pendingCapture.toString());
    outState.putInt("pending_capture_kind", pendingCaptureKind);
  }

  @Override
  protected void onRestoreInstanceState(Bundle savedInstanceState) {
    super.onRestoreInstanceState(savedInstanceState);
    if (savedInstanceState != null) {
      String u = savedInstanceState.getString("pending_capture");
      if (u != null) pendingCapture = Uri.parse(u);
      pendingCaptureKind = savedInstanceState.getInt("pending_capture_kind", 0);
    }
  }

  @Override
  protected void onDestroy() {
    super.onDestroy();
    main.removeCallbacks(pollTask);
    main.removeCallbacks(udpTick);
    net.shutdownNow();
    io.shutdownNow();
    up.shutdownNow();
    udpExec.shutdownNow();
    previewExec.shutdownNow();
  }

  // ---- UI construction ----------------------------------------------------
  void buildUi() {
    Window w = getWindow();
    w.setStatusBarColor(Ui.BG);
    w.setNavigationBarColor(Ui.BG);
    w.getDecorView().setSystemUiVisibility(darkMode ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);

    ScrollView sv = new ScrollView(this);
    sv.setBackgroundColor(Ui.BG);
    sv.setFillViewport(true);

    content = Ui.col(this);
    int p = Ui.dp(16);
    content.setPadding(p, Ui.dp(12), p, Ui.dp(28));
    sv.addView(content, new FrameLayout.LayoutParams(MAX, WRAP));
    setContentView(sv);

    LinearLayout head = Ui.row(this);
    TextView title = Ui.text(this, "Overship", 28f, Ui.TEXT, true);
    title.setLayoutParams(new LinearLayout.LayoutParams(0, WRAP, 1f));
    head.addView(title);
    head.addView(themeButton());
    content.addView(head);

    TextView sub = Ui.text(this, "On the same Wi-Fi — files go straight between devices, nowhere else.", 13.5f, Ui.MUTED, false);
    sub.setLineSpacing(0f, 1.15f);
    content.addView(sub, Ui.lpm(MAX, WRAP, 0, 3, 0, 0));

    hubBox = Ui.card(this);
    content.addView(hubBox, Ui.lpm(MAX, WRAP, 0, 16, 0, 0));

    identityBox = Ui.card(this);
    content.addView(identityBox, Ui.lpm(MAX, WRAP, 0, 10, 0, 0));

    // ---- Send card
    LinearLayout sendCard = Ui.card(this);
    content.addView(sendCard, Ui.lpm(MAX, WRAP, 0, 10, 0, 0));
    sendCard.addView(sectionLabel("SEND TO"));

    chipsBox = new FlowLayout(this);
    sendCard.addView(chipsBox, Ui.lpm(MAX, WRAP, 0, 10, 0, 0));

    sendHint = Ui.text(this, "", 12.5f, Ui.MUTED, false);
    sendCard.addView(sendHint, Ui.lpm(MAX, WRAP, 0, 8, 0, 0));

    dropBox = Ui.col(this);
    dropBox.setGravity(Gravity.CENTER_HORIZONTAL);
    dropBox.setPadding(Ui.dp(16), Ui.dp(22), Ui.dp(16), Ui.dp(22));
    dropBox.setClickable(true);
    dropBox.setFocusable(true);
    dropArrow = Ui.text(this, "↑", 26f, Ui.ACCENT, true);
    dropArrow.setGravity(Gravity.CENTER);
    dropBox.addView(dropArrow);
    dropTitle = Ui.text(this, "", 15.5f, Ui.TEXT, true);
    dropTitle.setGravity(Gravity.CENTER);
    dropBox.addView(dropTitle, Ui.lpm(MAX, WRAP, 0, 6, 0, 0));
    dropSub = Ui.text(this, "", 12.5f, Ui.MUTED, false);
    dropSub.setGravity(Gravity.CENTER);
    dropBox.addView(dropSub, Ui.lpm(MAX, WRAP, 0, 4, 0, 0));
    dropBox.setOnClickListener(new View.OnClickListener() {
      @Override
      public void onClick(View v) {
        showAttachMenu();
      }
    });
    sendCard.addView(dropBox, Ui.lpm(MAX, WRAP, 0, 12, 0, 0));

    queueBox = Ui.col(this);
    sendCard.addView(queueBox, Ui.lpm(MAX, WRAP, 0, 4, 0, 0));

    // ---- Incoming
    incomingWrap = Ui.col(this);
    content.addView(incomingWrap, Ui.lpm(MAX, WRAP, 0, 18, 0, 0));
    incomingWrap.addView(sectionLabel("INCOMING"));
    incomingBox = Ui.col(this);
    incomingWrap.addView(incomingBox, Ui.lpm(MAX, WRAP, 0, 8, 0, 0));

    // ---- Sent
    sentWrap = Ui.col(this);
    content.addView(sentWrap, Ui.lpm(MAX, WRAP, 0, 18, 0, 0));
    sentWrap.addView(sectionLabel("SENT"));
    sentBox = Ui.col(this);
    sentWrap.addView(sentBox, Ui.lpm(MAX, WRAP, 0, 8, 0, 0));

    // ---- Footer
    TextView footer = Ui.text(this, "No cloud, no account. Accepted files are saved in your Downloads folder on this phone; on the laptop they go to the folder set in the Overship widget.", 12f, Ui.FAINT, false);
    footer.setGravity(Gravity.CENTER);
    footer.setLineSpacing(0f, 1.2f);
    content.addView(footer, Ui.lpm(MAX, WRAP, 8, 22, 8, 0));
  }

  TextView sectionLabel(String s) {
    TextView t = Ui.text(this, s, 11f, Ui.MUTED, true);
    t.setLetterSpacing(0.08f);
    return t;
  }

  TextView button(String label, boolean primary) {
    return button(label, primary, false, 14f, 16, 9, 12f);
  }

  TextView button(String label, boolean primary, boolean danger, float sp, int padH, int padV, float radius) {
    TextView b = Ui.text(this, label, sp, primary ? Ui.ON_ACCENT : (danger ? Ui.BAD : Ui.TEXT), true);
    b.setGravity(Gravity.CENTER);
    b.setPadding(Ui.dp(padH), Ui.dp(padV), Ui.dp(padH), Ui.dp(padV));
    b.setBackground(primary ? Ui.pressable(Ui.ACCENT, radius) : Ui.pressableStroke(Ui.CARD, Ui.LINE, 1f, radius));
    b.setClickable(true);
    b.setFocusable(true);
    return b;
  }

  void renderAll() {
    lastSigTargets = lastSigIncoming = lastSigSent = "";
    renderHub();
    renderIdentity();
    renderTargets();
    renderDrop();
    renderIncoming();
    renderSent();
    renderQueue();
  }

  // ---- Theme ---------------------------------------------------------------
  /** "system" (default), "dark" or "light" — stored in prefs as "theme". */
  String themeMode() {
    String m = prefs.getString("theme", "system");
    return "dark".equals(m) || "light".equals(m) ? m : "system";
  }

  boolean resolveDark() {
    String m = themeMode();
    if ("dark".equals(m)) return true;
    if ("light".equals(m)) return false;
    int night = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
    return night == Configuration.UI_MODE_NIGHT_YES;
  }

  TextView themeButton() {
    String m = themeMode();
    String label = "dark".equals(m) ? "☾ Dark" : "light".equals(m) ? "☀ Light" : "◐ Auto";
    TextView b = button(label, false, false, 12.5f, 12, 7, 18f);
    b.setOnClickListener(new View.OnClickListener() {
      @Override
      public void onClick(View v) {
        cycleTheme();
      }
    });
    return b;
  }

  void cycleTheme() {
    String next = "system".equals(themeMode()) ? "dark" : "dark".equals(themeMode()) ? "light" : "system";
    prefs.edit().putString("theme", next).apply();
    boolean dark = resolveDark();
    if (dark == darkMode) {
      // Same effective look (e.g. system was already dark), but the label changed.
      rebuildForTheme();
      return;
    }
    darkMode = dark;
    rebuildForTheme();
  }

  /** Rebuilds the whole view tree in the new palette without dropping the connection. */
  void rebuildForTheme() {
    Ui.applyTheme(darkMode);
    buildUi();
    renderAll();
    toast("dark".equals(themeMode()) ? "Dark theme" : "light".equals(themeMode()) ? "Light theme" : "Theme follows the system");
  }

  AlertDialog.Builder dialog() {
    return new AlertDialog.Builder(this, Ui.dark ? R.style.OvershipDialogDark : R.style.OvershipDialogLight);
  }

  // ---- Hub chooser / status card -----------------------------------------
  void renderHub() {
    hubBox.removeAllViews();
    if (connected && hub != null && !chooserOpen) {
      LinearLayout r = Ui.row(this);
      View dot = new View(this);
      dot.setBackground(Ui.round(linkDown ? Ui.BAD : Ui.GOOD, 6f));
      r.addView(dot, Ui.lp(Ui.dp(12), Ui.dp(12)));

      LinearLayout col = Ui.col(this);
      LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, WRAP, 1f);
      clp.setMargins(Ui.dp(10), 0, Ui.dp(10), 0);
      col.setLayoutParams(clp);
      TextView t1 = Ui.text(this, linkDown ? "Reconnecting to " + hubDevice + "…" : "Connected to " + hubDevice, 14.5f, Ui.TEXT, true);
      t1.setSingleLine(true);
      t1.setEllipsize(android.text.TextUtils.TruncateAt.END);
      col.addView(t1);
      TextView t2 = Ui.text(this, hub.host + ":" + hub.port + (linkDown ? " · connection lost, retrying" : ""), 12.5f, linkDown ? Ui.BAD : Ui.MUTED, false);
      t2.setSingleLine(true);
      t2.setEllipsize(android.text.TextUtils.TruncateAt.END);
      col.addView(t2, Ui.lpm(WRAP, WRAP, 0, 2, 0, 0));
      r.addView(col);

      TextView change = button("Change", false, false, 13f, 12, 7, 10f);
      change.setOnClickListener(new View.OnClickListener() {
        @Override
        public void onClick(View v) {
          chooserOpen = true;
          renderHub();
          main.removeCallbacks(udpTick);
          main.post(udpTick);
        }
      });
      r.addView(change);
      hubBox.addView(r);
      return;
    }

    if (!chooserOpen) {
      // Auto-connect mode: trying the saved laptop, or looking for one on this Wi-Fi.
      LinearLayout r = Ui.row(this);
      r.setBackground(Ui.round(Ui.CHIP, 14f));
      r.setPadding(Ui.dp(12), Ui.dp(12), Ui.dp(12), Ui.dp(12));
      ProgressBar spin = new ProgressBar(this);
      spin.setIndeterminate(true);
      spin.setIndeterminateTintList(ColorStateList.valueOf(Ui.ACCENT));
      r.addView(spin, Ui.lp(Ui.dp(22), Ui.dp(22)));
      LinearLayout col = Ui.col(this);
      LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, WRAP, 1f);
      clp.setMargins(Ui.dp(12), 0, 0, 0);
      col.setLayoutParams(clp);
      String sh = prefs.getString("hub_host", null);
      col.addView(Ui.text(this, connecting && sh != null ? "Connecting to your laptop…" : "Looking for your laptop…", 14.5f, Ui.TEXT, true));
      TextView sub = Ui.text(this, "Keep Overship open on the laptop and both on the same Wi-Fi. It connects by itself — nothing to tap.", 12.5f, Ui.MUTED, false);
      sub.setLineSpacing(0f, 1.12f);
      col.addView(sub, Ui.lpm(WRAP, WRAP, 0, 3, 0, 0));
      r.addView(col);
      hubBox.addView(r);

      LinearLayout actions = Ui.row(this);
      TextView manual = button("Enter IP address", false, false, 13f, 14, 8, 11f);
      manual.setOnClickListener(new View.OnClickListener() {
        @Override
        public void onClick(View v) {
          askManualAddress();
        }
      });
      actions.addView(manual);
      TextView choose = button("Choose manually", false, false, 13f, 14, 8, 11f);
      choose.setOnClickListener(new View.OnClickListener() {
        @Override
        public void onClick(View v) {
          chooserOpen = true;
          renderHub();
          main.removeCallbacks(udpTick);
          main.post(udpTick);
        }
      });
      LinearLayout.LayoutParams clp2 = Ui.lp(WRAP, WRAP);
      clp2.setMargins(Ui.dp(8), 0, 0, 0);
      actions.addView(choose, clp2);
      hubBox.addView(actions, Ui.lpm(MAX, WRAP, 0, 12, 0, 0));
      return;
    }

    // Manual chooser (only opened from "Change" / "Choose manually"): discovered laptops + IP entry.
    TextView title = Ui.text(this, connected ? "Switch laptop" : "Choose a laptop", 15.5f, Ui.TEXT, true);
    hubBox.addView(title);
    TextView hint = Ui.text(this, "Laptops running Overship on this Wi-Fi show up here automatically (found by broadcast and mDNS).", 12.5f, Ui.MUTED, false);
    hint.setLineSpacing(0f, 1.15f);
    hubBox.addView(hint, Ui.lpm(MAX, WRAP, 0, 3, 0, 0));

    boolean any = false;
    for (Found f : found.values()) {
      any = true;
      LinearLayout row = Ui.row(this);
      row.setBackground(Ui.pressable(Ui.CHIP, 12f));
      row.setPadding(Ui.dp(12), Ui.dp(10), Ui.dp(12), Ui.dp(10));
      row.setClickable(true);
      TextView ic = Ui.text(this, "💻", 18f, Ui.TEXT, false);
      row.addView(ic);
      LinearLayout col = Ui.col(this);
      LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, WRAP, 1f);
      clp.setMargins(Ui.dp(10), 0, 0, 0);
      col.setLayoutParams(clp);
      col.addView(Ui.text(this, f.name, 14.5f, Ui.TEXT, true));
      col.addView(Ui.text(this, f.host + ":" + f.port + (f.via != null ? "  ·  broadcast" : "  ·  mDNS"), 12f, Ui.MUTED, false));
      row.addView(col);
      final String host = f.host;
      final int port = f.port;
      row.setOnClickListener(new View.OnClickListener() {
        @Override
        public void onClick(View v) {
          connectTo(host, port, false);
        }
      });
      hubBox.addView(row, Ui.lpm(MAX, WRAP, 0, 10, 0, 0));
    }
    if (!any) {
      TextView looking = Ui.text(this, "Looking for laptops on your Wi-Fi…", 13f, Ui.MUTED, false);
      hubBox.addView(looking, Ui.lpm(MAX, WRAP, 0, 12, 0, 0));
    }
    if (connecting) {
      TextView c = Ui.text(this, "Connecting…", 13f, Ui.ACCENT, true);
      hubBox.addView(c, Ui.lpm(MAX, WRAP, 0, 12, 0, 0));
    }

    LinearLayout actions = Ui.row(this);
    TextView manual = button("Enter IP address", false, false, 13f, 14, 8, 11f);
    manual.setOnClickListener(new View.OnClickListener() {
      @Override
      public void onClick(View v) {
        askManualAddress();
      }
    });
    actions.addView(manual);
    TextView back = button(connected ? "Cancel" : "Automatic", false, false, 13f, 14, 8, 11f);
    back.setOnClickListener(new View.OnClickListener() {
      @Override
      public void onClick(View v) {
        chooserOpen = false;
        foundFirstAt = 0;
        renderHub();
        maybeAutoConnect();
      }
    });
    LinearLayout.LayoutParams lp = Ui.lp(WRAP, WRAP);
    lp.setMargins(Ui.dp(8), 0, 0, 0);
    actions.addView(back, lp);
    hubBox.addView(actions, Ui.lpm(MAX, WRAP, 0, 14, 0, 0));
  }

  /** Connects by itself: the saved laptop first, otherwise the laptop that shows up on this Wi-Fi. */
  void maybeAutoConnect() {
    if (!activityResumed || connected || connecting || chooserOpen) return;
    long now = SystemClock.elapsedRealtime();
    String sh = prefs.getString("hub_host", null);
    int sp = prefs.getInt("hub_port", 0);
    if (found.isEmpty()) {
      foundFirstAt = 0;
      // Nothing seen yet: retry the saved address now and then (some networks drop broadcasts).
      if (sh != null && sp > 0 && now - lastAutoTry > 6000) {
        lastAutoTry = now;
        connectTo(sh, sp, true);
      }
      return;
    }
    Found pick = null;
    if (sh != null) {
      for (Found f : found.values()) {
        if (f.host.equals(sh) && f.port == sp) {
          pick = f;
          break;
        }
      }
    }
    if (pick == null) {
      if (foundFirstAt == 0) foundFirstAt = now;
      // Wait a moment when several laptops answer, so the right one can announce itself.
      if (found.size() > 1 && now - foundFirstAt < 1500) return;
      pick = found.values().iterator().next();
    }
    lastAutoTry = now;
    connectTo(pick.host, pick.port, true);
  }

  void renderIdentity() {
    identityBox.removeAllViews();
    LinearLayout r = Ui.row(this);
    View dot = new View(this);
    dot.setBackground(Ui.round(connected && !linkDown ? Ui.GOOD : Ui.FAINT, 5f));
    r.addView(dot, Ui.lp(Ui.dp(10), Ui.dp(10)));

    TextView you = Ui.text(this, "", 14.5f, Ui.TEXT, false);
    if (connected && !clientName.isEmpty()) {
      SpannableStringBuilder sb = new SpannableStringBuilder("You are ");
      int start = sb.length();
      sb.append(clientName);
      sb.setSpan(new StyleSpan(Typeface.BOLD), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
      you.setText(sb);
    } else {
      you.setText("Not connected");
      you.setTextColor(Ui.MUTED);
    }
    you.setSingleLine(true);
    you.setEllipsize(android.text.TextUtils.TruncateAt.END);
    LinearLayout.LayoutParams ylp = new LinearLayout.LayoutParams(0, WRAP, 1f);
    ylp.setMargins(Ui.dp(10), 0, Ui.dp(10), 0);
    r.addView(you, ylp);

    TextView rename = button("Rename", false, false, 13f, 12, 7, 10f);
    rename.setEnabled(connected);
    rename.setAlpha(connected ? 1f : 0.45f);
    rename.setOnClickListener(new View.OnClickListener() {
      @Override
      public void onClick(View v) {
        askRename();
      }
    });
    r.addView(rename);
    identityBox.addView(r);

    // Background receiving switch.
    boolean bg = prefs.getBoolean("background", true);
    View div = new View(this);
    div.setBackgroundColor(Ui.LINE);
    identityBox.addView(div, Ui.lpm(MAX, Math.max(1, Ui.dp(0.7f)), 0, 12, 0, 12));

    LinearLayout br = Ui.row(this);
    LinearLayout bcol = Ui.col(this);
    bcol.addView(Ui.text(this, "Receive in the background", 14f, Ui.TEXT, true));
    TextView bsub = Ui.text(this, bg
        ? "Stays online when Overship is closed and sends a notification with Accept / Decline when a file arrives."
        : "Off — files can only arrive while Overship is open on screen.", 12f, Ui.MUTED, false);
    bsub.setLineSpacing(0f, 1.12f);
    bcol.addView(bsub, Ui.lpm(WRAP, WRAP, 0, 2, 0, 0));
    br.addView(bcol, new LinearLayout.LayoutParams(0, WRAP, 1f));
    TextView tg = button(bg ? "On" : "Off", bg, false, 13f, 16, 7, 18f);
    LinearLayout.LayoutParams tlp = Ui.lp(WRAP, WRAP);
    tlp.setMargins(Ui.dp(10), 0, 0, 0);
    tg.setOnClickListener(new View.OnClickListener() {
      @Override
      public void onClick(View v) {
        toggleBackground();
      }
    });
    br.addView(tg, tlp);
    identityBox.addView(br, Ui.lpm(MAX, WRAP, 0, 0, 0, 0));
  }

  void startReceiveService() {
    try {
      Intent i = new Intent(this, ReceiveService.class).setAction(ReceiveService.ACTION_START);
      if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
      else startService(i);
    } catch (Exception ignored) {
    }
  }

  void stopReceiveService() {
    try {
      startService(new Intent(this, ReceiveService.class).setAction(ReceiveService.ACTION_STOP));
    } catch (Exception ignored) {
    }
  }

  void toggleBackground() {
    boolean next = !prefs.getBoolean("background", true);
    prefs.edit().putBoolean("background", next).putBoolean("bg_touched", true).apply();
    if (next) {
      askNotificationPermissionOnce();
      startReceiveService();
      toast("Background receiving on — you can close Overship now");
    } else {
      stopReceiveService();
      toast("Background receiving off");
    }
    renderIdentity();
  }

  // ---- Targets ------------------------------------------------------------
  String targetName(String id) {
    if (id == null) return null;
    for (HubClient.Device d : devices) if (d.id.equals(id)) return d.name;
    return null;
  }

  void renderTargets() {
    // One device on the network: no need to tap it first, it is already the target.
    if (selected == null && devices.size() == 1) selected = devices.get(0).id;
    StringBuilder sb = new StringBuilder();
    for (HubClient.Device d : devices) sb.append(d.id).append('|').append(d.name).append(';');
    sb.append("sel=").append(selected);
    if (sb.toString().equals(lastSigTargets)) return;
    lastSigTargets = sb.toString();

    chipsBox.removeAllViews();
    if (devices.isEmpty()) {
      TextView e = Ui.text(this, connected ? "No other devices yet — open Overship on your phone or another laptop." : "Not connected yet.", 13f, Ui.MUTED, false);
      chipsBox.addView(e);
      return;
    }
    for (final HubClient.Device d : devices) {
      boolean sel = d.id.equals(selected);
      String icon = "laptop".equals(d.kind) ? "💻" : "📱";
      String label = icon + " " + d.name + ("self".equals(d.id) ? " · this laptop" : "");
      TextView chip = Ui.text(this, label, 13.5f, sel ? Ui.ON_ACCENT : Ui.TEXT, sel);
      chip.setPadding(Ui.dp(14), Ui.dp(9), Ui.dp(12), Ui.dp(9));
      chip.setBackground(sel ? Ui.pressable(Ui.ACCENT, 22f) : Ui.pressable(Ui.CHIP, 22f));
      chip.setClickable(true);
      chip.setFocusable(true);
      chip.setOnClickListener(new View.OnClickListener() {
        @Override
        public void onClick(View v) {
          // One tap: choose this device and open the attach sheet straight away.
          select(d.id);
          showAttachMenu();
        }
      });
      chipsBox.addView(chip);
    }
  }

  void select(String id) {
    boolean ok = false;
    for (HubClient.Device d : devices) if (d.id.equals(id)) ok = true;
    if (!ok) return;
    selected = id;
    prefs.edit().putString("to", id).apply();
    lastSigTargets = "";
    renderTargets();
    renderDrop();
  }

  void renderDrop() {
    boolean can = connected && hub != null && selected != null && targetName(selected) != null;
    if (can) {
      dropArrow.setTextColor(Ui.ACCENT);
      dropArrow.setAlpha(1f);
      dropTitle.setText("Choose files to send to " + targetName(selected));
      dropTitle.setTextColor(Ui.TEXT);
      dropSub.setText("tap to pick photos, videos, audio or any file");
      dropBox.setBackground(Ui.dashed(Ui.DROP_ON, Ui.ACCENT_LINE, 16f));
    } else {
      dropArrow.setTextColor(Ui.FAINT);
      dropArrow.setAlpha(0.8f);
      dropTitle.setText(connected ? "Nothing selected yet" : "Connecting to your laptop…");
      dropTitle.setTextColor(Ui.MUTED);
      dropSub.setText(connected ? "Tap a device above — the picker opens right away" : "Files can only be sent while connected to a laptop");
      dropBox.setBackground(Ui.dashed(Ui.DROP_OFF, Ui.LINE, 16f));
    }
    if (sendHint != null) {
      sendHint.setVisibility(connected ? View.VISIBLE : View.GONE);
      if (connected) sendHint.setText(selected != null && targetName(selected) != null
          ? "Tap another device to switch, or tap the same one again to pick more files."
          : "Tap a device — then pick what to send.");
    }
  }

  // ---- Incoming -----------------------------------------------------------
  void renderIncoming() {
    // Pending offers we haven't answered, plus downloads we accepted locally that are still running.
    List<HubClient.Incoming> vis = new ArrayList<>();
    HashSet<String> seen = new HashSet<>();
    for (HubClient.Incoming o : activeAccepts.values()) {
      if (seen.add(o.id)) vis.add(o);
    }
    for (HubClient.Incoming o : incoming) {
      if (handled.contains(o.id) || activeAccepts.containsKey(o.id)) continue;
      if (seen.add(o.id)) vis.add(o);
    }
    StringBuilder sb = new StringBuilder();
    for (HubClient.Incoming o : vis) {
      Dl d = downloads.get(o.id);
      sb.append(o.id).append('|').append(o.file).append('|').append(o.from).append('|').append(o.size)
          .append('|').append(d != null && d.active ? "dl" : "").append('|').append(incomingThumbs.containsKey(o.id) ? "img" : "").append(';');
    }
    if (sb.toString().equals(lastSigIncoming)) return;
    lastSigIncoming = sb.toString();

    incomingWrap.setVisibility(vis.isEmpty() ? View.GONE : View.VISIBLE);
    incomingBox.removeAllViews();
    incHolders.clear();

    for (final HubClient.Incoming o : vis) {
      LinearLayout card = Ui.col(this);
      card.setBackground(Ui.roundStroke(Ui.CARD, Ui.ACCENT_LINE, 1.2f, 14f));
      card.setPadding(Ui.dp(14), Ui.dp(12), Ui.dp(14), Ui.dp(12));

      LinearLayout top = Ui.row(this);
      TextView icon = Ui.text(this, "📥", 18f, Ui.TEXT, false);
      top.addView(icon);
      LinearLayout col = Ui.col(this);
      LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, WRAP, 1f);
      clp.setMargins(Ui.dp(10), 0, 0, 0);
      col.setLayoutParams(clp);
      TextView name = Ui.text(this, o.file, 15f, Ui.TEXT, true);
      name.setMaxLines(2);
      name.setEllipsize(android.text.TextUtils.TruncateAt.END);
      col.addView(name);
      TextView from = Ui.text(this, "from " + o.from + " · " + fmt(o.size), 12.5f, Ui.MUTED, false);
      from.setSingleLine(true);
      from.setEllipsize(android.text.TextUtils.TruncateAt.END);
      col.addView(from, Ui.lpm(WRAP, WRAP, 0, 2, 0, 0));
      top.addView(col);
      card.addView(top);

      // Tiny preview of an incoming picture (made by the sender, only a few KB — not the file).
      requestIncomingPreview(o);
      Bitmap pv = incomingThumbs.get(o.id);
      if (pv != null) {
        ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        iv.setBackground(Ui.round(Ui.CHIP, 12f));
        iv.setClipToOutline(true);
        iv.setImageBitmap(pv);
        iv.setContentDescription("Preview of " + o.file);
        card.addView(iv, Ui.lpm(MAX, Ui.dp(150), 0, 10, 0, 0));
      }

      IncHolder h = new IncHolder();
      h.id = o.id;
      h.card = card;

      Dl dl = downloads.get(o.id);
      h.buttons = Ui.row(this);
      TextView accept = button("Accept", true, false, 13.5f, 18, 8, 11f);
      accept.setOnClickListener(new View.OnClickListener() {
        @Override
        public void onClick(View v) {
          acceptIncoming(o);
        }
      });
      TextView decline = button("Decline", false, true, 13.5f, 18, 8, 11f);
      decline.setOnClickListener(new View.OnClickListener() {
        @Override
        public void onClick(View v) {
          declineIncoming(o);
        }
      });
      h.buttons.addView(accept);
      LinearLayout.LayoutParams dlp = Ui.lp(WRAP, WRAP);
      dlp.setMargins(Ui.dp(8), 0, 0, 0);
      h.buttons.addView(decline, dlp);
      card.addView(h.buttons, Ui.lpm(MAX, WRAP, 0, 12, 0, 0));

      h.bar = progressBar();
      h.status = Ui.text(this, "", 12.5f, Ui.MUTED, false);
      card.addView(h.bar, Ui.lpm(MAX, WRAP, 0, 10, 0, 0));
      card.addView(h.status, Ui.lpm(WRAP, WRAP, 0, 6, 0, 0));

      if (dl != null && dl.active) {
        h.buttons.setVisibility(View.GONE);
        h.bar.setVisibility(View.VISIBLE);
        h.status.setVisibility(View.VISIBLE);
        long total = dl.total > 0 ? dl.total : o.size;
        int pct = total > 0 ? (int) Math.min(100, dl.done * 100 / total) : 0;
        h.bar.setProgress(pct * 10);
        h.status.setText("Downloading " + pct + "% · " + fmt(dl.done) + " of " + fmt(total));
      } else {
        h.bar.setVisibility(View.GONE);
        h.status.setVisibility(View.GONE);
      }

      incHolders.put(o.id, h);
      incomingBox.addView(card, Ui.lpm(MAX, WRAP, 0, 8, 0, 0));
    }
  }

  /** Fetches the tiny preview JPEG of an incoming picture once, in the background. */
  void requestIncomingPreview(final HubClient.Incoming o) {
    if (o == null || !o.hasPreview || o.id == null || o.id.isEmpty()) return;
    if (incomingThumbs.containsKey(o.id)) return;
    final HubClient h = hub;
    if (h == null) return;
    if (!incomingThumbTried.add(o.id)) return;
    previewExec.execute(new Runnable() {
      @Override
      public void run() {
        Bitmap bm = null;
        try {
          byte[] jpg = h.preview(o.id);
          bm = BitmapFactory.decodeByteArray(jpg, 0, jpg.length);
        } catch (Exception ignored) {
        }
        final Bitmap fBm = bm;
        main.post(new Runnable() {
          @Override
          public void run() {
            if (hub != h) return;
            if (fBm != null) {
              incomingThumbs.put(o.id, fBm);
              lastSigIncoming = "";
              renderIncoming();
              showPromptPreview(o.id, fBm);
            } else {
              incomingThumbTried.remove(o.id); // try again on a later poll
            }
          }
        });
      }
    });
  }

  /** The incoming sheet is on screen for this offer: put the preview in its slot. */
  void showPromptPreview(String offerId, Bitmap bm) {
    if (bm == null || promptPreview == null || promptPreviewId == null) return;
    if (!promptPreviewId.equals(offerId)) return;
    promptPreview.setImageBitmap(bm);
    promptPreview.setVisibility(View.VISIBLE);
  }

  ProgressBar progressBar() {
    ProgressBar b = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
    b.setMax(1000);
    b.setProgressTintList(ColorStateList.valueOf(Ui.ACCENT));
    b.setProgressBackgroundTintList(ColorStateList.valueOf(Ui.CHIP));
    return b;
  }

  void downloadProgress(Dl d) {
    IncHolder h = incHolders.get(d.id);
    if (h == null) return;
    long total = d.total > 0 ? d.total : 1;
    int pct = (int) Math.min(100, d.done * 100 / total);
    h.bar.setProgress(pct * 10);
    h.status.setText("Downloading " + pct + "% · " + fmt(d.done) + " of " + fmt(d.total > 0 ? d.total : d.done));
  }

  void acceptIncoming(final HubClient.Incoming o) {
    if (hub == null) return;
    if (handled.contains(o.id) || activeAccepts.containsKey(o.id)) return;
    Dl existing = downloads.get(o.id);
    if (existing != null && existing.active) return;
    final Dl d = new Dl();
    d.id = o.id;
    d.file = o.file;
    d.total = o.size;
    d.active = true;
    activeAccepts.put(o.id, o);
    downloads.put(o.id, d);
    lastSigIncoming = "";
    renderIncoming();

    ReceiveService.dismissOffer(this, o.id);
    final HubClient h = hub;
    io.execute(new Runnable() {
      @Override
      public void run() {
        String err = null;
        boolean accepted = false;
        try {
          // Straight into the phone's Downloads folder (Download/<file>).
          Saver.downloadToDownloads(MainActivity.this, h, o.id, o.file, new Saver.Progress() {
            @Override
            public void onProgress(long done, long total) {
              d.done = done;
              if (total > 0) d.total = total;
              main.post(new Runnable() {
                @Override
                public void run() {
                  downloadProgress(d);
                }
              });
            }
          });
          accepted = true;
        } catch (HubClient.ApiException ae) {
          // The laptop refused the accept (expired, already answered…) — nothing was saved.
          err = ae.getMessage() == null ? "the laptop refused" : ae.getMessage();
        } catch (Exception e) {
          // Accept went through, the download did not: the offer is no longer pending.
          accepted = true;
          err = e.getMessage() == null ? "download failed" : e.getMessage();
        }
        final String fErr = err;
        final boolean fAccepted = accepted;
        main.post(new Runnable() {
          @Override
          public void run() {
            d.active = false;
            downloads.remove(d.id);
            activeAccepts.remove(d.id);
            if (fErr == null) {
              handled.add(d.id);
              toast("Saved to Downloads/" + d.file);
            } else {
              // Once the hub accepted the offer it is no longer pending, so don't let a stale
              // poll bring the card back. If accepting itself failed, the offer stays pending
              // and the card returns so it can be retried.
              if (fAccepted) handled.add(d.id);
              toast(fAccepted ? "Download failed — " + fErr : "Could not accept — " + fErr);
            }
            lastSigIncoming = "";
            renderIncoming();
            schedulePoll(300);
          }
        });
      }
    });
  }

  void declineIncoming(final HubClient.Incoming o) {
    if (hub == null) return;
    if (handled.contains(o.id) || activeAccepts.containsKey(o.id)) return;
    handled.add(o.id);
    ReceiveService.dismissOffer(this, o.id);
    lastSigIncoming = "";
    renderIncoming();
    final HubClient h = hub;
    net.execute(new Runnable() {
      @Override
      public void run() {
        String err = null;
        boolean answered = false;
        try {
          HubClient.Resp r = h.offerAction(o.id, "decline");
          if (r.ok() || r.code == 404) answered = true;
          else err = r.error();
        } catch (Exception e) {
          err = e.getMessage() == null ? "connection lost" : e.getMessage();
        }
        final String fErr = err;
        final boolean fAnswered = answered;
        main.post(new Runnable() {
          @Override
          public void run() {
            if (fErr != null) toast("Could not decline — " + fErr);
            // A 404 means the offer is already gone (expired/answered) — keep it hidden.
            // Any other failure leaves it pending on the hub, so let the card come back.
            if (!fAnswered) handled.remove(o.id);
            lastSigIncoming = "";
            renderIncoming();
            schedulePoll(fAnswered ? 100 : 600);
          }
        });
      }
    });
  }

  // ---- Incoming-file pop-up (bottom sheet with Accept / Decline) -----------
  /** Offers waiting for an answer are popped up one at a time, newest poll first. */
  void queueIncomingPrompts() {
    HashSet<String> live = new HashSet<>();
    for (HubClient.Incoming o : incoming) live.add(o.id);
    // The offer on screen was answered or expired elsewhere: close it and move on.
    if (promptDialog != null && promptOfferId != null && !live.contains(promptOfferId)) {
      dismissPromptSheet();
    }
    for (HubClient.Incoming o : incoming) {
      if (handled.contains(o.id) || activeAccepts.containsKey(o.id)) continue;
      if (prompted.add(o.id)) promptQueue.add(o);
    }
    if (!prompted.isEmpty()) prompted.retainAll(live);
    if (promptDialog == null) promptNext();
  }

  void promptNext() {
    if (promptDialog != null || !activityResumed) return;
    // Let the previous sheet finish sliding out before the next one rises.
    if (promptClosedAt > 0 && SystemClock.elapsedRealtime() - promptClosedAt < 230) return;
    while (!promptQueue.isEmpty()) {
      HubClient.Incoming o = promptQueue.poll();
      boolean still = false;
      for (HubClient.Incoming x : incoming) if (x.id.equals(o.id)) still = true;
      if (!still || handled.contains(o.id) || activeAccepts.containsKey(o.id)) continue;
      showPromptSheet(o);
      return;
    }
  }

  void dismissPromptSheet() {
    Dialog d = promptDialog;
    promptDialog = null;
    promptOfferId = null;
    promptPreview = null;
    promptPreviewId = null;
    promptClosedAt = SystemClock.elapsedRealtime();
    if (d != null) {
      try {
        d.dismiss();
      } catch (Exception ignored) {
      }
    }
  }

  void showPromptSheet(final HubClient.Incoming o) {
    LinearLayout sheet = Ui.col(this);
    sheet.setBackground(Ui.roundTop(Ui.CARD, 26f));
    addHandle(sheet);

    LinearLayout body = Ui.col(this);
    body.setGravity(Gravity.CENTER_HORIZONTAL);
    body.setPadding(Ui.dp(22), Ui.dp(10), Ui.dp(22), 0);

    TextView ic = Ui.text(this, o.hasPreview ? "🖼" : "📥", 26f, Ui.TEXT, false);
    ic.setGravity(Gravity.CENTER);
    ic.setBackground(Ui.round(Ui.ACCENT_SOFT, 40f));
    body.addView(ic, Ui.lp(Ui.dp(64), Ui.dp(64)));

    TextView cap = Ui.text(this, "INCOMING FILE", 11f, Ui.MUTED, true);
    cap.setLetterSpacing(0.1f);
    cap.setGravity(Gravity.CENTER);
    body.addView(cap, Ui.lpm(WRAP, WRAP, 0, 14, 0, 0));

    TextView name = Ui.text(this, o.file, 19f, Ui.TEXT, true);
    name.setGravity(Gravity.CENTER);
    name.setMaxLines(2);
    name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
    body.addView(name, Ui.lpm(MAX, WRAP, 0, 6, 0, 0));

    TextView from = Ui.text(this, o.from + (o.hasPreview ? " wants to send you this picture · " : " wants to send you this file · ") + fmt(o.size), 13f, Ui.MUTED, false);
    from.setGravity(Gravity.CENTER);
    from.setLineSpacing(0f, 1.12f);
    body.addView(from, Ui.lpm(MAX, WRAP, 0, 5, 0, 0));

    // Low-resolution preview of an incoming picture — only a tiny JPEG, never the file itself.
    final ImageView pv = new ImageView(this);
    pv.setScaleType(ImageView.ScaleType.FIT_CENTER);
    pv.setBackground(Ui.round(Ui.CHIP, 16f));
    pv.setClipToOutline(true);
    pv.setContentDescription("Preview of " + o.file);
    Bitmap have = incomingThumbs.get(o.id);
    if (have != null) {
      pv.setImageBitmap(have);
      pv.setVisibility(View.VISIBLE);
    } else {
      pv.setVisibility(View.GONE);
      if (o.hasPreview) requestIncomingPreview(o);
    }
    body.addView(pv, Ui.lpm(MAX, Ui.dp(190), 0, 12, 0, 0));
    promptPreview = pv;
    promptPreviewId = o.id;

    TextView dest = Ui.text(this, "Saved to Downloads/" + o.file, 12f, Ui.MUTED, false);
    dest.setGravity(Gravity.CENTER);
    dest.setSingleLine(true);
    dest.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
    dest.setPadding(Ui.dp(12), Ui.dp(6), Ui.dp(12), Ui.dp(6));
    dest.setBackground(Ui.round(Ui.CHIP, 12f));
    body.addView(dest, Ui.lpm(WRAP, WRAP, 0, 14, 0, 0));

    LinearLayout btns = Ui.row(this);
    TextView decline = button("Decline", false, true, 15f, 16, 13, 14f);
    decline.setOnClickListener(new View.OnClickListener() {
      @Override
      public void onClick(View v) {
        dismissPromptSheet();
        declineIncoming(o);
      }
    });
    TextView accept = button("Accept", true, false, 15f, 16, 13, 14f);
    accept.setOnClickListener(new View.OnClickListener() {
      @Override
      public void onClick(View v) {
        dismissPromptSheet();
        acceptIncoming(o);
      }
    });
    btns.addView(decline, new LinearLayout.LayoutParams(0, WRAP, 1f));
    LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(0, WRAP, 1.35f);
    alp.setMargins(Ui.dp(10), 0, 0, 0);
    btns.addView(accept, alp);
    body.addView(btns, Ui.lpm(MAX, WRAP, 0, 18, 0, 0));

    LinearLayout bottom = Ui.col(this);
    bottom.setPadding(Ui.dp(18), 0, Ui.dp(18), Ui.dp(18));
    bottom.addView(body, Ui.lp(MAX, WRAP));
    sheet.addView(bottom, Ui.lpm(MAX, WRAP, 0, 0, 0, 0));

    final Dialog d = sheetDialog();
    promptDialog = d;
    promptOfferId = o.id;
    d.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
      @Override
      public void onDismiss(android.content.DialogInterface di) {
        if (promptDialog == d) {
          promptDialog = null;
          promptOfferId = null;
          promptPreview = null;
          promptPreviewId = null;
          promptClosedAt = SystemClock.elapsedRealtime();
          // Deferred until the sheet is really gone before the next one rises.
          main.postDelayed(new Runnable() {
            @Override
            public void run() {
              promptNext();
            }
          }, 260);
        }
      }
    });
    showSheet(d, sheet);
  }

  // ---- Sent ---------------------------------------------------------------
  static String sentStateText(HubClient.Sent o) {
    if ("pending".equals(o.state)) return "request sent — waiting for " + o.toName + " to accept";
    if ("accepted".equals(o.state)) {
      // Accepted but the bytes are not there yet: the sender's turn to upload.
      if (!o.uploaded) return o.toName + " accepted — sending the file…";
      return "accepted by " + o.toName + " — delivered";
    }
    if ("declined".equals(o.state)) return o.toName + " declined — nothing was sent";
    if ("expired".equals(o.state)) return "no answer from " + o.toName + " — nothing was sent";
    if ("failed".equals(o.state)) return "could not send to " + o.toName;
    return o.state;
  }

  void renderSent() {
    StringBuilder sb = new StringBuilder();
    for (HubClient.Sent o : sent) sb.append(o.id).append('|').append(o.file).append('|').append(o.toName).append('|').append(o.state).append('|').append(o.uploaded).append('|').append(o.delivered).append('|').append(sentThumbs.containsKey(o.id) ? "img" : "").append(';');
    if (sb.toString().equals(lastSigSent)) return;
    lastSigSent = sb.toString();

    sentWrap.setVisibility(sent.isEmpty() ? View.GONE : View.VISIBLE);
    sentBox.removeAllViews();
    if (sent.isEmpty()) return;

    LinearLayout card = Ui.col(this);
    card.setBackground(Ui.roundStroke(Ui.CARD, Ui.LINE, 1f, 14f));
    card.setPadding(Ui.dp(14), Ui.dp(4), Ui.dp(14), Ui.dp(4));

    for (int i = 0; i < sent.size(); i++) {
      HubClient.Sent o = sent.get(i);
      LinearLayout item = Ui.col(this);
      item.setPadding(0, Ui.dp(10), 0, Ui.dp(10));

      LinearLayout row = Ui.row(this);
      TextView name = Ui.text(this, o.file, 14.5f, Ui.TEXT, true);
      name.setSingleLine(true);
      name.setEllipsize(android.text.TextUtils.TruncateAt.END);
      LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(0, WRAP, 1f);
      row.addView(name, nlp);
      TextView size = Ui.text(this, fmt(o.size), 12.5f, Ui.MUTED, false);
      LinearLayout.LayoutParams slp = Ui.lp(WRAP, WRAP);
      slp.setMargins(Ui.dp(10), 0, 0, 0);
      row.addView(size, slp);
      item.addView(row);

      Bitmap th = sentThumbs.get(o.id);
      if (th != null) {
        ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        iv.setBackground(Ui.round(Ui.CHIP, 10f));
        iv.setClipToOutline(true);
        iv.setImageBitmap(th);
        item.addView(iv, Ui.lpm(MAX, Ui.dp(120), 0, 8, 0, 0));
      }

      int color;
      if ("accepted".equals(o.state) && o.uploaded) color = Ui.GOOD;
      else if ("declined".equals(o.state) || "expired".equals(o.state) || "failed".equals(o.state)) color = Ui.BAD;
      else color = Ui.MUTED;
      TextView st = Ui.text(this, sentStateText(o), 12.5f, color, "pending".equals(o.state) || ("accepted".equals(o.state) && !o.uploaded));
      item.addView(st, Ui.lpm(WRAP, WRAP, 0, 3, 0, 0));

      card.addView(item);
      if (i < sent.size() - 1) {
        View divider = new View(this);
        divider.setBackgroundColor(Ui.LINE);
        card.addView(divider, new LinearLayout.LayoutParams(MAX, Math.max(1, Ui.dp(0.7f))));
      }
    }
    sentBox.addView(card, Ui.lpm(MAX, WRAP, 0, 8, 0, 0));
  }

  // ---- Upload queue -------------------------------------------------------
  // Each item is offered first (name, size and for pictures a tiny preview — no file bytes),
  // then waits until the recipient accepts, and only then are the bytes sent.
  void renderQueue() {
    // Offers the server has settled (delivered, declined, expired, failed) move over to Sent,
    // which is where the final word on them lives from then on.
    HashMap<String, HubClient.Sent> byId = new HashMap<>();
    for (HubClient.Sent x : sent) byId.put(x.id, x);
    Iterator<Up> it = queue.iterator();
    while (it.hasNext()) {
      Up u = it.next();
      if (u.offerId == null) continue;
      HubClient.Sent se = byId.get(u.offerId);
      if (se == null) continue;
      boolean settled = !"pending".equals(se.state) && !("accepted".equals(se.state) && !se.uploaded);
      if (settled || (u.state == ST_SENT && se.uploaded)) {
        cleanupCapture(u);
        it.remove();
      }
    }
    queueBox.removeAllViews();
    if (queue.isEmpty()) return;

    LinearLayout card = Ui.col(this);
    card.setBackground(Ui.roundStroke(Ui.CARD, Ui.LINE, 1f, 14f));
    card.setPadding(Ui.dp(14), Ui.dp(4), Ui.dp(14), Ui.dp(4));

    for (int i = 0; i < queue.size(); i++) {
      final Up u = queue.get(i);
      LinearLayout item = Ui.col(this);
      item.setPadding(0, Ui.dp(10), 0, Ui.dp(10));

      LinearLayout row = Ui.row(this);
      TextView name = Ui.text(this, u.name, 14.5f, Ui.TEXT, true);
      name.setSingleLine(true);
      name.setEllipsize(android.text.TextUtils.TruncateAt.END);
      row.addView(name, new LinearLayout.LayoutParams(0, WRAP, 1f));
      TextView size = Ui.text(this, fmt(u.size), 12.5f, Ui.MUTED, false);
      LinearLayout.LayoutParams slp = Ui.lp(WRAP, WRAP);
      slp.setMargins(Ui.dp(10), 0, 0, 0);
      row.addView(size, slp);
      item.addView(row);

      // The sender sees a small preview of each picture being sent, from the moment it is offered.
      if (u.thumb != null) {
        ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        iv.setBackground(Ui.round(Ui.CHIP, 10f));
        iv.setClipToOutline(true);
        iv.setImageBitmap(u.thumb);
        iv.setContentDescription("Preview of " + u.name);
        item.addView(iv, Ui.lpm(MAX, Ui.dp(120), 0, 8, 0, 0));
      }

      ProgressBar bar = progressBar();
      TextView status = Ui.text(this, "", 12.5f, Ui.MUTED, false);
      status.setLineSpacing(0f, 1.1f);
      item.addView(bar, Ui.lpm(MAX, WRAP, 0, 8, 0, 0));
      item.addView(status, Ui.lpm(WRAP, WRAP, 0, 6, 0, 0));

      u.barView = bar;
      u.statusView = status;
      applyUpViews(u);

      if (u.state == ST_FAILED) {
        item.setClickable(true);
        item.setOnClickListener(new View.OnClickListener() {
          @Override
          public void onClick(View v) {
            queue.remove(u);
            cleanupCapture(u);
            renderQueue();
          }
        });
      }
      card.addView(item);
      if (i < queue.size() - 1) {
        View divider = new View(this);
        divider.setBackgroundColor(Ui.LINE);
        card.addView(divider, new LinearLayout.LayoutParams(MAX, Math.max(1, Ui.dp(0.7f))));
      }
    }
    queueBox.addView(card, Ui.lpm(MAX, WRAP, 0, 10, 0, 0));
  }

  void applyUpViews(Up u) {
    if (u.barView == null || u.statusView == null) return;
    int pct = u.size > 0 ? (int) Math.min(100, u.done * 100 / u.size) : 0;
    if (u.state == ST_QUEUED) {
      u.barView.setVisibility(View.GONE);
      u.statusView.setTextColor(Ui.MUTED);
      u.statusView.setText("Queued…");
    } else if (u.state == ST_OFFERING) {
      u.barView.setVisibility(View.GONE);
      u.statusView.setTextColor(Ui.MUTED);
      u.statusView.setText("Preparing…");
    } else if (u.state == ST_WAITING) {
      u.barView.setVisibility(View.GONE);
      u.statusView.setTextColor(Ui.MUTED);
      u.statusView.setText("Request sent — waiting for " + u.targetName + " to accept");
    } else if (u.state == ST_UPLOADING) {
      u.barView.setVisibility(View.VISIBLE);
      u.barView.setProgress(pct * 10);
      u.statusView.setTextColor(Ui.MUTED);
      u.statusView.setText("Sending to " + u.targetName + " — " + pct + "% · " + fmt(u.done) + " of " + fmt(u.size));
    } else if (u.state == ST_SENT) {
      u.barView.setVisibility(View.GONE);
      u.statusView.setTextColor(Ui.GOOD);
      u.statusView.setText("Accepted by " + u.targetName + " — delivered");
    } else {
      u.barView.setVisibility(View.GONE);
      u.statusView.setTextColor(Ui.BAD);
      u.statusView.setText((u.error == null ? "not sent" : u.error) + " (tap to dismiss)");
    }
  }

  void uploadProgress(final Up u, final long done, final long total) {
    if (u.state != ST_UPLOADING) return;
    u.done = done;
    if (total > 0) u.size = total;
    applyUpViews(u);
  }

  /** A photo/clip taken with the camera lives in our cache: delete it once its offer is settled. */
  void cleanupCapture(Up u) {
    if (u == null || u.uri == null) return;
    try {
      if (CaptureProvider.AUTHORITY.equals(u.uri.getAuthority())) {
        File f = CaptureProvider.fileFor(this, u.uri);
        if (f != null && f.exists()) f.delete();
      }
    } catch (Exception ignored) {
    }
  }

  // ---- Sending: offer -> wait for Accept -> upload the bytes ----------------
  /**
   * Makes a tiny JPEG preview for a picture (max 360 px, quality 60, black behind transparent
   * pixels — just like the browser page), or null for anything that is not a picture.
   * ImageDecoder also applies the camera's rotation flag, so portrait photos stay upright.
   */
  Thumb makeThumb(Uri uri) {
    if (uri == null) return null;
    String mime = null;
    try {
      mime = getContentResolver().getType(uri);
    } catch (Exception ignored) {
    }
    if (mime != null && mime.startsWith("image/")) {
      if (mime.contains("svg") || mime.contains("gif")) return null;
    } else if (mime != null && !mime.equals("application/octet-stream")) {
      return null; // video, audio, pdf…: no preview
    }
    Bitmap out = null;
    try {
      ImageDecoder.Source src = ImageDecoder.createSource(getContentResolver(), uri);
      Bitmap decoded = ImageDecoder.decodeBitmap(src, new ImageDecoder.OnHeaderDecodedListener() {
        @Override
        public void onHeaderDecoded(ImageDecoder decoder, ImageDecoder.ImageInfo info, ImageDecoder.Source source) {
          decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
          int w = info.getSize().getWidth(), h = info.getSize().getHeight();
          int max = Math.max(w, h);
          if (max > 720) {
            float s = 360f / max;
            decoder.setTargetSize(Math.max(1, Math.round(w * s)), Math.max(1, Math.round(h * s)));
          }
        }
      });
      if (decoded == null) return null;
      int w = decoded.getWidth(), h = decoded.getHeight();
      if (w <= 0 || h <= 0) {
        decoded.recycle();
        return null;
      }
      float sc = Math.min(1f, 360f / Math.max(w, h));
      int tw = Math.max(1, Math.round(w * sc)), th = Math.max(1, Math.round(h * sc));
      out = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888);
      Canvas c = new Canvas(out);
      c.drawColor(Color.BLACK);
      c.drawBitmap(decoded, null, new Rect(0, 0, tw, th), new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG));
      if (decoded != out) decoded.recycle();
      ByteArrayOutputStream bo = new ByteArrayOutputStream();
      out.compress(Bitmap.CompressFormat.JPEG, 60, bo);
      if (bo.size() > 180000) {
        // The hub accepts previews only up to 200 KB: a little smaller and softer if needed.
        bo.reset();
        out.compress(Bitmap.CompressFormat.JPEG, 40, bo);
      }
      if (bo.size() > 200000 - 1024) {
        out.recycle();
        return null; // skip the preview rather than fail the send
      }
      Thumb t = new Thumb();
      t.bitmap = out;
      t.b64 = Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP);
      return t;
    } catch (Throwable e) {
      if (out != null) {
        try {
          out.recycle();
        } catch (Exception ignored) {
        }
      }
      return null; // not a picture we can decode — offer it without a preview
    }
  }

  /**
   * Offers queued files one after another: adds the tiny preview (pictures only) and posts
   * the offer metadata. Resolves as soon as the offer exists, so the recipient sees every
   * request at once; the bytes follow only when an offer is accepted (see {@link #driveUploads}).
   */
  void pumpOffers() {
    if (offerBusy || hub == null) return;
    Up next = null;
    for (Up u : queue) {
      if (u.state == ST_QUEUED) {
        next = u;
        break;
      }
    }
    if (next == null) return;
    final Up it = next;
    it.state = ST_OFFERING;
    it.error = null;
    renderQueue();
    offerBusy = true;
    final HubClient h = hub;
    final String fromId = clientId, fromName = clientName;
    up.execute(new Runnable() {
      @Override
      public void run() {
        String err = null, offerId = null, toName = null, previewB64 = null;
        boolean uploaded = false;
        Bitmap thumb = null;
        try {
          if (fromId == null || fromId.isEmpty()) throw new IOException("not joined to the laptop");
          if (it.data != null) it.size = it.data.length;
          if (it.size < 0) throw new IOException("unknown file size");
          Thumb t = makeThumb(it.uri);
          if (t != null) {
            thumb = t.bitmap;
            previewB64 = t.b64;
          }
          JSONObject meta = new JSONObject();
          meta.put("to_id", it.targetId);
          meta.put("file", it.name);
          meta.put("size", it.size);
          meta.put("from_id", fromId);
          meta.put("from_name", fromName == null ? "" : fromName);
          if (previewB64 != null) meta.put("preview", previewB64);
          JSONObject r = h.createOffer(meta);
          offerId = r.optString("id", "");
          if (offerId.isEmpty()) throw new IOException("unexpected reply from the laptop");
          toName = r.optString("to_name", it.targetName);
          uploaded = r.optBoolean("uploaded", false);
        } catch (Exception e) {
          err = e.getMessage() == null ? "could not send the request" : e.getMessage();
        }
        final String fErr = err, fId = offerId, fTo = toName, fPreview = previewB64;
        final boolean fUploaded = uploaded;
        final Bitmap fThumb = thumb;
        main.post(new Runnable() {
          @Override
          public void run() {
            offerBusy = false;
            if (hub != h) return;
            if (fErr != null) {
              it.state = ST_FAILED;
              it.error = "not sent: " + fErr;
              if (fThumb != null) {
                it.thumb = fThumb;
              }
            } else {
              it.offerId = fId;
              it.missPolls = 0;
              if (fThumb != null) {
                it.thumb = fThumb;
                sentThumbs.put(fId, fThumb);
              }
              if (fTo != null && !fTo.isEmpty()) it.targetName = fTo;
              it.state = fUploaded ? ST_SENT : ST_WAITING;
              lastSigSent = "";
            }
            renderQueue();
            pumpOffers();      // the next queued file is offered right away
            schedulePoll(150);
          }
        });
      }
    });
  }

  /**
   * Called after every poll: for each offer waiting for an answer, look at where the hub says
   * it stands. Accepted -> upload the bytes now; declined/expired/failed -> nothing is sent.
   */
  void driveUploads() {
    if (hub == null) return;
    HashMap<String, HubClient.Sent> byId = new HashMap<>();
    for (HubClient.Sent x : sent) byId.put(x.id, x);
    for (Up u : queue) {
      if (u.offerId == null || u.state != ST_WAITING) continue;
      HubClient.Sent se = byId.get(u.offerId);
      if (se == null) {
        // The hub should list every offer we made; if it does not, the request is gone
        // (the laptop restarted, or it expired long ago) — confirm once before giving up.
        if (++u.missPolls >= 3) {
          u.missPolls = 0;
          confirmOfferGone(u);
        }
        continue;
      }
      u.missPolls = 0;
      if (se.toName != null && !se.toName.isEmpty()) u.targetName = se.toName;
      if ("pending".equals(se.state)) continue;
      if ("accepted".equals(se.state)) {
        if (se.uploaded) {
          u.state = ST_SENT;
          u.done = u.size;
        } else {
          startUpload(u);
        }
        continue;
      }
      u.state = ST_FAILED;
      u.error = "declined".equals(se.state) ? se.toName + " declined — nothing was sent"
          : "expired".equals(se.state) ? "no answer from " + se.toName + " — nothing was sent"
          : "could not send to " + se.toName + " — nothing was sent";
    }
  }

  /** The offer is no longer listed by the hub: ask once whether it is really forgotten. */
  void confirmOfferGone(final Up u) {
    final HubClient h = hub;
    final String id = u.offerId;
    if (h == null || id == null) return;
    net.execute(new Runnable() {
      @Override
      public void run() {
        boolean gone = false;
        try {
          h.offerInfo(id);
        } catch (HubClient.ApiException ae) {
          gone = ae.code == 404 || ae.code == 410;
        } catch (Exception ignored) {
        }
        if (!gone) return;
        main.post(new Runnable() {
          @Override
          public void run() {
            if (hub != h || u.state != ST_WAITING) return;
            u.state = ST_FAILED;
            u.error = "the request expired — nothing was sent";
            u.offerId = null; // no server entry to wait for any more
            renderQueue();
          }
        });
      }
    });
  }

  /** The recipient accepted: now (and only now) the file's bytes go over the Wi-Fi. */
  void startUpload(final Up u) {
    if (u.uploading || hub == null || u.offerId == null) return;
    u.uploading = true;
    u.state = ST_UPLOADING;
    u.done = 0;
    renderQueue();
    final HubClient h = hub;
    final String id = u.offerId, fromId = clientId;
    up.execute(new Runnable() {
      @Override
      public void run() {
        String err = null;
        boolean refused = false, ok = false;
        try {
          InputStream in;
          if (u.data != null) {
            u.size = u.data.length;
            in = new ByteArrayInputStream(u.data);
          } else {
            in = getContentResolver().openInputStream(u.uri);
          }
          if (in == null) throw new IOException("cannot open the file any more");
          if (u.size < 0) throw new IOException("unknown file size");
          JSONObject r = h.uploadContent(id, fromId, u.size, in, new HubClient.Progress() {
            @Override
            public void onProgress(final long done, final long total) {
              main.post(new Runnable() {
                @Override
                public void run() {
                  uploadProgress(u, done, total);
                }
              });
            }
          });
          ok = true;
        } catch (HubClient.ApiException ae) {
          refused = true;
          err = ae.getMessage() == null ? "the laptop refused the file" : ae.getMessage();
        } catch (Exception e) {
          err = e.getMessage() == null ? "connection lost while sending" : e.getMessage();
        }
        if (!ok) {
          // Refused or interrupted: ask the hub where the offer stands now — it may have
          // arrived after all (e.g. only the reply was lost).
          try {
            HubClient.OfferStatus st = h.offerInfo(id);
            if ("accepted".equals(st.state) && st.uploaded) ok = true;
          } catch (Exception ignored) {
          }
        }
        final boolean fOk = ok, fRefused = refused;
        final String fErr = err;
        main.post(new Runnable() {
          @Override
          public void run() {
            u.uploading = false;
            if (fOk) {
              u.state = ST_SENT;
              u.done = u.size;
            } else {
              u.state = ST_FAILED;
              u.error = fRefused ? "not sent: " + fErr + " — nothing was transferred" : fErr;
            }
            lastSigSent = "";
            renderQueue();
            schedulePoll(150);
          }
        });
      }
    });
  }

  // ---- File picking + upload ---------------------------------------------
  /**
   * Modern attach sheet: a bottom sheet with round, soft-tinted buttons for photos & videos,
   * the camera, video recording, audio and any file — all for the device that was tapped.
   */
  void showAttachMenu() {
    if (!connected || hub == null) {
      toast("Connect to a laptop first");
      return;
    }
    final String target = selected == null ? null : targetName(selected);
    if (target == null) {
      toast("Tap a device above first");
      return;
    }
    closeAttachSheet();

    LinearLayout sheet = Ui.col(this);
    sheet.setBackground(Ui.roundTop(Ui.CARD, 26f));
    addHandle(sheet);

    LinearLayout head = Ui.col(this);
    head.setPadding(Ui.dp(22), Ui.dp(8), Ui.dp(22), 0);
    head.addView(Ui.text(this, "Send to " + target, 19f, Ui.TEXT, true));
    TextView sub = Ui.text(this, "Pick what you want to send — it goes straight to " + target + " over your Wi-Fi.", 12.5f, Ui.MUTED, false);
    sub.setLineSpacing(0f, 1.12f);
    head.addView(sub, Ui.lpm(WRAP, WRAP, 0, 3, 0, 0));
    sheet.addView(head, Ui.lpm(MAX, WRAP, 0, 0, 0, 0));

    String[] icons = {"🖼", "📷", "🎥", "🎵", "📄"};
    String[] labels = {"Photos & videos", "Camera", "Video", "Audio", "Files"};
    int[] tints = {Ui.ACCENT_SOFT, Ui.GOOD_SOFT, Ui.BAD_SOFT, Ui.ACCENT_SOFT, Ui.CHIP};
    final Runnable[] actions = {
        new Runnable() {
          public void run() {
            openGallery();
          }
        },
        new Runnable() {
          public void run() {
            takePhoto();
          }
        },
        new Runnable() {
          public void run() {
            recordVideo();
          }
        },
        new Runnable() {
          public void run() {
            pickFiles("audio/*");
          }
        },
        new Runnable() {
          public void run() {
            pickFiles("*/*");
          }
        }
    };

    LinearLayout grid = Ui.col(this);
    grid.setPadding(Ui.dp(14), Ui.dp(4), Ui.dp(14), Ui.dp(4));
    LinearLayout row = null;
    for (int i = 0; i < icons.length; i++) {
      if (i % 3 == 0) {
        row = Ui.row(this);
        grid.addView(row, Ui.lpm(MAX, WRAP, 0, i == 0 ? 0 : 2, 0, 0));
      }
      final Runnable act = actions[i];
      LinearLayout cell = Ui.col(this);
      cell.setGravity(Gravity.CENTER_HORIZONTAL);
      cell.setPadding(Ui.dp(4), Ui.dp(10), Ui.dp(4), Ui.dp(10));
      cell.setBackground(Ui.pressable(0x00000000, 18f));
      cell.setClickable(true);
      cell.setFocusable(true);
      TextView ic = Ui.text(this, icons[i], 23f, Ui.TEXT, false);
      ic.setGravity(Gravity.CENTER);
      ic.setBackground(Ui.round(tints[i], 40f));
      cell.addView(ic, Ui.lp(Ui.dp(58), Ui.dp(58)));
      TextView lb = Ui.text(this, labels[i], 12.5f, Ui.TEXT, false);
      lb.setGravity(Gravity.CENTER);
      lb.setSingleLine(true);
      cell.addView(lb, Ui.lpm(WRAP, WRAP, 0, 7, 0, 0));
      cell.setOnClickListener(new View.OnClickListener() {
        @Override
        public void onClick(View v) {
          closeAttachSheet();
          main.postDelayed(act, 180);
        }
      });
      row.addView(cell, new LinearLayout.LayoutParams(0, WRAP, 1f));
    }
    // Keep the last row aligned with the grid above it.
    if (row != null) {
      for (int i = row.getChildCount(); i < 3; i++) row.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
    }
    sheet.addView(grid, Ui.lpm(MAX, WRAP, 0, 10, 0, 0));

    TextView cancel = button("Cancel", false, false, 14.5f, 16, 12, 14f);
    cancel.setOnClickListener(new View.OnClickListener() {
      @Override
      public void onClick(View v) {
        closeAttachSheet();
      }
    });
    LinearLayout bottom = Ui.col(this);
    bottom.setPadding(Ui.dp(18), Ui.dp(14), Ui.dp(18), Ui.dp(18));
    bottom.addView(cancel, Ui.lpm(MAX, WRAP, 0, 0, 0, 0));
    sheet.addView(bottom);

    final Dialog d = sheetDialog();
    attachDialog = d;
    d.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
      @Override
      public void onDismiss(android.content.DialogInterface di) {
        if (attachDialog == d) attachDialog = null;
      }
    });
    showSheet(d, sheet);
  }

  void closeAttachSheet() {
    Dialog d = attachDialog;
    attachDialog = null;
    if (d != null) {
      try {
        d.dismiss();
      } catch (Exception ignored) {
      }
    }
  }

  // ---- Bottom-sheet plumbing -----------------------------------------------
  /** A bare, transparent, bottom-docked dialog; the caller supplies the rounded sheet view. */
  Dialog sheetDialog() {
    Dialog d = new Dialog(this, R.style.SheetDialog);
    d.requestWindowFeature(Window.FEATURE_NO_TITLE);
    d.setCanceledOnTouchOutside(true);
    return d;
  }

  void showSheet(Dialog d, View sheet) {
    d.setContentView(sheet);
    Window w = d.getWindow();
    if (w != null) {
      w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
      w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
      WindowManager.LayoutParams lp = w.getAttributes();
      lp.width = WindowManager.LayoutParams.MATCH_PARENT;
      lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
      lp.gravity = Gravity.BOTTOM;
      lp.dimAmount = 0.62f;
      w.setAttributes(lp);
      try {
        w.setWindowAnimations(R.style.SheetAnimation);
      } catch (Exception ignored) {
      }
      w.setNavigationBarColor(Ui.CARD);
    }
    try {
      d.show();
    } catch (Exception e) {
      return;
    }
    w = d.getWindow();
    if (w != null) w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT);
  }

  void addHandle(LinearLayout sheet) {
    View h = new View(this);
    h.setBackground(Ui.round(Ui.LINE, 3f));
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(Ui.dp(42), Ui.dp(5));
    lp.gravity = Gravity.CENTER_HORIZONTAL;
    lp.setMargins(0, Ui.dp(10), 0, Ui.dp(4));
    sheet.addView(h, lp);
  }

  // ---- Camera / video capture -----------------------------------------------
  String stamp() {
    return new java.text.SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new java.util.Date());
  }

  void dropPendingCapture() {
    Uri u = pendingCapture;
    pendingCapture = null;
    pendingCaptureKind = 0;
    releaseCaptureGrants(u);
    if (u != null) {
      try {
        File f = CaptureProvider.fileFor(this, u);
        if (f != null) f.delete();
      } catch (Exception ignored) {
      }
    }
  }

  /** Old photos/clips left in our cache by an interrupted capture are cleared out. */
  void pruneCaptureCache() {
    try {
      File[] files = CaptureProvider.dir(this).listFiles();
      if (files == null) return;
      long cutoff = System.currentTimeMillis() - 60L * 60 * 1000;
      for (File f : files) {
        if (f.isFile() && f.lastModified() < cutoff) f.delete();
      }
    } catch (Exception ignored) {
    }
  }

  /** Takes back the camera app's access to the capture file (best effort). */
  void releaseCaptureGrants(Uri uri) {
    if (uri != null) {
      for (String pkg : captureGrants) {
        try {
          revokeUriPermission(pkg, uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) {
        }
      }
    }
    captureGrants.clear();
  }

  /**
   * Starts the phone's camera app for a photo or a clip. The output goes to a private file in
   * our cache, shared as content://dev.overship.app.capture/<name> through CaptureProvider:
   * no storage permission is needed, nothing is left in the gallery, and the Uri is granted
   * explicitly to the camera app(s) that answer the intent (ClipData + grantUriPermission),
   * which is what camera apps on recent Android versions require to write their result.
   */
  void startCapture(boolean video) {
    if (!connected || hub == null) {
      toast("Connect to a laptop first");
      return;
    }
    if (selected == null || targetName(selected) == null) {
      toast("Tap a device above first");
      return;
    }
    pruneCaptureCache();
    dropPendingCapture();
    String name = (video ? "VID_" : "IMG_") + stamp() + (video ? ".mp4" : ".jpg");
    File f = new File(CaptureProvider.dir(this), name);
    try {
      if (!f.exists() && !f.createNewFile()) throw new IOException("cannot create the file");
      if (!video) {
        // A 1-byte placeholder: some camera apps check that the target already has content.
        try (java.io.FileOutputStream fo = new java.io.FileOutputStream(f)) {
          fo.write(new byte[]{0});
        }
      }
    } catch (Exception e) {
      toast(video ? "Could not prepare the video recorder" : "Could not prepare the camera");
      return;
    }
    Uri uri = CaptureProvider.uriFor(name);
    Intent i = new Intent(video ? MediaStore.ACTION_VIDEO_CAPTURE : MediaStore.ACTION_IMAGE_CAPTURE);
    i.putExtra(MediaStore.EXTRA_OUTPUT, uri);
    if (video) i.putExtra(MediaStore.EXTRA_VIDEO_QUALITY, 1);
    i.setClipData(ClipData.newRawUri("output", uri));
    i.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
    int flags = Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION;
    boolean any = false;
    try {
      List<ResolveInfo> apps = getPackageManager().queryIntentActivities(i, PackageManager.MATCH_DEFAULT_ONLY);
      for (ResolveInfo ri : apps) {
        String pkg = ri.activityInfo != null ? ri.activityInfo.packageName : null;
        if (pkg == null || pkg.equals(getPackageName())) continue;
        grantUriPermission(pkg, uri, flags);
        captureGrants.add(pkg);
        any = true;
      }
      if (!video) {
        // Camera2-based apps often pick up the grant from the clip data; make sure the
        // default camera package has it even if it did not show up in queryIntentActivities.
        Intent probe = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
        ResolveInfo def = getPackageManager().resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY);
        String pkg = def != null && def.activityInfo != null ? def.activityInfo.packageName : null;
        if (pkg != null && !pkg.equals(getPackageName()) && !captureGrants.contains(pkg)) {
          grantUriPermission(pkg, uri, flags);
          captureGrants.add(pkg);
          any = true;
        }
      }
    } catch (Exception ignored) {
    }
    if (!any) {
      f.delete();
      toast(video ? "No video recorder available on this phone" : "No camera app available on this phone");
      return;
    }
    pendingCapture = uri;
    pendingCaptureKind = video ? 2 : 1;
    try {
      startActivityForResult(i, video ? REQ_CAMERA_VIDEO : REQ_CAMERA_PHOTO);
    } catch (Exception e) {
      dropPendingCapture();
      toast(video ? "No video recorder available on this phone" : "No camera app available on this phone");
    }
  }

  /** Opens the phone's camera app; the photo is kept privately and offered to the device. */
  void takePhoto() {
    startCapture(false);
  }

  /** Opens the phone's camcorder; the clip is kept privately and offered to the device. */
  void recordVideo() {
    startCapture(true);
  }

  void openGallery() {
    Intent i = new Intent(this, GalleryActivity.class);
    i.putExtra(GalleryActivity.EXTRA_TARGET, targetName(selected));
    try {
      startActivityForResult(i, REQ_GALLERY);
    } catch (Exception e) {
      toast("Cannot open the gallery — " + e.getMessage());
    }
  }

  void pickFiles(String mime) {
    if (!connected || hub == null) {
      toast("Connect to a laptop first");
      return;
    }
    if (selected == null || targetName(selected) == null) {
      toast("Pick who to send to first");
      return;
    }
    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
    i.addCategory(Intent.CATEGORY_OPENABLE);
    i.setType(mime == null ? "*/*" : mime);
    i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
    try {
      startActivityForResult(i, REQ_PICK);
    } catch (Exception e) {
      toast("No file picker available on this device");
    }
  }

  @Override
  protected void onActivityResult(int requestCode, int resultCode, Intent data) {
    super.onActivityResult(requestCode, resultCode, data);
    if (requestCode == REQ_CAMERA_PHOTO || requestCode == REQ_CAMERA_VIDEO) {
      // The camera app wrote into the cache file we handed it through CaptureProvider.
      Uri uri = pendingCapture;
      int kind = pendingCaptureKind;
      pendingCapture = null;
      pendingCaptureKind = 0;
      releaseCaptureGrants(uri);
      int wantKind = requestCode == REQ_CAMERA_PHOTO ? 1 : 2;
      File f = uri == null ? null : CaptureProvider.fileFor(this, uri);
      boolean have = resultCode == RESULT_OK && uri != null && kind == wantKind && f != null && f.exists() && f.length() > 1;
      if (!have && resultCode == RESULT_OK && uri != null && kind == wantKind && f != null && data != null && data.getExtras() != null) {
        // Some camera apps ignore EXTRA_OUTPUT and hand back only a small bitmap in the result;
        // keep that picture rather than losing the shot.
        Object thumb = data.getExtras().get("data");
        if (thumb instanceof Bitmap) {
          try (java.io.FileOutputStream fo = new java.io.FileOutputStream(f)) {
            ((Bitmap) thumb).compress(Bitmap.CompressFormat.JPEG, 92, fo);
            have = f.length() > 1;
          } catch (Exception ignored) {
          }
        }
      }
      if (!have) {
        // Cancelled (or the camera app wrote nothing): leave no stray file behind.
        if (f != null) {
          try {
            f.delete();
          } catch (Exception ignored) {
          }
        }
        return;
      }
      ArrayList<Uri> shot = new ArrayList<>();
      shot.add(uri);
      enqueueFiles(shot);
      return;
    }
    if (resultCode != RESULT_OK || data == null) return;
    ArrayList<Uri> uris = new ArrayList<>();
    if (requestCode == REQ_GALLERY) {
      ArrayList<Uri> picked = data.getParcelableArrayListExtra(GalleryActivity.EXTRA_URIS);
      if (picked != null) uris.addAll(picked);
    } else if (requestCode == REQ_PICK) {
      ClipData clip = data.getClipData();
      if (clip != null) {
        for (int i = 0; i < clip.getItemCount(); i++) {
          ClipData.Item item = clip.getItemAt(i);
          if (item.getUri() != null) uris.add(item.getUri());
        }
      } else if (data.getData() != null) {
        uris.add(data.getData());
      }
    } else {
      return;
    }
    if (!uris.isEmpty()) enqueueFiles(uris);
  }

  void enqueueFiles(ArrayList<Uri> uris) {
    if (selected == null || targetName(selected) == null) {
      toast("Pick who to send to first");
      return;
    }
    String targetId = selected;
    String targetName = targetName(targetId);
    int added = 0;
    for (Uri u : uris) {
      Up it = new Up();
      it.uri = u;
      it.targetId = targetId;
      it.targetName = targetName;
      it.name = "file";
      it.size = -1;
      try (Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
        if (c != null && c.moveToFirst()) {
          int ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
          if (ni >= 0 && !c.isNull(ni)) {
            String nm = c.getString(ni);
            if (nm != null && !nm.trim().isEmpty()) it.name = nm.trim();
          }
          int si = c.getColumnIndex(OpenableColumns.SIZE);
          if (si >= 0 && !c.isNull(si)) it.size = c.getLong(si);
        }
      } catch (Exception ignored) {
      }
      if (it.size < 0) {
        try (InputStream in = getContentResolver().openInputStream(u)) {
          if (in != null) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            it.data = bo.toByteArray();
            it.size = it.data.length;
          }
        } catch (Exception ignored) {
        }
      }
      queue.add(it);
      added++;
    }
    if (added == 0) return;
    renderQueue();
    pumpOffers();
  }

  // ---- Polling ------------------------------------------------------------
  void schedulePoll(long delayMs) {
    main.removeCallbacks(pollTask);
    if (!activityResumed || !connected) return;
    main.postDelayed(pollTask, delayMs);
  }

  void doPoll() {
    if (hub == null || clientId == null) return;
    polling = true;
    final HubClient h = hub;
    final String id = clientId;
    net.execute(new Runnable() {
      @Override
      public void run() {
        HubClient.State st = null;
        boolean gone = false;
        try {
          st = h.state(id);
          if (st == null) gone = true;
        } catch (Exception ignored) {
        }
        final HubClient.State fSt = st;
        final boolean fGone = gone;
        main.post(new Runnable() {
          @Override
          public void run() {
            polling = false;
            if (hub != h) return;
            onPoll(fSt, fGone);
          }
        });
      }
    });
  }

  void onPoll(HubClient.State st, boolean gone) {
    if (!connected) return;
    if (gone) {
      rejoin();
      return;
    }
    if (st == null) {
      pollFails++;
      if (pollFails >= 2 && !linkDown) {
        linkDown = true;
        renderHub();
        renderIdentity();
      }
      schedulePoll(pollFails >= 4 ? 2500 : 1200);
      return;
    }
    if (linkDown) {
      linkDown = false;
      renderHub();
      renderIdentity();
    }
    pollFails = 0;
    devices = st.devices;
    boolean selOk = false;
    for (HubClient.Device d : devices) if (d.id.equals(selected)) selOk = true;
    if (!selOk) selected = null;
    incoming = st.incoming;
    sent = st.sent;
    driveUploads();
    if (!handled.isEmpty()) {
      // Keep only ids the hub still lists as pending: once it stops listing one, a late tap
      // on an old card won't collide with the answer we already gave.
      HashSet<String> live = new HashSet<>();
      for (HubClient.Incoming o : incoming) live.add(o.id);
      handled.retainAll(live);
    }
    if (st.myName != null && !st.myName.isEmpty() && !st.myName.equals(clientName)) {
      clientName = st.myName;
      renderIdentity();
    }
    renderTargets();
    renderDrop();
    renderIncoming();
    renderSent();
    renderQueue();
    queueIncomingPrompts();
    schedulePoll(1200);
  }

  void rejoin() {
    if (rejoining || hub == null) {
      schedulePoll(1200);
      return;
    }
    rejoining = true;
    final HubClient h = hub;
    final String id = clientId, nm = clientName;
    net.execute(new Runnable() {
      @Override
      public void run() {
        boolean ok = false;
        String newId = null;
        try {
          HubClient.Resp r = h.join(nm, id);
          if (r.ok()) {
            ok = true;
            newId = r.json().optString("id", "");
          }
        } catch (Exception ignored) {
        }
        final boolean fOk = ok;
        final String fNewId = newId;
        main.post(new Runnable() {
          @Override
          public void run() {
            rejoining = false;
            if (hub != h) return;
            if (fOk) {
              // Adopt whatever id the hub assigned: normally the same one back, so the
              // phone keeps its identity (and no duplicate device appears); if the hub
              // ever had to issue a fresh id, polling the old one would loop.
              if (fNewId != null && !fNewId.isEmpty() && !fNewId.equals(clientId)) {
                clientId = fNewId;
                prefs.edit().putString("id", fNewId).apply();
              }
              pollFails = 0;
              schedulePoll(250);
            } else {
              pollFails++;
              if (pollFails >= 2 && !linkDown) {
                linkDown = true;
                renderHub();
                renderIdentity();
              }
              schedulePoll(2500);
            }
          }
        });
      }
    });
  }

  // ---- Connection ---------------------------------------------------------
  String guessName() {
    String m = android.os.Build.MODEL == null ? "" : android.os.Build.MODEL.trim();
    if (m.isEmpty() || "sdk".equalsIgnoreCase(m)) return "Android phone";
    return m.length() > 40 ? m.substring(0, 40) : m;
  }

  void connectTo(final String host, final int port, final boolean auto) {
    if (connecting) return;
    connecting = true;
    renderHub();
    net.execute(new Runnable() {
      @Override
      public void run() {
        String err = null;
        String dev = "", id = null, name = null;
        try {
          HubClient h = new HubClient(host, port);
          JSONObject st = h.status(3500);
          dev = st.optString("device", "laptop");
          String savedName = prefs.getString("name", null);
          if (savedName == null || savedName.trim().isEmpty()) savedName = guessName();
          HubClient.Resp r = h.join(savedName, prefs.getString("id", null));
          if (!r.ok()) throw new IOException(r.error());
          id = r.json().optString("id", "");
          name = r.json().optString("name", savedName);
          if (id == null || id.isEmpty()) throw new IOException("join failed");
          prefs.edit().putString("hub_host", host).putInt("hub_port", port).putString("id", id).putString("name", name).putString("hub_name", dev).apply();
        } catch (Exception e) {
          err = e.getMessage() == null ? "connection failed" : e.getMessage();
        }
        final String fErr = err, fDev = dev, fId = id, fName = name;
        main.post(new Runnable() {
          @Override
          public void run() {
            connecting = false;
            if (fErr != null) {
              if (!auto) toast("Could not connect to " + host + ":" + port + " — " + fErr);
              // Stay in automatic mode: discovery keeps running and the next laptop that answers
              // (or the saved one, retried in a moment) is connected without any tapping.
              foundFirstAt = 0;
              lastAutoTry = SystemClock.elapsedRealtime();
              renderHub();
              return;
            }
            hub = new HubClient(host, port);
            clientId = fId;
            clientName = fName;
            hubDevice = fDev;
            connected = true;
            chooserOpen = false;
            linkDown = false;
            pollFails = 0;
            autoTried = true;
            selected = prefs.getString("to", null);
            devices = new ArrayList<>();
            incoming = new ArrayList<>();
            sent = new ArrayList<>();
            lastSigTargets = lastSigIncoming = lastSigSent = "";
            downloads.clear();
            activeAccepts.clear();
            handled.clear();
            prompted.clear();
            promptQueue.clear();
            foundFirstAt = 0;
            renderAll();
            ReceiveService.refresh(MainActivity.this);
            schedulePoll(0);
          }
        });
      }
    });
  }

  void askManualAddress() {
    final EditText et = new EditText(this);
    et.setSingleLine(true);
    et.setHint("192.168.1.100:53317");
    String host = prefs.getString("hub_host", null);
    int port = prefs.getInt("hub_port", 0);
    if (host != null && port > 0) et.setText(host + ":" + port);
    et.setSelection(et.getText().length());
    FrameLayout wrap = new FrameLayout(this);
    int p = Ui.dp(22);
    wrap.setPadding(p, Ui.dp(8), p, 0);
    wrap.addView(et, new FrameLayout.LayoutParams(MAX, WRAP));
    dialog()
        .setTitle("Laptop's address")
        .setMessage("Find it in the Overship popup on the laptop (e.g. http://192.168.1.100:53317).")
        .setView(wrap)
        .setPositiveButton("Connect", new android.content.DialogInterface.OnClickListener() {
          @Override
          public void onClick(android.content.DialogInterface d, int w) {
            String s = et.getText().toString().trim();
            if (s.startsWith("http://")) s = s.substring(7);
            if (s.endsWith("/")) s = s.substring(0, s.length() - 1);
            String host = s;
            int port = 53317;
            int c = s.lastIndexOf(':');
            if (c > 0 && s.indexOf(':') == c) {
              host = s.substring(0, c);
              try {
                port = Integer.parseInt(s.substring(c + 1));
              } catch (Exception e) {
                port = 0;
              }
            }
            if (host.isEmpty() || port < 1 || port > 65535) {
              toast("Enter an address like 192.168.1.100:53317");
              return;
            }
            connectTo(host, port, false);
          }
        })
        .setNegativeButton("Cancel", null)
        .show();
  }

  void askRename() {
    if (!connected) return;
    final EditText et = new EditText(this);
    et.setSingleLine(true);
    et.setText(clientName);
    et.setSelection(et.getText().length());
    FrameLayout wrap = new FrameLayout(this);
    int p = Ui.dp(22);
    wrap.setPadding(p, Ui.dp(8), p, 0);
    wrap.addView(et, new FrameLayout.LayoutParams(MAX, WRAP));
    dialog()
        .setTitle("Your name on this network")
        .setView(wrap)
        .setPositiveButton("Save", new android.content.DialogInterface.OnClickListener() {
          @Override
          public void onClick(android.content.DialogInterface d, int w) {
            String n = et.getText().toString().trim();
            if (n.length() > 40) n = n.substring(0, 40);
            if (!n.isEmpty()) doRename(n);
          }
        })
        .setNegativeButton("Cancel", null)
        .show();
  }

  void doRename(final String name) {
    if (hub == null || clientId == null) return;
    final HubClient h = hub;
    final String id = clientId;
    net.execute(new Runnable() {
      @Override
      public void run() {
        String nm = null, err = null;
        try {
          HubClient.Resp r = h.join(name, id);
          if (r.ok()) {
            nm = r.json().optString("name", name);
            prefs.edit().putString("name", nm).apply();
          } else {
            err = r.error();
          }
        } catch (Exception e) {
          err = "connection lost";
        }
        final String fNm = nm, fErr = err;
        main.post(new Runnable() {
          @Override
          public void run() {
            if (fNm != null) {
              clientName = fNm;
              renderIdentity();
            } else {
              toast("Rename failed — " + fErr);
            }
          }
        });
      }
    });
  }

  // ---- mDNS discovery -----------------------------------------------------
  final NsdManager.DiscoveryListener discoveryListener = new NsdManager.DiscoveryListener() {
    @Override
    public void onDiscoveryStarted(String regType) {
    }

    @Override
    public void onServiceFound(NsdServiceInfo info) {
      if (info == null) return;
      resolveQueue.add(info);
      pumpResolve();
    }

    @Override
    public void onServiceLost(NsdServiceInfo info) {
      if (info == null) return;
      found.remove(info.getServiceName());
      resolveQueue.remove(info);
      renderHub();
    }

    @Override
    public void onDiscoveryStopped(String serviceType) {
      discovering = false;
    }

    @Override
    public void onStartDiscoveryFailed(String serviceType, int errorCode) {
      discovering = false;
    }

    @Override
    public void onStopDiscoveryFailed(String serviceType, int errorCode) {
      discovering = false;
    }
  };

  final NsdManager.ResolveListener resolveListener = new NsdManager.ResolveListener() {
    @Override
    public void onResolveFailed(NsdServiceInfo info, int errorCode) {
      resolving = false;
      pumpResolve();
    }

    @Override
    public void onServiceResolved(NsdServiceInfo info) {
      resolving = false;
      try {
        InetAddress a = info.getHost();
        String host = a != null ? a.getHostAddress() : null;
        int port = info.getPort();
        String name = info.getServiceName();
        Map<String, byte[]> attrs = info.getAttributes();
        if (attrs != null) {
          byte[] n = attrs.get("name");
          if (n != null) {
            String s = new String(n, StandardCharsets.UTF_8).trim();
            if (!s.isEmpty()) name = s;
          }
        }
        if (host != null && port > 0 && port < 65536) {
          int pct = host.indexOf('%');
          if (pct > 0) host = host.substring(0, pct);
          Found f = new Found();
          f.serviceName = info.getServiceName();
          f.name = name;
          f.host = host;
          f.port = port;
          found.put(f.serviceName, f);
          renderHub();
          maybeAutoConnect();
        }
      } catch (Exception ignored) {
      }
      pumpResolve();
    }
  };

  void pumpResolve() {
    if (resolving || resolveQueue.isEmpty() || nsd == null) return;
    NsdServiceInfo info = resolveQueue.poll();
    resolving = true;
    try {
      nsd.resolveService(info, resolveListener);
    } catch (Exception e) {
      resolving = false;
      main.postDelayed(new Runnable() {
        @Override
        public void run() {
          pumpResolve();
        }
      }, 300);
    }
  }

  void startDiscovery() {
    if (discovering || nsd == null) return;
    try {
      discovering = true;
      nsd.discoverServices(NSD_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener);
    } catch (Exception e) {
      discovering = false;
    }
  }

  void stopDiscovery() {
    if (!discovering || nsd == null) return;
    discovering = false;
    try {
      nsd.stopServiceDiscovery(discoveryListener);
    } catch (Exception ignored) {
    }
    resolveQueue.clear();
    resolving = false;
  }

  // ---- Broadcast discovery fallback ---------------------------------------
  // Many phones/APs filter mDNS multicast, so the app also shouts a tiny UDP probe at
  // the subnet broadcast address on port 53317. Every overshipd answers with its name
  // and port. Both discovery paths feed the same `found` map.
  void udpScan() {
    if (udpScanning) return;
    udpScanning = true;
    udpExec.execute(new Runnable() {
      @Override
      public void run() {
        final LinkedHashMap<String, Found> hits = new LinkedHashMap<>();
        DatagramSocket sock = null;
        try {
          sock = new DatagramSocket();
          sock.setBroadcast(true);
          sock.setSoTimeout(350);
          byte[] probe = DISCOVERY_MAGIC.getBytes(StandardCharsets.US_ASCII);
          HashSet<String> targets = new HashSet<>();
          targets.add("255.255.255.255");
          try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
              if (!ni.isUp() || ni.isLoopback()) continue;
              if (ni.isPointToPoint()) continue;
              for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                InetAddress b = ia == null ? null : ia.getBroadcast();
                if (b instanceof Inet4Address) targets.add(b.getHostAddress());
              }
            }
          } catch (Exception ignored) {
          }
          for (String t : targets) {
            try {
              sock.send(new DatagramPacket(probe, probe.length, InetAddress.getByName(t), DISCOVERY_PORT));
            } catch (Exception ignored) {
            }
          }
          long deadline = SystemClock.elapsedRealtime() + 1700;
          byte[] buf = new byte[2048];
          while (SystemClock.elapsedRealtime() < deadline) {
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            try {
              sock.receive(p);
            } catch (SocketTimeoutException te) {
              continue;
            } catch (Exception e) {
              break;
            }
            try {
              String txt = new String(p.getData(), p.getOffset(), p.getLength(), StandardCharsets.UTF_8);
              JSONObject o = new JSONObject(txt);
              if (o.optInt("overship", 0) != 1) continue;
              String host = p.getAddress().getHostAddress();
              int pct = host == null ? -1 : host.indexOf('%');
              if (pct > 0) host = host.substring(0, pct);
              if (host == null || host.isEmpty()) continue;
              int port = o.optInt("port", DISCOVERY_PORT);
              if (port < 1 || port > 65535) port = DISCOVERY_PORT;
              String name = o.optString("name", "").trim();
              if (name.isEmpty()) name = host;
              Found f = new Found();
              f.serviceName = "udp:" + host + ":" + port;
              f.name = name.length() > 64 ? name.substring(0, 64) : name;
              f.host = host;
              f.port = port;
              f.via = "broadcast";
              hits.put(f.serviceName, f);
            } catch (Exception ignored) {
            }
          }
        } catch (Exception ignored) {
        } finally {
          if (sock != null) sock.close();
        }
        main.post(new Runnable() {
          @Override
          public void run() {
            udpScanning = false;
            if (isFinishing() || isDestroyed()) return;
            mergeUdpHits(hits);
          }
        });
      }
    });
  }

  void mergeUdpHits(LinkedHashMap<String, Found> hits) {
    long now = SystemClock.elapsedRealtime();
    boolean changed = false;
    for (Found f : hits.values()) {
      boolean dup = false;
      for (Found e : found.values()) {
        if (e.host.equals(f.host) && e.port == f.port) {
          if (e.seenAt > 0) e.seenAt = now; // refresh our own UDP entry; mDNS entries stay unpruned
          dup = true;
          break;
        }
      }
      if (!dup) {
        f.seenAt = now;
        found.put(f.serviceName, f);
        changed = true;
      }
    }
    Iterator<Map.Entry<String, Found>> it = found.entrySet().iterator();
    while (it.hasNext()) {
      Found e = it.next().getValue();
      // A broadcast entry the laptop stopped answering for ~3 scans is gone.
      if (e.seenAt > 0 && now - e.seenAt > 12000) {
        it.remove();
        changed = true;
      }
    }
    if (changed) {
      renderHub();
      maybeAutoConnect();
    }
  }

  void acquireMulticast() {
    try {
      WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
      if (wm != null) {
        multicastLock = wm.createMulticastLock("overship");
        multicastLock.setReferenceCounted(false);
        multicastLock.acquire();
      }
    } catch (Exception ignored) {
    }
  }

  void releaseMulticast() {
    try {
      if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
    } catch (Exception ignored) {
    }
    multicastLock = null;
  }

  // ---- Small utilities ----------------------------------------------------
  void toast(String msg) {
    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
  }

  static String fmt(long n) {
    if (n < 1024) return n + " B";
    if (n < 1048576) return String.format(Locale.US, "%.1f KB", n / 1024.0);
    if (n < 1073741824L) return String.format(Locale.US, "%.1f MB", n / 1048576.0);
    return String.format(Locale.US, "%.2f GB", n / 1073741824.0);
  }

  static String mimeFor(String name) {
    String n = name == null ? "" : name.toLowerCase(Locale.US);
    int dot = n.lastIndexOf('.');
    String ext = dot >= 0 ? n.substring(dot + 1) : "";
    switch (ext) {
      case "jpg":
      case "jpeg":
        return "image/jpeg";
      case "png":
        return "image/png";
      case "gif":
        return "image/gif";
      case "webp":
        return "image/webp";
      case "heic":
        return "image/heic";
      case "mp4":
      case "m4v":
        return "video/mp4";
      case "mkv":
        return "video/x-matroska";
      case "mov":
        return "video/quicktime";
      case "webm":
        return "video/webm";
      case "3gp":
        return "video/3gpp";
      case "mp3":
        return "audio/mpeg";
      case "m4a":
        return "audio/mp4";
      case "ogg":
        return "audio/ogg";
      case "wav":
        return "audio/wav";
      case "pdf":
        return "application/pdf";
      case "txt":
      case "md":
      case "log":
        return "text/plain";
      case "zip":
        return "application/zip";
      case "apk":
        return "application/vnd.android.package-archive";
      default:
        return "application/octet-stream";
    }
  }
}
