//! The page served on http://<laptop>:53317/ — works in any phone or computer
//! browser. Each visitor registers as a device (name + id), picks a recipient,
//! sends a request, and accepts or declines requests addressed to them.
//!
//! Sending is offer-first: the page posts the file's name, size and (for pictures)
//! a tiny JPEG preview, waits for the recipient to accept, and only then uploads
//! the file itself. Declining transfers nothing but that small metadata.

pub fn escape_html(s: &str) -> String {
    s.replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
        .replace('"', "&quot;")
}

pub fn upload_page(device: &str, recv_display: &str) -> String {
    PAGE.replace("{{DEVICE}}", &escape_html(device))
        .replace("{{DEVICE_JSON}}", &format!("\"{}\"", escape_html(device).replace('\\', "\\\\")))
        .replace("{{RECV_DIR}}", &escape_html(recv_display))
}

const PAGE: &str = r##"<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">
<meta name="theme-color" content="#111318">
<title>Overship — {{DEVICE}}</title>
<style>
  :root { color-scheme: dark light; --bg:#111318; --card:#191c23; --line:#2a2f3a; --fg:#eef1f6; --dim:#98a1b3; --accent:#7aa7ff; --accent-ink:#0d1526; --ok:#5ed39a; --bad:#ff7b72; --warn:#e8b04a; --track:#252a35; }
  @media (prefers-color-scheme: light) { :root { --bg:#f3f5f9; --card:#ffffff; --line:#dfe4ee; --fg:#161a22; --dim:#5c6678; --accent:#2f6bff; --accent-ink:#ffffff; --ok:#18915a; --bad:#c9352b; --warn:#9a6a00; --track:#e7ebf3; } }
  * { box-sizing: border-box; }
  body { margin:0; background:var(--bg); color:var(--fg); font:15px/1.45 system-ui, -apple-system, "Segoe UI", Roboto, sans-serif; display:flex; justify-content:center; }
  main { width:100%; max-width:580px; padding:22px 16px 44px; }
  h1 { font-size:21px; font-weight:650; margin:0 0 2px; letter-spacing:-.01em; }
  h2 { font-size:12px; font-weight:650; text-transform:uppercase; letter-spacing:.08em; color:var(--dim); margin:22px 0 8px; }
  .sub { color:var(--dim); font-size:13px; margin:0 0 14px; }
  .me { display:flex; align-items:center; gap:8px; background:var(--card); border:1px solid var(--line); border-radius:999px; padding:6px 8px 6px 14px; font-size:13px; width:fit-content; max-width:100%; margin-bottom:16px; }
  .me .dot { width:8px; height:8px; border-radius:50%; background:var(--ok); flex:none; }
  .me b { overflow:hidden; text-overflow:ellipsis; white-space:nowrap; }
  .me button { margin-left:auto; background:var(--track); color:var(--fg); border:0; border-radius:999px; padding:4px 11px; font:inherit; font-size:12px; cursor:pointer; flex:none; }
  .card { background:var(--card); border:1px solid var(--line); border-radius:16px; padding:14px; }
  .label { font-size:12px; color:var(--dim); margin-bottom:8px; }
  .chips { display:flex; flex-wrap:wrap; gap:8px; }
  .chip { display:inline-flex; align-items:center; gap:6px; background:var(--track); color:var(--fg); border:1.5px solid transparent; border-radius:999px; padding:8px 13px; font:inherit; font-size:13.5px; cursor:pointer; max-width:100%; }
  .chip .nm { overflow:hidden; text-overflow:ellipsis; white-space:nowrap; max-width:190px; }
  .chip .sub2 { color:var(--dim); font-size:11.5px; }
  .chip.sel { border-color:var(--accent); background:color-mix(in srgb, var(--accent) 18%, transparent); }
  .chip.sel .sub2 { color:var(--fg); }
  .chip:disabled { opacity:.45; cursor:default; }
  .empty { color:var(--dim); font-size:13px; }
  .drop { display:block; background:var(--card); border:1.5px dashed var(--line); border-radius:16px; padding:24px 18px; text-align:center; cursor:pointer; transition:border-color .15s; margin-top:14px; }
  .drop:active, .drop.hover { border-color:var(--accent); }
  .drop.off { opacity:.45; pointer-events:none; }
  .drop .big { font-size:16px; font-weight:600; }
  .drop .small { color:var(--dim); font-size:13px; margin-top:4px; }
  .drop svg { width:30px; height:30px; stroke:var(--accent); fill:none; stroke-width:1.8; stroke-linecap:round; stroke-linejoin:round; margin-bottom:6px; }
  input[type=file] { position:absolute; width:1px; height:1px; opacity:0; overflow:hidden; }
  .list { display:flex; flex-direction:column; gap:10px; }
  .item { background:var(--card); border:1px solid var(--line); border-radius:14px; padding:12px 14px; }
  .item.req { border-color:var(--accent); }
  .row { display:flex; justify-content:space-between; gap:10px; align-items:baseline; }
  .name { font-weight:600; font-size:14px; overflow-wrap:anywhere; }
  .meta { color:var(--dim); font-size:12px; white-space:nowrap; flex:none; }
  .track { height:7px; border-radius:99px; background:var(--track); margin-top:9px; overflow:hidden; }
  .fill { height:100%; width:0; border-radius:99px; background:var(--accent); transition:width .12s linear; }
  .item.done .fill { background:var(--ok); }
  .item.fail .fill { background:var(--bad); }
  .state { font-size:12px; color:var(--dim); margin-top:7px; display:flex; justify-content:space-between; gap:8px; }
  .item.done .state { color:var(--ok); }
  .item.fail .state { color:var(--bad); }
  .item.wait .state { color:var(--warn); }
  .actions { display:flex; gap:8px; margin-top:10px; }
  .actions button { flex:1; border:0; border-radius:11px; padding:11px 12px; font:inherit; font-size:14px; font-weight:600; cursor:pointer; }
  .accept { background:var(--accent); color:var(--accent-ink); }
  .decline { background:var(--track); color:var(--fg); }
  .actions button:disabled { opacity:.5; }
  .offered { font-size:12.5px; color:var(--dim); margin-top:2px; }
  .thumb { display:block; width:auto; max-width:100%; height:auto; max-height:200px; min-width:64px; min-height:48px; object-fit:cover; border-radius:10px; margin:0 0 10px; background:var(--track); }
  .thumb.hide { display:none; }
  footer { margin-top:26px; color:var(--dim); font-size:12px; text-align:center; line-height:1.6; }
  code { background:var(--track); padding:1px 6px; border-radius:5px; font-size:11.5px; }
  .hide { display:none !important; }
</style>
</head>
<body>
<main>
  <h1>Overship</h1>
  <p class="sub" id="sub">On the same Wi-Fi — files go straight between devices, nowhere else.</p>

  <div class="me" title="Your device ID on this network">
    <span class="dot" id="meDot"></span>
    <span>You are <b id="meName">…</b></span>
    <button id="rename" type="button">Rename</button>
  </div>

  <section class="card">
    <div class="label">Send to</div>
    <div class="chips" id="targets"><span class="empty">Looking for devices…</span></div>
    <label class="drop off" id="drop" for="files">
      <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 16V4"/><path d="m6 9 6-6 6 6"/><path d="M4 17v2a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-2"/></svg>
      <div class="big" id="dropBig">Choose who to send to first</div>
      <div class="small" id="dropSmall">then tap to pick photos, videos, documents…</div>
    </label>
    <input id="files" type="file" multiple>
  </section>

  <div id="incomingWrap" class="hide">
    <h2>Requests for you</h2>
    <div class="list" id="incoming"></div>
  </div>

  <div id="sentWrap" class="hide">
    <h2>Sent</h2>
    <div class="list" id="sent"></div>
  </div>

  <footer>Files you accept are downloaded by your browser.<br>On the {{DEVICE}} itself they are saved in <code>{{RECV_DIR}}</code>.</footer>
</main>
<a id="dl" class="hide" href="#"></a>
<script>
(function () {
  'use strict';
  var device = {{DEVICE_JSON}};
  var LS_ID = 'overship.id', LS_NAME = 'overship.name', LS_TO = 'overship.to';
  var me = { id: null, name: null };
  var devices = [], selected = null, incoming = [], sent = [];
  var lastSig = { targets: '', incoming: '', sent: '' };
  var knownIncoming = {};      // offer id -> true once seen (so a dismissed prompt stays dismissed locally)
  var busy = {};

  function $(id) { return document.getElementById(id); }
  function fmt(n) {
    if (n < 1024) return n + ' B';
    if (n < 1048576) return (n / 1024).toFixed(1) + ' KB';
    if (n < 1073741824) return (n / 1048576).toFixed(1) + ' MB';
    return (n / 1073741824).toFixed(2) + ' GB';
  }
  function guessName() {
    var ua = navigator.userAgent || '';
    var base = /Android/i.test(ua) ? 'Android phone' : /iPhone|iPad|iPod/i.test(ua) ? 'iPhone' : /Linux/i.test(ua) ? 'Linux computer' : /Mac/i.test(ua) ? 'Mac' : /Windows/i.test(ua) ? 'Windows PC' : 'Device';
    return base + ' ' + Math.floor(10 + Math.random() * 90);
  }
  function kindIcon(kind) { return kind === 'laptop' ? '\u{1F4BB}' : '\u{1F4F1}'; }

  // ---- Identity ---------------------------------------------------------
  function join(first) {
    var body = { name: localStorage.getItem(LS_NAME) || guessName(), id: localStorage.getItem(LS_ID) || null };
    if (first) localStorage.setItem(LS_NAME, body.name);
    return fetch('/api/join', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) })
      .then(function (r) { return r.json(); })
      .then(function (d) {
        if (!d || !d.id) throw new Error('join failed');
        me = { id: d.id, name: d.name };
        localStorage.setItem(LS_ID, d.id); localStorage.setItem(LS_NAME, d.name);
        $('meName').textContent = d.name;
        $('meDot').style.background = '';
        if (!first) poll(0);
      })
      .catch(function () { $('meDot').style.background = 'var(--bad)'; setTimeout(function () { join(first); }, 2500); });
  }

  $('rename').addEventListener('click', function () {
    var n = prompt('Your name on this network', me.name || '');
    if (n === null) return;
    n = n.trim().slice(0, 40);
    if (!n) return;
    localStorage.setItem(LS_NAME, n);
    fetch('/api/join', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ name: n, id: me.id }) })
      .then(function (r) { return r.json(); })
      .then(function (d) { if (d && d.id) { me = { id: d.id, name: d.name }; localStorage.setItem(LS_NAME, d.name); $('meName').textContent = d.name; } });
  });

  // ---- Target picker ----------------------------------------------------
  function renderTargets() {
    var sig = JSON.stringify(devices) + '|' + selected;
    if (sig === lastSig.targets) return;
    lastSig.targets = sig;
    var box = $('targets'); box.innerHTML = '';
    if (!devices.length) { box.innerHTML = '<span class="empty">No other devices yet.</span>'; return; }
    devices.forEach(function (d) {
      var b = document.createElement('button');
      b.type = 'button'; b.className = 'chip' + (d.id === selected ? ' sel' : ''); b.dataset.id = d.id;
      var ic = document.createElement('span'); ic.textContent = kindIcon(d.kind);
      var nm = document.createElement('span'); nm.className = 'nm'; nm.textContent = d.name;
      b.appendChild(ic); b.appendChild(nm);
      if (d.id === 'self') { var s = document.createElement('span'); s.className = 'sub2'; s.textContent = 'this laptop'; b.appendChild(s); }
      b.addEventListener('click', function () { select(d.id); });
      box.appendChild(b);
    });
    updateDrop();
  }
  function select(id) {
    if (!devices.some(function (d) { return d.id === id; })) return;
    selected = id; localStorage.setItem(LS_TO, id);
    lastSig.targets = '';
    renderTargets();
  }
  function targetName(id) {
    var d = devices.filter(function (x) { return x.id === id; })[0];
    return d ? d.name : id;
  }
  function updateDrop() {
    var ok = !!selected;
    $('drop').classList.toggle('off', !ok);
    $('dropBig').textContent = ok ? 'Choose files to send to ' + targetName(selected) : 'Choose who to send to first';
    $('dropSmall').textContent = ok ? 'tap to pick photos, videos, documents…' : 'pick a device above';
  }

  // ---- Incoming requests (accept / decline) -------------------------------
  // Accepting only says yes: the sender then uploads the file (the bytes never
  // travel before this), and the browser download starts once they have arrived.
  function renderIncoming() {
    var sig = JSON.stringify(incoming.map(function (o) { return [o.id, o.from, o.file, o.size, o.preview ? 1 : 0]; }));
    if (sig === lastSig.incoming) return;
    lastSig.incoming = sig;
    $('incomingWrap').classList.toggle('hide', incoming.length === 0);
    var box = $('incoming'); box.innerHTML = '';
    incoming.forEach(function (o) {
      var el = document.createElement('div'); el.className = 'item req';
      if (o.preview) {
        var thumb = document.createElement('img');
        thumb.className = 'thumb'; thumb.alt = 'Preview of ' + o.file; thumb.loading = 'lazy';
        thumb.onerror = function () { thumb.classList.add('hide'); };
        thumb.src = '/api/offers/' + o.id + '/preview';
        el.appendChild(thumb);
      }
      var row = document.createElement('div'); row.className = 'row';
      var name = document.createElement('div'); name.className = 'name'; name.textContent = o.file;
      var meta = document.createElement('div'); meta.className = 'meta'; meta.textContent = fmt(o.size);
      row.appendChild(name); row.appendChild(meta);
      var from = document.createElement('div'); from.className = 'offered'; from.textContent = o.from + ' wants to send you this';
      var actions = document.createElement('div'); actions.className = 'actions';
      var acc = document.createElement('button'); acc.className = 'accept'; acc.textContent = 'Accept';
      var dec = document.createElement('button'); dec.className = 'decline'; dec.textContent = 'Decline';
      actions.appendChild(dec); actions.appendChild(acc);
      el.appendChild(row); el.appendChild(from); el.appendChild(actions);
      box.appendChild(el);

      dec.addEventListener('click', function () {
        if (busy[o.id]) return; busy[o.id] = true; acc.disabled = dec.disabled = true;
        from.textContent = 'Declining\u2026';
        post('/api/offers/' + o.id + '/decline').then(function () { poll(0); });
      });
      acc.addEventListener('click', function () {
        if (busy[o.id]) return; busy[o.id] = true; acc.disabled = dec.disabled = true;
        from.textContent = 'Accepting\u2026';
        post('/api/offers/' + o.id + '/accept').then(function (r) {
          if (!r.ok) { from.textContent = 'Could not accept: ' + (r.error || 'error'); busy[o.id] = false; acc.disabled = dec.disabled = false; return; }
          from.textContent = 'Accepted \u2014 waiting for ' + o.from + ' to send the file\u2026';
          poll(0);
          waitForUpload(o, 0);
        });
      });
    });
  }
  // Ask the hub whether the accepted file has arrived yet, then hand it to the download manager.
  function waitForUpload(o, tries) {
    fetch('/api/offers/' + o.id, { cache: 'no-store' }).then(function (r) { return r.json(); }).then(function (st) {
      if (st && st.state === 'accepted' && st.uploaded) {
        var a = $('dl'); a.href = '/api/offers/' + o.id + '/content'; a.download = o.file;
        a.click();
        return;
      }
      if (st && st.state !== 'accepted') return; // declined / expired / failed on the hub
      if (tries > 450) return;                    // ~90 s, the hub gives up on its own
      setTimeout(function () { waitForUpload(o, tries + 1); }, 200);
    }).catch(function () {
      if (tries > 450) return;
      setTimeout(function () { waitForUpload(o, tries + 1); }, 600);
    });
  }

  // ---- Sent requests ------------------------------------------------------
  function sentStateText(o) {
    if (o.state === 'pending') return 'waiting for ' + o.to_name + ' to accept';
    if (o.state === 'accepted' && !o.uploaded) return 'accepted by ' + o.to_name + ' \u2014 sending\u2026';
    if (o.state === 'accepted') return 'accepted by ' + o.to_name + (o.delivered ? ' \u2014 delivered' : ' \u2014 sent');
    if (o.state === 'declined') return o.to_name + ' declined \u2014 nothing was sent';
    if (o.state === 'expired') return 'no answer from ' + o.to_name + ' \u2014 nothing was sent';
    if (o.state === 'failed') return 'could not deliver to ' + o.to_name;
    return o.state;
  }
  function sentClass(o) {
    if (o.state === 'accepted') return o.uploaded ? 'done' : 'wait';
    if (o.state === 'declined' || o.state === 'expired' || o.state === 'failed') return 'fail';
    return 'wait';
  }
  // Jobs still being prepared / waiting for an answer exist only in this page (the
  // server's "sent" list is rebuilt on every poll), so keep their cards aside and
  // hide their server entry until the job is finished.
  var localItems = [], localJobs = {};
  var previews = {};           // offer id -> tiny preview JPEG of what we sent (this page only)
  function renderSent() {
    var sig = JSON.stringify(sent.map(function (o) { return [o.id, o.file, o.to_name, o.state, o.uploaded, o.delivered]; }));
    if (sig === lastSig.sent) return;
    lastSig.sent = sig;
    var shown = sent.filter(function (o) { return !localJobs[o.id]; });
    $('sentWrap').classList.toggle('hide', shown.length === 0 && localItems.length === 0);
    var box = $('sent'); box.innerHTML = '';
    localItems.forEach(function (el) { box.appendChild(el); });
    shown.forEach(function (o) {
      var el = document.createElement('div'); el.className = 'item ' + sentClass(o);
      var row = document.createElement('div'); row.className = 'row';
      var name = document.createElement('div'); name.className = 'name'; name.textContent = o.file;
      var meta = document.createElement('div'); meta.className = 'meta'; meta.textContent = fmt(o.size);
      row.appendChild(name); row.appendChild(meta);
      var st = document.createElement('div'); st.className = 'state';
      var l = document.createElement('span'); l.textContent = sentStateText(o);
      var r = document.createElement('span'); r.textContent = '\u2192 ' + o.to_name;
      st.appendChild(l); st.appendChild(r);
      el.appendChild(row);
      if (previews[o.id]) {
        var th = document.createElement('img'); th.className = 'thumb'; th.alt = 'Preview of ' + o.file; th.src = previews[o.id];
        el.appendChild(th);
      }
      el.appendChild(st);
      box.appendChild(el);
    });
  }

  // ---- Polling ------------------------------------------------------------
  var pollTimer = null;
  function poll(delay) {
    clearTimeout(pollTimer);
    pollTimer = setTimeout(function () {
      // Nothing to ask for until /api/join has given us an identity.
      if (!me.id) { poll(400); return; }
      fetch('/api/state?id=' + encodeURIComponent(me.id), { cache: 'no-store' })
        .then(function (r) {
          if (r.status === 410) { lastSig = { targets: '', incoming: '', sent: '' }; join(false); return null; }
          return r.json();
        })
        .then(function (d) {
          if (!d) return;
          $('meDot').style.background = '';
          devices = (d.devices || []).filter(function (x) { return x.id !== me.id; });
          incoming = d.incoming || [];
          sent = d.sent || [];
          var want = new URLSearchParams(location.search).get('to') || localStorage.getItem(LS_TO);
          var ids = devices.map(function (x) { return x.id; });
          if (selected && ids.indexOf(selected) === -1) selected = null;
          if (!selected) {
            if (want && ids.indexOf(want) !== -1) selected = want;
            else if (want && !localStorage.getItem(LS_TO) && want !== 'self') selected = null; // wait for the device to show up
            else if (ids.indexOf('self') !== -1) selected = 'self';
            else if (ids.length) selected = ids[0];
          }
          renderTargets(); renderIncoming(); renderSent();
        })
        .catch(function () { $('meDot').style.background = 'var(--bad)'; })
        .finally(function () { poll(1200); });
    }, delay || 0);
  }

  function post(url) {
    return fetch(url, { method: 'POST' }).then(function (r) { return r.json().catch(function () { return {}; }).then(function (d) { d = d || {}; d.ok = r.ok; return d; }); })
      .catch(function () { return { ok: false, error: 'connection lost' }; });
  }

  // ---- Sending ------------------------------------------------------------
  // 1. make a tiny JPEG preview (pictures only, in the browser — the file stays local)
  // 2. create the offer: metadata + preview, no bytes
  // 3. wait for the recipient to accept
  // 4. only then upload the file itself
  var queue = [], sending = false;
  function addItem(file, toName) {
    var el = document.createElement('div'); el.className = 'item';
    var row = document.createElement('div'); row.className = 'row';
    var name = document.createElement('div'); name.className = 'name'; name.textContent = file.name;
    var meta = document.createElement('div'); meta.className = 'meta'; meta.textContent = fmt(file.size);
    row.appendChild(name); row.appendChild(meta);
    var thumb = document.createElement('img'); thumb.className = 'thumb hide'; thumb.alt = 'Preview of ' + file.name;
    var track = document.createElement('div'); track.className = 'track';
    var fill = document.createElement('div'); fill.className = 'fill'; track.appendChild(fill);
    var st = document.createElement('div'); st.className = 'state';
    var left = document.createElement('span'); left.textContent = 'waiting\u2026';
    var right = document.createElement('span'); right.textContent = '\u2192 ' + toName;
    st.appendChild(left); st.appendChild(right);
    el.appendChild(row); el.appendChild(thumb); el.appendChild(track); el.appendChild(st);
    $('sentWrap').classList.remove('hide');
    var box = $('sent'); box.insertBefore(el, box.firstChild);
    localItems.push(el);
    return { el: el, fill: fill, left: left, right: right, thumb: thumb, id: '' };
  }
  // A job is finished (sent, declined, failed…): its local card gives way to the server's
  // "sent" entry for the same offer (which keeps the preview via `previews`).
  function finishJob(ui) {
    var k = localItems.indexOf(ui.el);
    if (k >= 0) localItems.splice(k, 1);
    if (ui.id) delete localJobs[ui.id];
    lastSig.sent = '';
    poll(120);
  }
  // Small JPEG data URL for a picture, made on a canvas (max 360 px, quality 0.6).
  function imagePreview(file) {
    return new Promise(function (resolve) {
      if (!file || !/^image\//.test(file.type || '') || /svg|gif|icon/.test(file.type || '')) { resolve(null); return; }
      var url, img = new Image();
      function done(v) { try { URL.revokeObjectURL(url); } catch (e) {} resolve(v); }
      img.onload = function () {
        try {
          var w = img.naturalWidth, h = img.naturalHeight;
          if (!w || !h) { done(null); return; }
          var s = Math.min(1, 360 / Math.max(w, h));
          var c = document.createElement('canvas');
          c.width = Math.max(1, Math.round(w * s)); c.height = Math.max(1, Math.round(h * s));
          var ctx = c.getContext('2d');
          ctx.fillStyle = '#000'; ctx.fillRect(0, 0, c.width, c.height); // transparent PNGs -> dark instead of white
          ctx.drawImage(img, 0, 0, c.width, c.height);
          var du = c.toDataURL('image/jpeg', 0.6);
          if (!du || du.indexOf('data:image/jpeg') !== 0) { done(null); return; }
          done(du);
        } catch (e) { done(null); }
      };
      img.onerror = function () { done(null); };
      try { url = URL.createObjectURL(file); img.src = url; } catch (e) { resolve(null); }
    });
  }
  // Offer one file: preview + metadata now; the file itself only after the recipient
  // accepts. Resolves as soon as the offer exists (or failed) so the next queued file
  // can be offered right away — the recipient sees all requests at once.
  function sendOne(job) { return new Promise(function (resolve) {
    var file = job.file, ui = job.ui, to = job.to, toName = targetName(to);
    ui.left.textContent = 'preparing\u2026';
    imagePreview(file).then(function (du) {
      var meta = { to_id: to, file: file.name, size: file.size, from_id: me.id, from_name: me.name };
      if (du) {
        ui.thumb.src = du; ui.thumb.classList.remove('hide');
        meta.preview = du.slice(du.indexOf(',') + 1);
      }
      return fetch('/api/offers', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(meta) })
        .then(function (r) { return r.json().catch(function () { return {}; }).then(function (d) { return { ok: r.ok, d: d || {}, du: du }; }); });
    }).then(function (res) {
      var d = res.d, du = res.du;
      if (!res.ok || !d.ok || !d.id) {
        ui.el.classList.add('fail');
        ui.left.textContent = 'not sent: ' + (d.error || 'error'); ui.right.textContent = '\u2192 ' + toName;
        finishJob(ui); resolve(); return;
      }
      var name = d.to_name || toName;
      ui.id = d.id; localJobs[d.id] = true;
      if (du) previews[d.id] = du;
      ui.el.classList.add('wait'); ui.fill.style.width = '0%';
      ui.left.textContent = 'request sent \u2014 waiting for ' + name + ' to accept';
      ui.right.textContent = '\u2192 ' + name;
      lastSig.sent = '';
      renderSent();                            // its server entry stays hidden while the job runs here
      waitAccepted(d.id, name, ui, file, 0);   // keeps running in the background
      resolve();
    }).catch(function () {
      ui.el.classList.add('fail'); ui.left.textContent = 'connection lost'; finishJob(ui); resolve();
    });
  }); }
  // Poll the offer until the recipient answers. Accepted -> upload the bytes; declined -> stop.
  function waitAccepted(id, toName, ui, file, tries) {
    function done() { finishJob(ui); }
    fetch('/api/offers/' + id, { cache: 'no-store' }).then(function (r) { return r.json(); }).then(function (st) {
      if (!st) throw new Error('bad status');
      if (st.state === 'pending') {
        if (tries > 900) {
          ui.el.classList.remove('wait'); ui.el.classList.add('fail');
          ui.left.textContent = 'no answer from ' + toName + ' \u2014 nothing was sent'; done(); return;
        }
        setTimeout(function () { waitAccepted(id, toName, ui, file, tries + 1); }, 250);
        return;
      }
      if (st.state === 'accepted' && !st.uploaded) { uploadContent(id, toName, ui, file, done); return; }
      if (st.state === 'accepted') {
        ui.el.classList.remove('wait'); ui.el.classList.add('done'); ui.fill.style.width = '100%';
        ui.left.textContent = 'accepted by ' + toName + ' \u2014 delivered'; done(); return;
      }
      ui.el.classList.remove('wait'); ui.el.classList.add('fail');
      ui.left.textContent = st.state === 'declined' ? toName + ' declined \u2014 nothing was sent'
        : st.state === 'expired' ? 'no answer from ' + toName + ' \u2014 nothing was sent'
        : 'not delivered to ' + toName;
      done();
    }).catch(function () {
      if (tries > 900) { ui.el.classList.remove('wait'); ui.el.classList.add('fail'); ui.left.textContent = 'connection lost'; done(); return; }
      setTimeout(function () { waitAccepted(id, toName, ui, file, tries + 1); }, 500);
    });
  }
  // The recipient said yes: now (and only now) send the file itself.
  function uploadContent(id, toName, ui, file, done) {
    var xhr = new XMLHttpRequest(), t0 = performance.now();
    ui.left.textContent = toName + ' accepted \u2014 sending\u2026';
    xhr.open('POST', '/api/offers/' + id + '/content');
    xhr.setRequestHeader('X-Overship-From-Id', me.id);
    xhr.setRequestHeader('Content-Type', 'application/octet-stream');
    xhr.upload.onprogress = function (e) {
      if (!e.lengthComputable) return;
      var pct = Math.floor(e.loaded * 100 / e.total);
      ui.fill.style.width = pct + '%';
      ui.left.textContent = 'sending to ' + toName + ' \u2014 ' + pct + '%';
      var secs = Math.max((performance.now() - t0) / 1000, 0.001);
      ui.right.textContent = fmt(e.loaded) + ' \u00b7 ' + fmt(e.loaded / secs) + '/s';
    };
    xhr.onload = function () {
      var d = {}; try { d = JSON.parse(xhr.responseText); } catch (e) {}
      if (xhr.status >= 200 && xhr.status < 300 && d.ok) {
        ui.el.classList.remove('wait'); ui.el.classList.add('done'); ui.fill.style.width = '100%';
        ui.left.textContent = 'accepted by ' + toName + ' \u2014 delivered';
        ui.right.textContent = '\u2192 ' + toName;
        done(); return;
      }
      // Refused by the hub: the offer may have expired while we were sending.
      fetch('/api/offers/' + id, { cache: 'no-store' }).then(function (r) { return r.json(); }).then(function (st) {
        ui.el.classList.remove('wait');
        if (st && st.state === 'accepted' && st.uploaded) {
          ui.el.classList.add('done'); ui.left.textContent = 'accepted by ' + toName + ' \u2014 delivered';
        } else {
          ui.el.classList.add('fail');
          ui.left.textContent = 'not sent: ' + (d.error || ('error ' + xhr.status)) + ' \u2014 nothing was transferred';
        }
        done();
      }).catch(function () {
        ui.el.classList.remove('wait'); ui.el.classList.add('fail');
        ui.left.textContent = 'not sent: ' + (d.error || ('error ' + xhr.status)); done();
      });
    };
    xhr.onerror = function () {
      ui.el.classList.remove('wait'); ui.el.classList.add('fail');
      ui.left.textContent = 'connection lost while sending'; done();
    };
    xhr.send(file);
  }
  function pump() {
    if (sending) return; sending = true;
    (function next() {
      var job = queue.shift();
      if (!job) { sending = false; poll(0); return; }
      sendOne(job).then(next);
    })();
  }
  function enqueue(files) {
    if (!selected) return;
    var to = selected, toName = targetName(to);
    for (var i = 0; i < files.length; i++) {
      var f = files[i]; if (!f || !f.size) continue;
      queue.push({ file: f, to: to, ui: addItem(f, toName) });
    }
    pump();
  }

  $('files').addEventListener('change', function () { enqueue($('files').files); $('files').value = ''; });
  ['dragenter', 'dragover'].forEach(function (ev) { $('drop').addEventListener(ev, function (e) { e.preventDefault(); $('drop').classList.add('hover'); }); });
  ['dragleave', 'drop'].forEach(function (ev) { $('drop').addEventListener(ev, function (e) { e.preventDefault(); $('drop').classList.remove('hover'); }); });
  $('drop').addEventListener('drop', function (e) { if (e.dataTransfer && e.dataTransfer.files) enqueue(e.dataTransfer.files); });

  // ---- Boot ---------------------------------------------------------------
  $('meName').textContent = localStorage.getItem(LS_NAME) || '…';
  join(true);
  poll(0);
})();
</script>
</body>
</html>
"##;
