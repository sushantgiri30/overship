package dev.overship.app;

import android.Manifest;
import android.app.Activity;
import android.content.ContentUris;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.LruCache;
import android.util.Size;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * WhatsApp-style gallery: a thumbnail grid of the phone's photos and videos.
 * Tap items to select them (numbered badges), then Send hands the chosen Uris
 * back to MainActivity, which uploads them like any other picked file.
 */
public class GalleryActivity extends Activity {
  static final int REQ_PERM = 7;
  static final String EXTRA_TARGET = "target";
  static final String EXTRA_URIS = "uris";
  static final int MAX_IMAGES = 400;
  static final int MAX_VIDEOS = 200;
  static final int COLS = 3;

  static final class Item {
    long id;
    Uri uri;
    String name;
    long size;
    long dateAdded; // seconds
    long durationMs; // videos only
    boolean video;
  }

  SharedPreferences prefs;
  final ArrayList<Item> items = new ArrayList<>();
  final LinkedHashMap<Long, Item> selected = new LinkedHashMap<>();
  final Handler main = new Handler(Looper.getMainLooper());
  final ExecutorService io = Executors.newSingleThreadExecutor();
  final ExecutorService thumbs = Executors.newFixedThreadPool(3);
  final LruCache<String, Bitmap> thumbCache = new LruCache<String, Bitmap>(240) {
    @Override
    protected int sizeOf(String key, Bitmap value) {
      return 1;
    }
  };

  String targetName = "";
  GridView grid;
  TextView titleView, emptyText, sendBtn, countText;
  ProgressBar loading;
  LinearLayout emptyBox, bottomBar;
  GalleryAdapter adapter;
  int cellSize;

  @Override
  protected void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    Ui.init(this);
    prefs = getSharedPreferences("overship", MODE_PRIVATE);
    Ui.applyTheme(resolveDark());
    targetName = getIntent().getStringExtra(EXTRA_TARGET);
    if (targetName == null) targetName = "";

    buildUi();
    if (hasPermission()) {
      loadMedia();
    } else {
      showNeedPermission();
      requestMediaPermission();
    }
  }

  @Override
  protected void onDestroy() {
    super.onDestroy();
    io.shutdownNow();
    thumbs.shutdownNow();
  }

  // ---- theme ---------------------------------------------------------------
  static boolean resolveDarkFor(SharedPreferences prefs, Configuration cfg) {
    String m = prefs.getString("theme", "system");
    if ("dark".equals(m)) return true;
    if ("light".equals(m)) return false;
    int night = cfg.uiMode & Configuration.UI_MODE_NIGHT_MASK;
    return night == Configuration.UI_MODE_NIGHT_YES;
  }

  boolean resolveDark() {
    return resolveDarkFor(prefs, getResources().getConfiguration());
  }

  // ---- permissions ----------------------------------------------------------
  static final String PERM_VISUAL_SELECTED = "android.permission.READ_MEDIA_VISUAL_USER_SELECTED";

  boolean hasPermission() {
    // Android 14+ lets the user grant access to only some photos ("Select photos and videos");
    // that is enough for the gallery, which then lists just those.
    if (Build.VERSION.SDK_INT >= 34 && checkSelfPermission(PERM_VISUAL_SELECTED) == PackageManager.PERMISSION_GRANTED) return true;
    if (Build.VERSION.SDK_INT >= 33) {
      return checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
          && checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED;
    }
    return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
  }

  void requestMediaPermission() {
    try {
      if (Build.VERSION.SDK_INT >= 34) {
        requestPermissions(new String[]{Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, PERM_VISUAL_SELECTED}, REQ_PERM);
      } else if (Build.VERSION.SDK_INT >= 33) {
        requestPermissions(new String[]{Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO}, REQ_PERM);
      } else {
        requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, REQ_PERM);
      }
    } catch (Exception ignored) {
    }
  }

  @Override
  public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
    super.onRequestPermissionsResult(requestCode, permissions, grantResults);
    if (requestCode != REQ_PERM) return;
    if (hasPermission()) {
      emptyBox.setVisibility(View.GONE);
      loadMedia();
    } else {
      showNeedPermission();
    }
  }

  // ---- UI -----------------------------------------------------------------
  void buildUi() {
    Window w = getWindow();
    w.setStatusBarColor(Ui.BG);
    w.setNavigationBarColor(Ui.BG);
    w.getDecorView().setSystemUiVisibility(Ui.dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);

    LinearLayout root = Ui.col(this);
    root.setBackgroundColor(Ui.BG);
    setContentView(root);

    // Header: Cancel · title
    LinearLayout head = Ui.row(this);
    head.setPadding(Ui.dp(12), Ui.dp(10), Ui.dp(12), Ui.dp(8));
    TextView cancel = Ui.text(this, "Cancel", 14.5f, Ui.ACCENT, true);
    cancel.setPadding(Ui.dp(8), Ui.dp(6), Ui.dp(8), Ui.dp(6));
    cancel.setClickable(true);
    cancel.setOnClickListener(new View.OnClickListener() {
      @Override
      public void onClick(View v) {
        finish();
      }
    });
    head.addView(cancel);
    titleView = Ui.text(this, "Photos & videos", 17.5f, Ui.TEXT, true);
    titleView.setGravity(Gravity.CENTER);
    LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    tlp.setMargins(0, 0, Ui.dp(52), 0); // balances the Cancel button so the title sits centred
    head.addView(titleView, tlp);
    root.addView(head);

    View rule = new View(this);
    rule.setBackgroundColor(Ui.LINE);
    root.addView(rule, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Ui.dp(0.7f))));

    // Grid + empty/loading overlays. The grid is fixed-height inside a weighted container.
    FrameLayout body = new FrameLayout(this);
    LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
    root.addView(body, blp);

    int spacing = Ui.dp(2);
    int widthDp = getResources().getDisplayMetrics().widthPixels;
    cellSize = (widthDp - spacing * (COLS + 1)) / COLS;

    grid = new GridView(this);
    grid.setNumColumns(COLS);
    grid.setHorizontalSpacing(spacing);
    grid.setVerticalSpacing(spacing);
    grid.setStretchMode(GridView.NO_STRETCH);
    grid.setColumnWidth(cellSize);
    grid.setPadding(spacing, spacing, spacing, spacing);
    grid.setClipToPadding(false);
    grid.setBackgroundColor(Ui.BG);
    grid.setVerticalScrollBarEnabled(false);
    grid.setSelector(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
    adapter = new GalleryAdapter();
    grid.setAdapter(adapter);
    body.addView(grid, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

    // Empty / permission / loading state
    emptyBox = Ui.col(this);
    emptyBox.setGravity(Gravity.CENTER);
    emptyBox.setPadding(Ui.dp(28), Ui.dp(28), Ui.dp(28), Ui.dp(28));
    emptyText = Ui.text(this, "", 14f, Ui.MUTED, false);
    emptyText.setGravity(Gravity.CENTER);
    emptyText.setLineSpacing(0f, 1.2f);
    emptyBox.addView(emptyText);
    body.addView(emptyBox, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    emptyBox.setVisibility(View.GONE);

    loading = new ProgressBar(this);
    FrameLayout.LayoutParams llp = new FrameLayout.LayoutParams(Ui.dp(36), Ui.dp(36), Gravity.CENTER);
    body.addView(loading, llp);
    loading.setVisibility(View.GONE);

    // Bottom bar: count hint + Send button
    View rule2 = new View(this);
    rule2.setBackgroundColor(Ui.LINE);
    root.addView(rule2, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Ui.dp(0.7f))));
    bottomBar = Ui.row(this);
    bottomBar.setPadding(Ui.dp(16), Ui.dp(10), Ui.dp(12), Ui.dp(12));
    countText = Ui.text(this, "Tap photos or videos to select", 12.5f, Ui.MUTED, false);
    countText.setSingleLine(true);
    countText.setEllipsize(android.text.TextUtils.TruncateAt.END);
    bottomBar.addView(countText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    sendBtn = Ui.text(this, "Send", 14.5f, Ui.ON_ACCENT, true);
    sendBtn.setGravity(Gravity.CENTER);
    sendBtn.setPadding(Ui.dp(20), Ui.dp(10), Ui.dp(20), Ui.dp(10));
    sendBtn.setBackground(Ui.pressable(Ui.ACCENT, 22f));
    sendBtn.setOnClickListener(new View.OnClickListener() {
      @Override
      public void onClick(View v) {
        sendSelected();
      }
    });
    bottomBar.addView(sendBtn);
    root.addView(bottomBar);
    updateBottom();
  }

  void updateBottom() {
    if (sendBtn == null || countText == null) return;
    int n = selected.size();
    if (n == 0) {
      countText.setText("Tap photos or videos to select");
      sendBtn.setText("Send");
      sendBtn.setAlpha(0.45f);
      sendBtn.setEnabled(false);
    } else {
      countText.setText(n + (n == 1 ? " item selected" : " items selected"));
      sendBtn.setText("Send " + n + " →  " + (targetName.isEmpty() ? "device" : targetName));
      sendBtn.setAlpha(1f);
      sendBtn.setEnabled(true);
    }
  }

  void showNeedPermission() {
    emptyBox.setVisibility(View.VISIBLE);
    emptyText.setText("Overship needs access to your photos and videos to show them here.\n\nTap below to allow it — or cancel and use Files to send any file.");
    emptyBox.removeAllViews();
    emptyBox.addView(emptyText);
    TextView allow = Ui.text(this, "Allow access", 14.5f, Ui.ON_ACCENT, true);
    allow.setGravity(Gravity.CENTER);
    allow.setPadding(Ui.dp(20), Ui.dp(10), Ui.dp(20), Ui.dp(10));
    allow.setBackground(Ui.pressable(Ui.ACCENT, 22f));
    allow.setClickable(true);
    allow.setOnClickListener(new View.OnClickListener() {
      @Override
      public void onClick(View v) {
        requestMediaPermission();
      }
    });
    emptyBox.addView(allow, Ui.lpm(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 16, 0, 0));
    bottomBar.setVisibility(View.GONE);
    grid.setVisibility(View.GONE);
  }

  // ---- loading media -------------------------------------------------------
  void loadMedia() {
    loading.setVisibility(View.VISIBLE);
    emptyBox.setVisibility(View.GONE);
    io.execute(new Runnable() {
      @Override
      public void run() {
        final ArrayList<Item> out = new ArrayList<>();
        try {
          queryImages(out);
        } catch (Exception ignored) {
        }
        try {
          queryVideos(out);
        } catch (Exception ignored) {
        }
        Collections.sort(out, new Comparator<Item>() {
          @Override
          public int compare(Item a, Item b) {
            return Long.compare(b.dateAdded, a.dateAdded);
          }
        });
        main.post(new Runnable() {
          @Override
          public void run() {
            if (isFinishing() || isDestroyed()) return;
            loading.setVisibility(View.GONE);
            items.clear();
            items.addAll(out);
            selected.clear();
            adapter.notifyDataSetChanged();
            updateBottom();
            if (items.isEmpty()) {
              emptyBox.setVisibility(View.VISIBLE);
              emptyBox.removeAllViews();
              emptyText.setText("No photos or videos found on this phone.");
              emptyBox.addView(emptyText);
            } else {
              emptyBox.setVisibility(View.GONE);
            }
          }
        });
      }
    });
  }

  void queryImages(List<Item> out) {
    Uri base = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
    String[] proj = {
        MediaStore.MediaColumns._ID,
        MediaStore.MediaColumns.DISPLAY_NAME,
        MediaStore.MediaColumns.SIZE,
        MediaStore.MediaColumns.DATE_ADDED
    };
    try (Cursor c = getContentResolver().query(base, proj, null, null, MediaStore.MediaColumns.DATE_ADDED + " DESC")) {
      if (c == null) return;
      int n = 0;
      while (c.moveToNext() && n < MAX_IMAGES) {
        Item it = new Item();
        it.id = c.getLong(0);
        it.name = c.getString(1);
        it.size = c.getLong(2);
        it.dateAdded = c.getLong(3);
        it.uri = ContentUris.withAppendedId(base, it.id);
        it.video = false;
        if (it.name == null || it.name.trim().isEmpty()) it.name = "photo-" + it.id + ".jpg";
        out.add(it);
        n++;
      }
    }
  }

  void queryVideos(List<Item> out) {
    Uri base = MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
    String[] proj = {
        MediaStore.MediaColumns._ID,
        MediaStore.MediaColumns.DISPLAY_NAME,
        MediaStore.MediaColumns.SIZE,
        MediaStore.MediaColumns.DATE_ADDED,
        MediaStore.Video.Media.DURATION
    };
    try (Cursor c = getContentResolver().query(base, proj, null, null, MediaStore.MediaColumns.DATE_ADDED + " DESC")) {
      if (c == null) return;
      int n = 0;
      while (c.moveToNext() && n < MAX_VIDEOS) {
        Item it = new Item();
        it.id = c.getLong(0) + 1_000_000_000L; // keep video ids distinct from image ids in `selected`
        it.name = c.getString(1);
        it.size = c.getLong(2);
        it.dateAdded = c.getLong(3);
        it.durationMs = c.isNull(4) ? 0 : c.getLong(4);
        it.uri = ContentUris.withAppendedId(base, c.getLong(0));
        it.video = true;
        if (it.name == null || it.name.trim().isEmpty()) it.name = "video-" + c.getLong(0) + ".mp4";
        out.add(it);
        n++;
      }
    }
  }

  // ---- selection --------------------------------------------------------------
  void toggle(Item it) {
    if (selected.containsKey(it.id)) selected.remove(it.id);
    else selected.put(it.id, it);
    adapter.notifyDataSetChanged();
    updateBottom();
  }

  void sendSelected() {
    if (selected.isEmpty()) return;
    ArrayList<Uri> uris = new ArrayList<>();
    for (Item it : selected.values()) uris.add(it.uri);
    Intent r = new Intent();
    r.putParcelableArrayListExtra(EXTRA_URIS, uris);
    setResult(RESULT_OK, r);
    finish();
  }

  static String fmtDuration(long ms) {
    long s = Math.max(0, ms / 1000);
    if (s >= 3600) return String.format(Locale.US, "%d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60);
    return String.format(Locale.US, "%d:%02d", s / 60, s % 60);
  }

  // ---- grid adapter -----------------------------------------------------------
  final class GalleryAdapter extends BaseAdapter {
    @Override
    public int getCount() {
      return items.size();
    }

    @Override
    public Object getItem(int position) {
      return items.get(position);
    }

    @Override
    public long getItemId(int position) {
      return items.get(position).id;
    }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
      final Item it = items.get(position);
      Cell cell;
      if (convertView instanceof Cell) {
        cell = (Cell) convertView;
      } else {
        cell = new Cell(GalleryActivity.this);
      }
      cell.bind(it, position);
      return cell;
    }
  }

  final class Cell extends FrameLayout {
    final ImageView img;
    final TextView badge;
    final TextView dur;
    final TextView playIcon;
    Item bound;

    Cell(android.content.Context c) {
      super(c);
      setLayoutParams(new GridView.LayoutParams(cellSize, cellSize));

      img = new ImageView(c);
      img.setScaleType(ImageView.ScaleType.CENTER_CROP);
      img.setBackgroundColor(Ui.CHIP);
      addView(img, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

      // subtle bottom scrim for the duration label on videos
      dur = Ui.text(this.getContext(), "", 11f, 0xFFFFFFFF, true);
      dur.setPadding(Ui.dp(5), Ui.dp(2), Ui.dp(5), Ui.dp(2));
      dur.setBackground(Ui.round(0x99000000, 5f));
      FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.END);
      dlp.setMargins(0, 0, Ui.dp(4), Ui.dp(4));
      addView(dur, dlp);

      playIcon = Ui.text(this.getContext(), "▶", 13f, 0xFFFFFFFF, true);
      playIcon.setGravity(Gravity.CENTER);
      playIcon.setBackground(circle(0xB3000000, 0x66FFFFFF, 1.2f, 32));
      FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(Ui.dp(34), Ui.dp(34), Gravity.CENTER);
      addView(playIcon, plp);

      badge = Ui.text(this.getContext(), "", 13f, 0xFFFFFFFF, true);
      badge.setGravity(Gravity.CENTER);
      FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(Ui.dp(26), Ui.dp(26), Gravity.TOP | Gravity.END);
      blp.setMargins(0, Ui.dp(5), Ui.dp(5), 0);
      addView(badge, blp);

      setOnClickListener(new OnClickListener() {
        @Override
        public void onClick(View v) {
          if (bound != null) toggle(bound);
        }
      });
    }

    void bind(Item it, int position) {
      bound = it;
      setContentDescription(it.name + (it.video ? ", video" : ", photo"));

      // thumbnail
      String key = it.uri.toString();
      Bitmap cached = thumbCache.get(key);
      img.setTag(key);
      if (cached != null) {
        img.setImageBitmap(cached);
      } else {
        img.setImageDrawable(null);
        thumbs.execute(new Runnable() {
          @Override
          public void run() {
            Bitmap bm = null;
            try {
              bm = getContentResolver().loadThumbnail(it.uri, new Size(320, 320), null);
            } catch (Exception ignored) {
            }
            final Bitmap fbm = bm;
            if (fbm != null) {
              main.post(new Runnable() {
                @Override
                public void run() {
                  thumbCache.put(key, fbm);
                  if (key.equals(img.getTag())) img.setImageBitmap(fbm);
                }
              });
            }
          }
        });
      }

      // video badge
      if (it.video) {
        playIcon.setVisibility(View.VISIBLE);
        dur.setVisibility(View.VISIBLE);
        dur.setText(fmtDuration(it.durationMs));
      } else {
        playIcon.setVisibility(View.GONE);
        dur.setVisibility(View.GONE);
      }

      // selection badge: numbered circle when selected, hollow ring when not
      int idx = -1;
      int n = 0;
      for (Long id : selected.keySet()) {
        n++;
        if (id == it.id) idx = n;
      }
      if (idx > 0) {
        badge.setText(String.valueOf(idx));
        badge.setBackground(circle(0xFFFFFFFF, Ui.ACCENT, 2.5f, 26));
        badge.setTextColor(Ui.ACCENT);
      } else {
        badge.setText("");
        badge.setBackground(circle(0x55000000, 0xFFFFFFFF, 2f, 26));
      }
    }
  }

  static GradientDrawable circle(int fill, int stroke, float strokeDp, int sizeDp) {
    GradientDrawable g = new GradientDrawable();
    g.setShape(GradientDrawable.OVAL);
    g.setColor(fill);
    g.setStroke(Math.max(1, Ui.dp(strokeDp)), stroke);
    return g;
  }
}
