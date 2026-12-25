package dev.overship.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Talks to an overshipd hub over plain HTTP (the same API the browser page uses).
 * Dependency-free on purpose (java.net + org.json) so it can also be exercised on a desktop JVM.
 */
public final class HubClient {

  public interface Progress {
    void onProgress(long done, long total);
  }

  /** Non-2xx answer from the hub; the message is the hub's "error" field when present. */
  public static final class ApiException extends IOException {
    public final int code;

    ApiException(int code, String message) {
      super(message);
      this.code = code;
    }
  }

  public static final class Resp {
    public final int code;
    public final String body;

    Resp(int code, String body) {
      this.code = code;
      this.body = body;
    }

    public boolean ok() {
      return code >= 200 && code < 300;
    }

    public JSONObject json() {
      try {
        return new JSONObject(body == null ? "" : body);
      } catch (Exception e) {
        return new JSONObject();
      }
    }

    public String error() {
      try {
        JSONObject o = new JSONObject(body);
        if (o.has("error")) return o.optString("error");
      } catch (Exception ignored) {
      }
      return "HTTP " + code;
    }
  }

  public static final class Device {
    public String id = "", name = "", kind = "";
  }

  public static final class Incoming {
    public String id = "", from = "", file = "";
    public long size, at;
    /** True when the hub holds a tiny preview picture for this offer (never the file itself). */
    public boolean hasPreview;
  }

  public static final class Sent {
    public String id = "", toId = "", toName = "", file = "", state = "";
    public long size;
    public boolean delivered;
    /** False from "accepted" until the sender has actually uploaded the bytes. */
    public boolean uploaded;
  }

  /** GET /api/offers/<id> — where one of our offers stands. */
  public static final class OfferStatus {
    public String id = "", state = "", toName = "", file = "";
    public long size;
    public boolean uploaded, delivered;
  }

  public static final class State {
    public String myName = "", device = "";
    public final List<Device> devices = new ArrayList<>();
    public final List<Incoming> incoming = new ArrayList<>();
    public final List<Sent> sent = new ArrayList<>();
  }

  public final String host;
  public final int port;
  private final String base;

  public HubClient(String host, int port) {
    this.host = host;
    this.port = port;
    this.base = "http://" + (host.indexOf(':') >= 0 && !host.startsWith("[") ? "[" + host + "]" : host) + ":" + port;
  }

  public String base() {
    return base;
  }

  /** encodeURIComponent-compatible percent encoding (the hub decodes %XX only, spaces become %20). */
  public static String uriComponent(String s) {
    if (s == null) return "";
    StringBuilder sb = new StringBuilder();
    for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
      int c = b & 0xff;
      if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
          || c == '-' || c == '_' || c == '.' || c == '!' || c == '~' || c == '*' || c == '\'' || c == '(' || c == ')') {
        sb.append((char) c);
      } else {
        sb.append('%');
        sb.append(Character.toUpperCase(Character.forDigit((c >> 4) & 0xf, 16)));
        sb.append(Character.toUpperCase(Character.forDigit(c & 0xf, 16)));
      }
    }
    return sb.toString();
  }

  // ---- Low level ----------------------------------------------------------

  private HttpURLConnection open(String method, String path, int connectMs, int readMs) throws IOException {
    HttpURLConnection c = (HttpURLConnection) new URL(base + path).openConnection();
    c.setRequestMethod(method);
    c.setConnectTimeout(connectMs);
    c.setReadTimeout(readMs);
    c.setUseCaches(false);
    c.setRequestProperty("Accept", "application/json");
    return c;
  }

  private static String readAll(InputStream in, int limit) throws IOException {
    if (in == null) return "";
    try (InputStream s = in) {
      ByteArrayOutputStream bo = new ByteArrayOutputStream();
      byte[] buf = new byte[8192];
      int n;
      while ((n = s.read(buf)) > 0) {
        bo.write(buf, 0, n);
        if (bo.size() > limit) throw new IOException("response too large");
      }
      return bo.toString("UTF-8");
    }
  }

  private static Resp read(HttpURLConnection c) throws IOException {
    int code = c.getResponseCode();
    String body = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream(), 4 << 20);
    c.disconnect();
    return new Resp(code, body);
  }

  // ---- API calls ----------------------------------------------------------

  /** GET /api/status — used to check that a hub is reachable; returns its JSON (device, port, ...). */
  public JSONObject status(int readMs) throws IOException {
    Resp r = read(open("GET", "/api/status", readMs, readMs));
    if (!r.ok()) throw new IOException("hub answered " + r.code);
    return r.json();
  }

  /** POST /api/join → {id, name}. */
  public Resp join(String name, String existingId) throws IOException {
    JSONObject body = new JSONObject();
    try {
      body.put("name", name == null ? "" : name);
      if (existingId != null && !existingId.isEmpty()) body.put("id", existingId);
    } catch (Exception e) {
      throw new IOException("bad join body");
    }
    return postJson("/api/join", body, 6000);
  }

  public Resp postJson(String path, JSONObject body, int timeoutMs) throws IOException {
    byte[] data = body == null ? new byte[0] : body.toString().getBytes(StandardCharsets.UTF_8);
    HttpURLConnection c = open("POST", path, timeoutMs, timeoutMs);
    c.setDoOutput(true);
    c.setFixedLengthStreamingMode(data.length);
    c.setRequestProperty("Content-Type", "application/json");
    try (OutputStream os = c.getOutputStream()) {
      os.write(data);
    }
    return read(c);
  }

  /** GET /api/state?id=… — heartbeat + devices/incoming/sent. Returns null when the client timed out (410). */
  public State state(String clientId) throws IOException {
    Resp r = read(open("GET", "/api/state?id=" + uriComponent(clientId), 3000, 5000));
    if (r.code == 410) return null;
    if (!r.ok()) throw new IOException("state: " + r.error());
    return parseState(r.json());
  }

  static State parseState(JSONObject o) {
    State s = new State();
    s.myName = o.optString("name", "");
    JSONObject me = o.optJSONObject("me");
    if (me != null) s.myName = me.optString("name", s.myName);
    s.device = o.optString("device", "");
    JSONArray devs = o.optJSONArray("devices");
    if (devs != null) {
      for (int i = 0; i < devs.length(); i++) {
        JSONObject d = devs.optJSONObject(i);
        if (d == null) continue;
        Device x = new Device();
        x.id = d.optString("id", "");
        x.name = d.optString("name", "");
        x.kind = d.optString("kind", "");
        s.devices.add(x);
      }
    }
    JSONArray inc = o.optJSONArray("incoming");
    if (inc != null) {
      for (int i = 0; i < inc.length(); i++) {
        JSONObject d = inc.optJSONObject(i);
        if (d == null) continue;
        Incoming x = new Incoming();
        x.id = d.optString("id", "");
        x.from = d.optString("from", "");
        x.file = d.optString("file", "");
        x.size = d.optLong("size", 0);
        x.at = d.optLong("at", 0);
        x.hasPreview = d.optBoolean("preview", false);
        s.incoming.add(x);
      }
    }
    JSONArray sentA = o.optJSONArray("sent");
    if (sentA != null) {
      for (int i = 0; i < sentA.length(); i++) {
        JSONObject d = sentA.optJSONObject(i);
        if (d == null) continue;
        Sent x = new Sent();
        x.id = d.optString("id", "");
        x.toId = d.optString("to_id", "");
        x.toName = d.optString("to_name", "");
        x.file = d.optString("file", "");
        x.state = d.optString("state", "");
        x.size = d.optLong("size", 0);
        x.delivered = d.optBoolean("delivered", false);
        x.uploaded = d.optBoolean("uploaded", false);
        s.sent.add(x);
      }
    }
    return s;
  }

  /** POST /api/offers/<id>/accept|decline. */
  public Resp offerAction(String offerId, String action) throws IOException {
    if (!"accept".equals(action) && !"decline".equals(action)) throw new IOException("bad action");
    HttpURLConnection c = open("POST", "/api/offers/" + uriComponent(offerId) + "/" + action, 6000, 10000);
    c.setDoOutput(true);
    c.setFixedLengthStreamingMode(0);
    try (OutputStream os = c.getOutputStream()) {
      // no body
    }
    return read(c);
  }

  /** GET /api/offers/<id> → raw answer (200 with the status JSON, 404 when the offer is gone). */
  public Resp offerStatus(String offerId) throws IOException {
    return read(open("GET", "/api/offers/" + uriComponent(offerId), 4000, 5000));
  }

  /** GET /api/offers/<id> parsed; throws ApiException when the offer is unknown. */
  public OfferStatus offerInfo(String offerId) throws IOException {
    Resp r = offerStatus(offerId);
    if (!r.ok()) throw new ApiException(r.code, r.error());
    JSONObject j = r.json();
    OfferStatus st = new OfferStatus();
    st.id = j.optString("id", offerId);
    st.state = j.optString("state", "");
    st.toName = j.optString("to_name", "");
    st.file = j.optString("file", "");
    st.size = j.optLong("size", 0);
    st.uploaded = j.optBoolean("uploaded", false);
    st.delivered = j.optBoolean("delivered", false);
    return st;
  }

  /**
   * POST /api/offers — creates an offer: only the metadata (recipient, name, size) and,
   * for pictures, a tiny preview. No file bytes are sent here; the hub tells the recipient
   * and the file itself is uploaded later with {@link #uploadContent} once they accept.
   * Returns {ok, id, to_name, size, uploaded} or throws ApiException.
   */
  public JSONObject createOffer(JSONObject meta) throws IOException {
    Resp r = postJson("/api/offers", meta, 15000);
    if (!r.ok()) throw new ApiException(r.code, r.error());
    return r.json();
  }

  /**
   * POST /api/offers/<id>/content — uploads the file itself for an offer the recipient has
   * accepted. Streams exactly {@code size} bytes from {@code in} (which is closed afterwards).
   * Throws ApiException when the hub refuses (expired, declined, wrong size, …).
   */
  public JSONObject uploadContent(String offerId, String fromId, long size, InputStream in, Progress progress) throws IOException {
    HttpURLConnection c = open("POST", "/api/offers/" + uriComponent(offerId) + "/content", 5000, 300000);
    c.setDoOutput(true);
    c.setFixedLengthStreamingMode(size);
    c.setRequestProperty("Content-Type", "application/octet-stream");
    c.setRequestProperty("X-Overship-From-Id", fromId == null ? "" : fromId);
    try (InputStream src = in; OutputStream os = c.getOutputStream()) {
      byte[] buf = new byte[64 * 1024];
      long done = 0;
      int n;
      while ((n = src.read(buf)) > 0) {
        if (done + n > size) throw new IOException("file changed while sending");
        os.write(buf, 0, n);
        done += n;
        if (progress != null) progress.onProgress(done, size);
      }
      if (done != size) throw new IOException("file changed while sending");
      os.flush();
    }
    Resp r;
    try {
      r = read(c);
    } catch (IOException e) {
      c.disconnect();
      throw e;
    }
    if (!r.ok()) throw new ApiException(r.code, r.error());
    return r.json();
  }

  /** GET /api/offers/<id>/preview — the tiny JPEG preview of an offer (a few KB, not the file). */
  public byte[] preview(String offerId) throws IOException {
    HttpURLConnection c = open("GET", "/api/offers/" + uriComponent(offerId) + "/preview", 4000, 6000);
    try {
      int code = c.getResponseCode();
      if (code != 200) {
        String body = readAll(c.getErrorStream(), 65536);
        Resp r = new Resp(code, body);
        throw new ApiException(code, r.error());
      }
      try (InputStream in = c.getInputStream()) {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
          bo.write(buf, 0, n);
          if (bo.size() > 400 * 1024) throw new IOException("preview too large");
        }
        return bo.toByteArray();
      }
    } finally {
      c.disconnect();
    }
  }

  /** GET /api/offers/<id>/content — streams an accepted offer into {@code out}. Returns bytes copied. */
  public long download(String offerId, OutputStream out, Progress progress) throws IOException {
    HttpURLConnection c = open("GET", "/api/offers/" + uriComponent(offerId) + "/content", 5000, 30000);
    try {
      int code = c.getResponseCode();
      if (code != 200) {
        String body = readAll(c.getErrorStream(), 65536);
        Resp r = new Resp(code, body);
        throw new ApiException(code, r.error());
      }
      long total = c.getContentLengthLong();
      long done = 0;
      try (InputStream in = c.getInputStream()) {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) {
          out.write(buf, 0, n);
          done += n;
          if (progress != null) progress.onProgress(done, total > 0 ? total : done);
        }
      }
      out.flush();
      return done;
    } finally {
      c.disconnect();
    }
  }
}
