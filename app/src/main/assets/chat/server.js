// Group chat - zero dependency, Node.js only.
// Run: node server.js   ->   http://localhost:3000
const http = require('http');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');

const PORT = process.env.PORT || 3000;
const FILE = path.join(__dirname, 'messages.json');
const UPLOAD_DIR = path.join(__dirname, 'uploads');
const MAX_KEEP = 200;
// ---- Google Drive storage (optional) -------------------------------------
// If drive.json sits next to this file, non-image uploads go to Google Drive
// and users watch / download them from Drive. Without it everything stays local.
// drive.json: { "client_id": "...", "client_secret": "...", "refresh_token": "...", "folder_name": "RasVideos" }
const https = require('https');
let DRIVE_CFG = null;
try {
  const c = JSON.parse(fs.readFileSync(path.join(__dirname, 'drive.json'), 'utf8'));
  if (c.client_id && c.client_secret) DRIVE_CFG = c;
} catch (e) {}
const DRIVE = !!(DRIVE_CFG && DRIVE_CFG.refresh_token);
const MAX_FILE = (DRIVE ? 300 : 25) * 1024 * 1024; // per file

function gReq(opts, body) {
  return new Promise((resolve, reject) => {
    const r = https.request(opts, (res) => {
      let d = '';
      res.on('data', (c) => { d += c; });
      res.on('end', () => resolve({ status: res.statusCode, headers: res.headers, body: d }));
    });
    r.on('error', reject);
    if (body && typeof body.pipe === 'function') body.pipe(r); else r.end(body);
  });
}
function gJson(r) { try { return JSON.parse(r.body); } catch (e) { return {}; } }

let gTok = null, gTokExp = 0, gFolder = null;
async function driveToken() {
  if (gTok && Date.now() < gTokExp - 60000) return gTok;
  const form = 'client_id=' + encodeURIComponent(DRIVE_CFG.client_id) +
    '&client_secret=' + encodeURIComponent(DRIVE_CFG.client_secret) +
    '&refresh_token=' + encodeURIComponent(DRIVE_CFG.refresh_token) +
    '&grant_type=refresh_token';
  const r = await gReq({ method: 'POST', hostname: 'oauth2.googleapis.com', path: '/token',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded', 'Content-Length': Buffer.byteLength(form) } }, form);
  const j = gJson(r);
  if (!j.access_token) throw new Error('drive token: ' + r.status + ' ' + r.body.slice(0, 200));
  gTok = j.access_token; gTokExp = Date.now() + (j.expires_in || 3000) * 1000;
  return gTok;
}
async function driveFolder(tok) {
  if (gFolder) return gFolder;
  const name = String(DRIVE_CFG.folder_name || 'RasVideos').replace(/'/g, '');
  const q = "name='" + name + "' and mimeType='application/vnd.google-apps.folder' and trashed=false";
  let r = await gReq({ method: 'GET', hostname: 'www.googleapis.com',
    path: '/drive/v3/files?fields=files(id)&q=' + encodeURIComponent(q), headers: { Authorization: 'Bearer ' + tok } });
  const f = (gJson(r).files || [])[0];
  if (f) return (gFolder = f.id);
  const body = JSON.stringify({ name, mimeType: 'application/vnd.google-apps.folder' });
  r = await gReq({ method: 'POST', hostname: 'www.googleapis.com', path: '/drive/v3/files?fields=id',
    headers: { Authorization: 'Bearer ' + tok, 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(body) } }, body);
  const id = gJson(r).id;
  if (!id) throw new Error('drive folder: ' + r.status + ' ' + r.body.slice(0, 200));
  return (gFolder = id);
}
// resumable upload, streamed from disk. Resolves with the Drive file id.
async function uploadToDrive(filePath, name, size) {
  const tok = await driveToken();
  const folder = await driveFolder(tok);
  const meta = JSON.stringify({ name, parents: [folder] });
  const init = await gReq({ method: 'POST', hostname: 'www.googleapis.com',
    path: '/upload/drive/v3/files?uploadType=resumable&fields=id',
    headers: { Authorization: 'Bearer ' + tok, 'Content-Type': 'application/json; charset=UTF-8',
      'Content-Length': Buffer.byteLength(meta), 'X-Upload-Content-Length': size } }, meta);
  const loc = init.headers.location;
  if (!loc) throw new Error('drive init: ' + init.status + ' ' + init.body.slice(0, 200));
  const u = new URL(loc);
  const up = await gReq({ method: 'PUT', hostname: u.hostname, path: u.pathname + u.search,
    headers: { 'Content-Length': size, 'Content-Type': 'application/octet-stream' } }, fs.createReadStream(filePath));
  const id = gJson(up).id;
  if (!id) throw new Error('drive upload: ' + up.status + ' ' + up.body.slice(0, 200));
  const perm = JSON.stringify({ role: 'reader', type: 'anyone' });
  await gReq({ method: 'POST', hostname: 'www.googleapis.com', path: '/drive/v3/files/' + id + '/permissions',
    headers: { Authorization: 'Bearer ' + tok, 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(perm) } }, perm);
  return id;
}
if (DRIVE) console.log('Google Drive storage ON');

// One-time Google login, done on the phone itself: open http://localhost:PORT/drive-setup
// in the phone's browser. Google redirects back to http://localhost:5050 which only the
// phone can reach, so nobody else can finish (or hijack) the login.
let setupSrv = null, setupState = '';
function startDriveSetup() {
  if (setupSrv) { try { setupSrv.close(); } catch (e) {} }
  setupState = crypto.randomBytes(12).toString('hex');
  const redirect = 'http://localhost:5050';
  setupSrv = http.createServer((rq, rs) => {
    const u = new URL(rq.url, 'http://localhost:5050');
    const done = (msg) => { rs.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' }); rs.end('<meta name="viewport" content="width=device-width"><body style="font-family:sans-serif;padding:24px"><h3>' + msg + '</h3>'); };
    if (u.searchParams.get('state') !== setupState || !u.searchParams.get('code')) return done('❌ লগইন সম্পূর্ণ হয়নি। আবার চেষ্টা করুন।');
    const form = 'code=' + encodeURIComponent(u.searchParams.get('code')) +
      '&client_id=' + encodeURIComponent(DRIVE_CFG.client_id) +
      '&client_secret=' + encodeURIComponent(DRIVE_CFG.client_secret) +
      '&redirect_uri=' + encodeURIComponent(redirect) + '&grant_type=authorization_code';
    gReq({ method: 'POST', hostname: 'oauth2.googleapis.com', path: '/token',
      headers: { 'Content-Type': 'application/x-www-form-urlencoded', 'Content-Length': Buffer.byteLength(form) } }, form)
      .then((r) => {
        const j = gJson(r);
        if (!j.refresh_token) return done('❌ Google: ' + String(j.error_description || j.error || r.status));
        DRIVE_CFG.refresh_token = j.refresh_token;
        fs.writeFileSync(path.join(__dirname, 'drive.json'), JSON.stringify(DRIVE_CFG));
        done('✅ Google Drive যুক্ত হয়েছে। অ্যাপে সার্ভার একবার বন্ধ করে আবার চালু করুন।');
        setTimeout(() => { try { setupSrv.close(); } catch (e) {} setupSrv = null; }, 1500);
      }).catch((e) => done('❌ ' + e.message));
  });
  setupSrv.on('error', () => {});
  setupSrv.listen(5050, '127.0.0.1');
  setTimeout(() => { try { setupSrv && setupSrv.close(); } catch (e) {} setupSrv = null; }, 5 * 60 * 1000);
  return 'https://accounts.google.com/o/oauth2/v2/auth?client_id=' + encodeURIComponent(DRIVE_CFG.client_id) +
    '&redirect_uri=' + encodeURIComponent(redirect) + '&response_type=code&access_type=offline&prompt=consent' +
    '&scope=' + encodeURIComponent('https://www.googleapis.com/auth/drive.file') + '&state=' + setupState;
}
// ---------------------------------------------------------------------------
try { fs.mkdirSync(UPLOAD_DIR, { recursive: true }); } catch (e) {}
// leftover partial uploads from a crash
try { fs.readdirSync(UPLOAD_DIR).forEach((f) => { if (f.endsWith('.part')) fs.unlink(path.join(UPLOAD_DIR, f), () => {}); }); } catch (e) {}

const IMG_TYPES = { jpg: 'image/jpeg', png: 'image/png', gif: 'image/gif', webp: 'image/webp' };

// Decide image type from the real file bytes, never from the file name.
function sniffImage(buf) {
  if (buf.length >= 3 && buf[0] === 0xff && buf[1] === 0xd8 && buf[2] === 0xff) return 'jpg';
  if (buf.length >= 8 && buf.slice(0, 8).equals(Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]))) return 'png';
  if (buf.length >= 6 && (buf.slice(0, 6).toString('latin1') === 'GIF87a' || buf.slice(0, 6).toString('latin1') === 'GIF89a')) return 'gif';
  if (buf.length >= 12 && buf.slice(0, 4).toString('latin1') === 'RIFF' && buf.slice(8, 12).toString('latin1') === 'WEBP') return 'webp';
  return null;
}

function removeFile(stored) {
  if (stored && /^[a-f0-9]{16}\.[a-z0-9]{1,8}$/.test(stored)) fs.unlink(path.join(UPLOAD_DIR, stored), () => {});
}

let messages = [];
try { messages = JSON.parse(fs.readFileSync(FILE, 'utf8')); } catch (e) {}

let nextId = messages.length ? messages[messages.length - 1].id + 1 : 1;
const seen = new Map(); // client id -> last poll time
let saveTimer = null;

function save() {
  clearTimeout(saveTimer);
  saveTimer = setTimeout(() => {
    fs.writeFile(FILE, JSON.stringify(messages), () => {});
  }, 500);
}

// real visitor IP when running behind a tunnel (cloudflare / ssh tunnels)
function clientIp(req) {
  const xf = String(req.headers['x-forwarded-for'] || '').split(',')[0].trim();
  return req.headers['cf-connecting-ip'] || xf || req.socket.remoteAddress;
}
const lastSent = new Map(); // ip -> timestamp, simple spam guard
const lastUpload = new Map();

// ---- media index: one record per chat line / file, kept even after old messages are trimmed ----
const INDEX_FILE = path.join(__dirname, 'media.json');
const MAX_INDEX = 5000;
const EXT_KIND = {
  audio: ['mp3', 'm4a', 'aac', 'wav', 'ogg', 'oga', 'opus', 'flac', 'amr'],
  video: ['mp4', 'webm', 'mov', 'm4v', 'mkv', '3gp', 'avi']
};
const EXT_MIME = {
  mp3: 'audio/mpeg', m4a: 'audio/mp4', aac: 'audio/aac', wav: 'audio/wav', ogg: 'audio/ogg', oga: 'audio/ogg',
  opus: 'audio/opus', flac: 'audio/flac', amr: 'audio/amr', mp4: 'video/mp4', webm: 'video/webm', mov: 'video/quicktime',
  m4v: 'video/x-m4v', mkv: 'video/x-matroska', '3gp': 'video/3gpp', avi: 'video/x-msvideo',
  jpg: 'image/jpeg', png: 'image/png', gif: 'image/gif', webp: 'image/webp', pdf: 'application/pdf', zip: 'application/zip'
};
function extOf(name) { return String(name || '').split('.').pop().toLowerCase().replace(/[^a-z0-9]/g, ''); }
function kindOf(file) {
  if (file.image) return 'image';
  const e = extOf(file.name);
  if (EXT_KIND.audio.indexOf(e) >= 0) return 'audio';
  if (EXT_KIND.video.indexOf(e) >= 0) return 'video';
  return 'file';
}
let mediaIndex = [];
try { mediaIndex = JSON.parse(fs.readFileSync(INDEX_FILE, 'utf8')); } catch (e) {}
let indexTimer = null;
function saveIndex() {
  clearTimeout(indexTimer);
  indexTimer = setTimeout(() => { fs.writeFile(INDEX_FILE, JSON.stringify(mediaIndex), () => {}); }, 500);
}
function indexMessage(m) {
  const rec = { id: m.id, type: m.type, sender: m.name, text: m.text || '', time: m.time };
  if (m.file) {
    rec.name = m.file.name; rec.size = m.file.size;
    rec.mime = EXT_MIME[extOf(m.file.name)] || 'application/octet-stream';
    if (m.file.driveId) rec.driveId = m.file.driveId; else rec.stored = m.file.stored;
  }
  mediaIndex.push(rec);
  if (mediaIndex.length > MAX_INDEX) mediaIndex = mediaIndex.slice(-MAX_INDEX);
  saveIndex();
}

function pushMessage(message) {
  if (message.file && !message.file.type) message.file.type = kindOf(message.file);
  if (!message.type) message.type = message.file ? message.file.type : 'chat';
  indexMessage(message);
  messages.push(message);
  if (messages.length > MAX_KEEP) {
    const dropped = messages.slice(0, messages.length - MAX_KEEP);
    messages = messages.slice(-MAX_KEEP);
    dropped.forEach((m) => { if (m.file) removeFile(m.file.stored); }); // delete files of old messages
  }
  save();
}

const PAGE = `<!doctype html>
<html lang="bn">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">
<title>Group Chat</title>
<style>
  :root {
    --bg: #12292b; --panel: #183437; --line: #2a4a4d;
    --text: #eef3f1; --muted: #8fb0ae; --mine: #e8dcc0; --mine-text: #1c2a2a;
    --other: #21474a; --accent: #f2b84b;
  }
  * { box-sizing: border-box; }
  html, body { height: 100%; margin: 0; }
  body {
    background: var(--bg); color: var(--text);
    font: 16px/1.45 system-ui, "Noto Sans Bengali", "Kalpurush", sans-serif;
    display: flex; flex-direction: column;
    padding-top: env(safe-area-inset-top); padding-bottom: env(safe-area-inset-bottom);
  }
  header {
    display: flex; justify-content: space-between; align-items: baseline;
    padding: 12px 16px; background: var(--panel); border-bottom: 1px solid var(--line);
  }
  header h1 { font-size: 17px; margin: 0; font-weight: 650; }
  #online { color: var(--muted); font-size: 13px; }
  #online::before { content: ""; display: inline-block; width: 8px; height: 8px; border-radius: 50%; background: #5fd68a; margin-right: 6px; }
  #list { flex: 1; overflow-y: auto; padding: 14px 12px; display: flex; flex-direction: column; gap: 8px; }
  .empty { margin: auto; color: var(--muted); text-align: center; }
  .msg { max-width: 82%; padding: 8px 12px; border-radius: 14px; background: var(--other); align-self: flex-start; word-wrap: break-word; overflow-wrap: anywhere; }
  .msg.mine { align-self: flex-end; background: var(--mine); color: var(--mine-text); }
  .who { font-size: 13px; font-weight: 650; }
  .txt { white-space: pre-wrap; }
  .time { font-size: 11px; opacity: .6; text-align: right; margin-top: 2px; }
  form { display: flex; gap: 8px; padding: 10px 12px; background: var(--panel); border-top: 1px solid var(--line); }
  textarea {
    flex: 1; resize: none; max-height: 120px; padding: 10px 12px; border-radius: 12px;
    border: 1px solid var(--line); background: var(--bg); color: var(--text); font: inherit;
  }
  textarea:focus, button:focus-visible { outline: 2px solid var(--accent); outline-offset: 1px; }
  button { border: 0; border-radius: 12px; padding: 0 18px; background: var(--accent); color: #1d1a10; font: inherit; font-weight: 650; }
  button:disabled { opacity: .5; }
  #nameBox { position: fixed; inset: 0; background: var(--bg); display: flex; flex-direction: column; justify-content: center; gap: 12px; padding: 28px; }
  #nameBox h2 { margin: 0; font-size: 22px; }
  #nameBox input { padding: 12px; border-radius: 12px; border: 1px solid var(--line); background: var(--panel); color: var(--text); font: inherit; }
  #nameBox button { padding: 12px; }
  .msg img.pic { display: block; max-width: 100%; max-height: 320px; border-radius: 10px; margin: 2px 0 4px; background: rgba(0,0,0,.15); }
  .fcard { display: flex; align-items: center; gap: 10px; padding: 8px 10px; margin: 2px 0 4px; border-radius: 10px; background: rgba(0,0,0,.14); color: inherit; text-decoration: none; }
  .fcard .ic { font-size: 24px; }
  .fcard .fn { font-size: 14px; font-weight: 600; word-break: break-all; }
  .fcard .fs { font-size: 12px; opacity: .65; }
  #attach { background: transparent; color: var(--text); border: 1px solid var(--line); padding: 0 12px; font-size: 20px; }
  #pend { display: none; align-items: center; gap: 10px; padding: 8px 12px; background: var(--panel); border-top: 1px solid var(--line); font-size: 14px; }
  #pend img { width: 44px; height: 44px; object-fit: cover; border-radius: 8px; }
  #pend .pn { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  #pend .px { background: transparent; color: var(--muted); font-size: 20px; padding: 0 8px; }
  #drop { display: none; position: fixed; inset: 0; z-index: 5; background: rgba(18,41,43,.92); color: var(--accent); align-items: center; justify-content: center; font-size: 22px; font-weight: 650; border: 3px dashed var(--accent); }
  @media (prefers-reduced-motion: no-preference) { .msg { animation: pop .15s ease-out; } }
  @keyframes pop { from { transform: translateY(6px); opacity: 0; } }
</style>
</head>
<body>
<header><h1>Group Chat</h1><span id="online">...</span></header>
<div id="list"><div class="empty">এখনো কোনো মেসেজ নেই। প্রথম মেসেজটা আপনি লিখুন।</div></div>
<div id="pend"></div>
<form id="f">
  <button type="button" id="attach" aria-label="ফাইল বা ছবি যুক্ত করুন">📎</button>
  <input type="file" id="file" hidden>
  <textarea id="t" rows="1" placeholder="মেসেজ লিখুন" maxlength="1000"></textarea>
  <button id="b" type="submit">পাঠান</button>
</form>
<div id="drop">ছবি/ফাইল এখানে ছেড়ে দিন</div>
<div id="nameBox">
  <h2>আপনার নাম কী?</h2>
  <input id="n" maxlength="20" placeholder="নাম লিখুন" autocomplete="off">
  <button id="go">চ্যাটে ঢুকুন</button>
</div>
<script>
var list = document.getElementById('list');
var t = document.getElementById('t');
var f = document.getElementById('f');
var nameBox = document.getElementById('nameBox');
var nameInput = document.getElementById('n');
var me = '';
try { me = localStorage.getItem('chatName') || ''; } catch (e) {}
if (me) nameBox.style.display = 'none';

function setName() {
  var v = nameInput.value.trim();
  if (!v) return;
  me = v;
  try { localStorage.setItem('chatName', me); } catch (e) {}
  nameBox.style.display = 'none';
  t.focus();
}
document.getElementById('go').onclick = setName;
nameInput.onkeydown = function (e) { if (e.key === 'Enter') setName(); };

function colorFor(name) {
  var h = 0;
  for (var i = 0; i < name.length; i++) h = (h * 31 + name.charCodeAt(i)) % 360;
  return 'hsl(' + h + ', 70%, 70%)';
}

function fmtSize(n) {
  if (n < 1024) return n + ' B';
  if (n < 1048576) return (n / 1024).toFixed(1) + ' KB';
  return (n / 1048576).toFixed(1) + ' MB';
}

function render(m) {
  var empty = list.querySelector('.empty');
  if (empty) empty.remove();
  var near = list.scrollHeight - list.scrollTop - list.clientHeight < 120;
  var d = document.createElement('div');
  var mine = m.name === me;
  d.className = 'msg' + (mine ? ' mine' : '');
  if (!mine) {
    var w = document.createElement('div');
    w.className = 'who';
    w.style.color = colorFor(m.name);
    w.textContent = m.name;
    d.appendChild(w);
  }
  if (m.file) {
    var url = '/files/' + m.file.stored;
    if (m.file.image) {
      var a = document.createElement('a');
      a.href = url; a.target = '_blank'; a.rel = 'noopener';
      var im = document.createElement('img');
      im.className = 'pic'; im.loading = 'lazy'; im.alt = m.file.name; im.src = url;
      im.onload = function () { if (near || mine) list.scrollTop = list.scrollHeight; };
      a.appendChild(im); d.appendChild(a);
    } else {
      var c = document.createElement('a');
      c.className = 'fcard'; c.href = url; c.download = m.file.name;
      if (m.file.driveId) {
        var dv = 'https://drive.google.com/file/d/' + m.file.driveId;
        var vext = String(m.file.name).split('.').pop().toLowerCase();
        var kind = m.type || '';
        if (!kind || kind === 'file') {
          if (['mp4', 'webm', 'mov', 'm4v', 'mkv', '3gp', 'avi'].indexOf(vext) >= 0) kind = 'video';
          else if (['mp3', 'm4a', 'aac', 'wav', 'ogg', 'oga', 'opus', 'flac', 'amr'].indexOf(vext) >= 0) kind = 'audio';
        }
        if (kind === 'video' || kind === 'audio') {
          var fr = document.createElement('iframe');
          fr.src = dv + '/preview'; fr.allow = 'autoplay; fullscreen'; fr.setAttribute('allowfullscreen', '');
          fr.style.cssText = 'width:100%;max-width:320px;height:' + (kind === 'audio' ? '90' : '200') + 'px;border:0;border-radius:10px;display:block;margin-bottom:6px';
          d.appendChild(fr);
        }
        c.href = dv + '/view'; c.target = '_blank'; c.rel = 'noopener'; c.removeAttribute('download');
      }
      var ic = document.createElement('span'); ic.className = 'ic'; ic.textContent = '📄';
      var bx = document.createElement('span');
      var fn = document.createElement('div'); fn.className = 'fn'; fn.textContent = m.file.name;
      var fs2 = document.createElement('div'); fs2.className = 'fs'; fs2.textContent = fmtSize(m.file.size);
      bx.appendChild(fn); bx.appendChild(fs2);
      c.appendChild(ic); c.appendChild(bx); d.appendChild(c);
    }
  }
  if (m.text) {
    var x = document.createElement('div');
    x.className = 'txt';
    x.textContent = m.text;
    d.appendChild(x);
  }
  var tm = document.createElement('div');
  tm.className = 'time';
  tm.textContent = new Date(m.time).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
  d.appendChild(tm);
  list.appendChild(d);
  if (near || mine) list.scrollTop = list.scrollHeight;
}

var lastId = 0;
var cid = Math.random().toString(36).slice(2);
function poll() {
  fetch('/poll?after=' + lastId + '&cid=' + cid)
    .then(function (r) { return r.json(); })
    .then(function (d) {
      d.messages.forEach(function (m) { render(m); lastId = m.id; });
      document.getElementById('online').textContent = d.online + ' জন অনলাইন';
    })
    .catch(function () {});
}
poll();
setInterval(poll, 1200);

var MAX_FILE = ${MAX_FILE};
var pending = null, pendingUrl = null, busy = false;
var pend = document.getElementById('pend');
var fileInput = document.getElementById('file');
var sendBtn = document.getElementById('b');

function clearPending() {
  pending = null;
  if (pendingUrl) { URL.revokeObjectURL(pendingUrl); pendingUrl = null; }
  pend.style.display = 'none'; pend.innerHTML = '';
  fileInput.value = '';
}

function setPending(file) {
  if (!file) return;
  if (file.size > MAX_FILE) { alert('ফাইল খুব বড়। সর্বোচ্চ ' + Math.round(MAX_FILE / 1048576) + ' MB।'); return; }
  if (file.size === 0) { alert('ফাইলটি খালি।'); return; }
  clearPending();
  pending = file;
  if (file.type && file.type.indexOf('image/') === 0) {
    pendingUrl = URL.createObjectURL(file);
    var im = document.createElement('img'); im.src = pendingUrl; pend.appendChild(im);
  } else {
    var ic = document.createElement('span'); ic.textContent = '📄'; pend.appendChild(ic);
  }
  var pn = document.createElement('span'); pn.className = 'pn';
  pn.textContent = (file.name || 'file') + ' (' + fmtSize(file.size) + ')';
  var px = document.createElement('button'); px.type = 'button'; px.className = 'px'; px.textContent = '✕';
  px.onclick = clearPending;
  pend.appendChild(pn); pend.appendChild(px);
  pend.style.display = 'flex';
  t.focus();
}

document.getElementById('attach').onclick = function () { fileInput.click(); };
fileInput.onchange = function () { setPending(fileInput.files[0]); };

// paste an image from the clipboard
t.onpaste = function (e) {
  var items = (e.clipboardData && e.clipboardData.files) || [];
  if (items.length) { e.preventDefault(); setPending(items[0]); }
};

// drag & drop a file onto the page
var drop = document.getElementById('drop'), dragDepth = 0;
function hasFiles(e) { return e.dataTransfer && Array.prototype.indexOf.call(e.dataTransfer.types || [], 'Files') >= 0; }
window.addEventListener('dragenter', function (e) { if (hasFiles(e)) { e.preventDefault(); dragDepth++; drop.style.display = 'flex'; } });
window.addEventListener('dragleave', function (e) { if (hasFiles(e)) { dragDepth--; if (dragDepth <= 0) { dragDepth = 0; drop.style.display = 'none'; } } });
window.addEventListener('dragover', function (e) { if (hasFiles(e)) e.preventDefault(); });
window.addEventListener('drop', function (e) {
  if (!hasFiles(e)) return;
  e.preventDefault(); dragDepth = 0; drop.style.display = 'none';
  setPending(e.dataTransfer.files[0]);
});

function uploadFile(file, caption) {
  busy = true; sendBtn.disabled = true; sendBtn.textContent = '0%';
  var xhr = new XMLHttpRequest();
  xhr.open('POST', '/upload?name=' + encodeURIComponent(me) +
    '&fname=' + encodeURIComponent(file.name || 'file') +
    '&caption=' + encodeURIComponent(caption));
  xhr.setRequestHeader('Content-Type', 'application/octet-stream');
  xhr.upload.onprogress = function (e) {
    if (e.lengthComputable) sendBtn.textContent = Math.round(e.loaded / e.total * 100) + '%';
  };
  function done(ok, code) {
    busy = false; sendBtn.disabled = false; sendBtn.textContent = 'পাঠান';
    if (ok) { clearPending(); t.value = ''; poll(); }
    else {
      t.value = caption;
      alert(code === 413 ? 'ফাইল খুব বড়। সর্বোচ্চ ২৫ MB।' : code === 429 ? 'একটু অপেক্ষা করে আবার চেষ্টা করুন।' : 'আপলোড হয়নি। আবার চেষ্টা করুন।');
    }
  }
  xhr.onload = function () { done(xhr.status === 200, xhr.status); };
  xhr.onerror = function () { done(false, 0); };
  xhr.send(file);
}

function send() {
  if (busy || !me) return;
  var text = t.value.trim();
  if (pending) { uploadFile(pending, text); return; }
  if (!text) return;
  t.value = '';
  fetch('/send', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ name: me, text: text })
  }).then(poll).catch(function () { t.value = text; });
}
f.onsubmit = function (e) { e.preventDefault(); send(); };
t.onkeydown = function (e) {
  if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); send(); }
};
</script>
</body>
</html>`;

// The chat UI lives on the fixed web page; this server only answers API calls from it.
const ALLOWED_ORIGINS = ['https://raseledutools.github.io'];
const server = http.createServer((req, res) => {
  const origin = req.headers.origin;
  if (origin && (ALLOWED_ORIGINS.indexOf(origin) >= 0 || /^http:\/\/(localhost|127\.0\.0\.1)(:\d+)?$/.test(origin))) {
    res.setHeader('Access-Control-Allow-Origin', origin);
    res.setHeader('Vary', 'Origin');
    res.setHeader('Access-Control-Allow-Methods', 'GET, POST, OPTIONS');
    res.setHeader('Access-Control-Allow-Headers', 'Content-Type');
    res.setHeader('Access-Control-Max-Age', '600');
  }
  if (req.method === 'OPTIONS') { res.writeHead(204); return res.end(); }
  if (req.method === 'GET' && req.url === '/') {
    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
    return res.end(PAGE);
  }

  if (req.method === 'GET' && req.url.startsWith('/poll')) {
    const u = new URL(req.url, 'http://x');
    const after = parseInt(u.searchParams.get('after')) || 0;
    const cid = (u.searchParams.get('cid') || '').slice(0, 30);
    const now = Date.now();
    if (cid) seen.set(cid, now);
    let online = 0;
    for (const [k, t] of seen) { if (now - t > 6000) seen.delete(k); else online++; }
    res.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
    return res.end(JSON.stringify({ messages: messages.filter((m) => m.id > after), online, maxFile: MAX_FILE }));
  }

  if (req.method === 'GET' && req.url.startsWith('/files/')) {
    const id = req.url.slice(7).split('?')[0];
    if (!/^[a-f0-9]{16}\.[a-z0-9]{1,8}$/.test(id)) { res.writeHead(404); return res.end(); }
    const fp = path.join(UPLOAD_DIR, id);
    return fs.stat(fp, (err, st) => {
      if (err || !st.isFile()) { res.writeHead(404); return res.end('Not found'); }
      const ext = path.extname(id).slice(1);
      const headers = {
        'Content-Length': st.size,
        'Cache-Control': 'public, max-age=31536000, immutable',
        'X-Content-Type-Options': 'nosniff',
        'Content-Security-Policy': "sandbox; default-src 'none'"
      };
      if (IMG_TYPES[ext]) {
        headers['Content-Type'] = IMG_TYPES[ext];
      } else {
        const m = messages.find((x) => x.file && x.file.stored === id);
        const orig = (m && m.file.name) || id;
        headers['Content-Type'] = 'application/octet-stream';
        headers['Content-Disposition'] = "attachment; filename*=UTF-8''" + encodeURIComponent(orig);
      }
      res.writeHead(200, headers);
      fs.createReadStream(fp).pipe(res);
    });
  }

  if (req.method === 'GET' && req.url.split('?')[0] === '/drive-setup') {
    const ip0 = req.socket.remoteAddress || '';
    const local = (ip0 === '127.0.0.1' || ip0 === '::1' || ip0 === '::ffff:127.0.0.1') &&
      !req.headers['x-forwarded-for'] && !req.headers['cf-connecting-ip'];
    if (!local) { res.writeHead(403); return res.end('only on the phone itself'); }
    if (!DRIVE_CFG) { res.writeHead(200, { 'Content-Type': 'text/plain; charset=utf-8' }); return res.end('drive.json নেই। GitHub secret DRIVE_JSON দিয়ে APK আবার build করুন।'); }
    res.writeHead(302, { Location: startDriveSetup() });
    return res.end();
  }

  if (req.method === 'POST' && req.url.startsWith('/upload')) {
    const ip = clientIp(req);
    const now = Date.now();
    if (now - (lastUpload.get(ip) || 0) < 1500) { res.writeHead(429); return res.end(); }
    lastUpload.set(ip, now);

    const declared = parseInt(req.headers['content-length']) || 0;
    if (declared > MAX_FILE) { res.writeHead(413, { Connection: 'close' }); return res.end('too big'); }

    const u = new URL(req.url, 'http://x');
    const name = String(u.searchParams.get('name') || '').trim().slice(0, 20);
    const text = String(u.searchParams.get('caption') || '').trim().slice(0, 1000);
    let origName = String(u.searchParams.get('fname') || 'file').replace(/[\\/\\\\\x00-\x1f]/g, '_').trim().slice(0, 100) || 'file';
    if (!name) { res.writeHead(400); return res.end(); }

    const id = crypto.randomBytes(8).toString('hex');
    const tmp = path.join(UPLOAD_DIR, id + '.part');
    const out = fs.createWriteStream(tmp);
    let size = 0, head = Buffer.alloc(0), failed = false;

    const fail = (code) => {
      if (failed) return; failed = true;
      out.destroy(); fs.unlink(tmp, () => {});
      if (!res.headersSent) { res.writeHead(code, { Connection: 'close' }); res.end(); }
    };

    req.on('data', (c) => {
      if (failed) return;
      size += c.length;
      if (size > MAX_FILE) { fail(413); return req.destroy(); }
      if (head.length < 16) head = Buffer.concat([head, c]).slice(0, 16);
      if (!out.write(c)) { req.pause(); out.once('drain', () => req.resume()); }
    });
    req.on('aborted', () => fail(400));
    req.on('error', () => fail(400));
    out.on('error', () => fail(500));
    req.on('end', () => {
      if (failed) return;
      if (size === 0) return fail(400);
      out.end(() => {
        let ext = sniffImage(head);
        const isImage = !!ext;
        if (!ext) {
          ext = (path.extname(origName).slice(1).toLowerCase().replace(/[^a-z0-9]/g, '').slice(0, 8)) || 'bin';
          if (IMG_TYPES[ext]) ext = 'bin'; // claims to be an image but isn't: never serve it inline
        }
        const stored = id + '.' + ext;
        fs.rename(tmp, path.join(UPLOAD_DIR, stored), (err) => {
          if (err) { fs.unlink(tmp, () => {}); res.writeHead(500); return res.end(); }
          const file = { stored, name: origName, size, image: isImage };
          if (DRIVE && !isImage) {
            // answer now, post the message once the file is safely on Drive
            res.writeHead(200, { 'Content-Type': 'application/json' });
            res.end(JSON.stringify({ ok: true, drive: true }));
            const fp = path.join(UPLOAD_DIR, stored);
            uploadToDrive(fp, origName, size).then((driveId) => {
              fs.unlink(fp, () => {});
              pushMessage({ id: nextId++, name, text, time: Date.now(), file: { driveId, name: origName, size, image: false } });
            }).catch((e) => {
              console.log('Drive upload failed, keeping file locally: ' + e.message);
              pushMessage({ id: nextId++, name, text, time: Date.now(), file });
            });
            return;
          }
          const message = { id: nextId++, name, text, time: Date.now(), file };
          pushMessage(message);
          res.writeHead(200, { 'Content-Type': 'application/json' });
          res.end(JSON.stringify({ ok: true, id: message.id }));
        });
      });
    });
    return;
  }

  if (req.method === 'POST' && req.url === '/send') {
    const ip = clientIp(req);
    const now = Date.now();
    if (now - (lastSent.get(ip) || 0) < 400) {
      res.writeHead(429); return res.end();
    }
    lastSent.set(ip, now);

    let body = '';
    req.on('data', (c) => { body += c; if (body.length > 5000) req.destroy(); });
    req.on('end', () => {
      try {
        const d = JSON.parse(body);
        const name = String(d.name || '').trim().slice(0, 20);
        const text = String(d.text || '').trim().slice(0, 1000);
        if (!name || !text) { res.writeHead(400); return res.end(); }
        const message = { id: nextId++, name, text, time: Date.now() };
        pushMessage(message);
        res.writeHead(200); res.end('ok');
      } catch (e) {
        res.writeHead(400); res.end();
      }
    });
    return;
  }

  res.writeHead(404); res.end('Not found');
});

server.listen(PORT, '0.0.0.0', () => console.log('Chat running on port ' + PORT));
