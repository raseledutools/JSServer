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
const MAX_FILE = 25 * 1024 * 1024; // 25 MB per file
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

function pushMessage(message) {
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

var MAX_FILE = 25 * 1024 * 1024;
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
  if (file.size > MAX_FILE) { alert('ফাইল খুব বড়। সর্বোচ্চ ২৫ MB।'); return; }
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

const server = http.createServer((req, res) => {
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
    return res.end(JSON.stringify({ messages: messages.filter((m) => m.id > after), online }));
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
          const message = {
            id: nextId++, name, text, time: Date.now(),
            file: { stored, name: origName, size, image: isImage }
          };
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
