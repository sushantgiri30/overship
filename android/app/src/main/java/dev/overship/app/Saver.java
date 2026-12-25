package dev.overship.app;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.IOException;
import java.io.OutputStream;

/** Saves an accepted offer straight into the phone's default Downloads folder. */
final class Saver {
  interface Progress {
    void onProgress(long done, long total);
  }

  private Saver() {
  }

  /**
   * Accepts the offer, waits for the sender to upload the file (nothing was sent before we
   * accepted), downloads its bytes into {@code Download/<name>} (visible in Files → Downloads)
   * and returns the saved content Uri.
   *
   * @throws HubClient.ApiException when the laptop refused the accept (offer expired, already answered, …);
   *                                any other IOException means it was accepted but the download failed.
   */
  static Uri downloadToDownloads(Context ctx, HubClient h, String offerId, String fileName, Progress progress) throws IOException {
    HubClient.Resp r = h.offerAction(offerId, "accept");
    if (!r.ok()) throw new HubClient.ApiException(r.code, r.error());
    waitForUpload(h, offerId);
    return saveToDownloads(ctx, h, offerId, fileName, progress);
  }

  /**
   * The sender only starts uploading once we accept, so poll the offer until the bytes are
   * here. Gives up when the hub marks the offer failed/expired (the sender went away) —
   * the hub does that itself about three minutes after the accept, so this is bounded.
   */
  static void waitForUpload(HubClient h, String offerId) throws IOException {
    String lastErr = null;
    for (int i = 0; i < 2000; i++) {
      try {
        HubClient.OfferStatus st = h.offerInfo(offerId);
        if (st.uploaded) return;
        if (!"accepted".equals(st.state)) {
          throw new IOException("the sender stopped sending (" + st.state + ")");
        }
        lastErr = null;
      } catch (HubClient.ApiException ae) {
        // 404/410: the hub forgot the offer (restart, or it expired) — nothing to wait for.
        throw new IOException("the request expired before the file arrived");
      } catch (IOException e) {
        lastErr = e.getMessage() == null ? "connection lost" : e.getMessage();
      }
      try {
        Thread.sleep(300);
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
        throw new IOException("cancelled");
      }
    }
    throw new IOException(lastErr != null ? lastErr : "the sender did not send the file in time");
  }

  /**
   * Downloads an offer that was already accepted (into {@code Download/<name>}). On failure nothing
   * is left behind in Downloads.
   */
  static Uri saveToDownloads(Context ctx, HubClient h, String offerId, String fileName, Progress progress) throws IOException {
    ContentResolver cr = ctx.getContentResolver();
    ContentValues cv = new ContentValues();
    cv.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
    cv.put(MediaStore.MediaColumns.MIME_TYPE, MainActivity.mimeFor(fileName));
    cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
    cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
    Uri outUri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
    if (outUri == null) throw new IOException("could not create the file in Downloads");
    try {
      try (OutputStream os = cr.openOutputStream(outUri)) {
        if (os == null) throw new IOException("could not open the file in Downloads");
        h.download(offerId, os, new HubClient.Progress() {
          @Override
          public void onProgress(long done, long total) {
            if (progress != null) progress.onProgress(done, total);
          }
        });
      }
      ContentValues done = new ContentValues();
      done.put(MediaStore.MediaColumns.IS_PENDING, 0);
      cr.update(outUri, done, null, null);
      return outUri;
    } catch (IOException | RuntimeException e) {
      try {
        cr.delete(outUri, null, null);
      } catch (Exception ignored) {
      }
      throw e instanceof IOException ? (IOException) e : new IOException(e.getMessage() == null ? "download failed" : e.getMessage());
    }
  }
}
