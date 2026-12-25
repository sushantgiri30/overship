package dev.overship.app;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.Locale;

/**
 * Gives the camera app a private file in our cache to write a photo or clip into:
 * content://dev.overship.app.capture/IMG_20260101_120000.jpg
 *
 * The provider is not exported — nothing else can reach it on its own. MainActivity grants
 * the camera app access to one Uri at a time (grantUriPermission + ClipData) while a shot is
 * being taken, which is what camera apps on Android 11+ need to write their output. The file
 * never touches shared storage, so no storage permission is involved.
 */
public final class CaptureProvider extends ContentProvider {

  static final String AUTHORITY = "dev.overship.app.capture";

  /** The cache folder that holds capture output (created on demand). */
  static File dir(Context ctx) {
    File d = new File(ctx.getCacheDir(), "capture");
    if (!d.exists()) d.mkdirs();
    return d;
  }

  /** The content:// address of a capture file, given its plain file name. */
  static Uri uriFor(String name) {
    return Uri.parse("content://" + AUTHORITY + "/" + Uri.encode(name));
  }

  /** The cache file behind a capture Uri, or null when the Uri is not one of ours. */
  static File fileFor(Context ctx, Uri uri) {
    if (ctx == null || uri == null) return null;
    if (!AUTHORITY.equals(uri.getAuthority())) return null;
    String name = uri.getLastPathSegment();
    if (name == null || name.isEmpty() || name.contains("/") || name.contains("\\") || name.contains("..")) return null;
    return new File(dir(ctx), name);
  }

  @Override
  public boolean onCreate() {
    return true;
  }

  @Override
  public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
    Context ctx = getContext();
    File f = fileFor(ctx, uri);
    if (f == null) throw new FileNotFoundException("not a capture file");
    int bits = 0;
    if (mode != null) {
      if (mode.contains("w")) {
        bits |= ParcelFileDescriptor.MODE_WRITE_ONLY | ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_TRUNCATE;
      }
      if (mode.contains("r") && !mode.contains("w")) bits |= ParcelFileDescriptor.MODE_READ_ONLY;
    }
    if (bits == 0) bits = ParcelFileDescriptor.MODE_READ_ONLY;
    return ParcelFileDescriptor.open(f, bits);
  }

  @Override
  public String getType(Uri uri) {
    String name = uri == null ? null : uri.getLastPathSegment();
    if (name == null) return "application/octet-stream";
    return name.toLowerCase(Locale.US).endsWith(".mp4") ? "video/mp4" : "image/jpeg";
  }

  @Override
  public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
    File f = fileFor(getContext(), uri);
    if (f == null) return null;
    String[] cols = projection != null ? projection
        : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
    MatrixCursor c = new MatrixCursor(cols, 1);
    Object[] row = new Object[cols.length];
    for (int i = 0; i < cols.length; i++) {
      if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) row[i] = f.getName();
      else if (OpenableColumns.SIZE.equals(cols[i])) row[i] = f.exists() ? f.length() : 0L;
      else row[i] = null;
    }
    c.addRow(row);
    return c;
  }

  @Override
  public Uri insert(Uri uri, ContentValues values) {
    return null;
  }

  @Override
  public int delete(Uri uri, String selection, String[] selectionArgs) {
    File f = fileFor(getContext(), uri);
    return f != null && f.exists() && f.delete() ? 1 : 0;
  }

  @Override
  public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
    return 0;
  }
}
