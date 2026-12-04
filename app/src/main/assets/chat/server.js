process.on('uncaughtException', (e) => { try { console.log('uncaught: ' + (e && e.stack || e)); } catch (x) {} });
process.on('unhandledRejection', (e) => { try { console.log('unhandled: ' + (e && e.stack || e)); } catch (x) {} });
// Telephone chat server - zero dependency, Node.js only.
// Run: node server.js   ->   http://localhost:3000
// API: tel.js   |   screen: ui.html (the same file as the web Telephone page)
const http = require('http');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');

const PORT = process.env.PORT || 3000;
const UPLOAD_DIR = path.join(__dirname, 'uploads');
// ---- Google Drive storage (optional) -------------------------------------
// If drive.json sits next to this file, every uploaded file goes to Google Drive and leaves the phone.
// Videos, audio and documents are opened straight from Drive (anyone with the link). Photos and status
// media stay private on Drive and are passed through this server. Without drive.json everything stays local.
// drive.json: { "client_id": "...", "client_secret": "...", "refresh_token": "...", "folder_name": "RasVideos" }
const https = require('https');
let DRIVE_CFG = null;
try {
  const c = JSON.parse(fs.readFileSync(path.join(__dirname, 'drive.json'), 'utf8'));
  if (c.client_id && c.client_secret) DRIVE_CFG = c;
} catch (e) {}
const DRIVE = !!(DRIVE_CFG && DRIVE_CFG.refresh_token);
// Storage mode (set from the chat menu by the owner, kept on this phone):
//   server = every file stays on this phone (25 MB each)   drive = every file goes straight to Drive (10 GB)
//   fast   = the file reaches this phone first (quick), then moves to Drive in the background
const MODE_FILE = path.join(__dirname, 'storage-mode.json');
let MODE = DRIVE ? 'drive' : 'server';
//   cloud  = files go to Cloudinary, data (telephone.json, CCTV people) is kept in Firebase; nothing stays on this phone
try { const m = JSON.parse(fs.readFileSync(MODE_FILE, 'utf8')).mode; if (['server', 'drive', 'fast', 'cloud'].indexOf(m) >= 0 && (DRIVE || m === 'server' || m === 'cloud')) MODE = m; } catch (e) {}
function setMode(m) {
  if (['server', 'drive', 'fast', 'cloud'].indexOf(m) < 0 || ((m === 'drive' || m === 'fast') && !DRIVE)) return false;
  MODE = m;
  if (m === 'cloud') cloudSyncStart(true);
  try { fs.writeFileSync(MODE_FILE, JSON.stringify({ mode: m })); } catch (e) {}
  console.log('Storage mode: ' + m);
  return true;
}
const maxFileNow = () => (MODE === 'cloud' ? 100 * 1024 * 1024 : DRIVE && MODE !== 'server' ? 10 * 1024 * 1024 * 1024 : 25 * 1024 * 1024);   // cloud: Cloudinary free plan, 100 MB   // per file
const maxLocalNow = () => Math.min(maxFileNow(), 300 * 1024 * 1024);                                  // a file that has to pass through this phone's storage

function gReq(opts, body) {
  return new Promise((resolve, reject) => {
    const r = https.request(opts, (res) => {
      let d = '';
      res.on('data', (c) => { d += c; });
      res.on('end', () => resolve({ status: res.statusCode, headers: res.headers, body: d }));
    });
    r.on('error', reject);
    r.setTimeout(120000, () => r.destroy(new Error('drive timeout')));
    if (body && typeof body.pipe === 'function') { body.on('error', (e) => r.destroy(e)); body.pipe(r); } else r.end(body);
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
  if (r.status !== 200) { if (r.status === 401) gTok = null; throw new Error('drive folder search: ' + r.status); }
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
// isPublic: let anyone with the link open it (needed when the chat plays it straight from Drive).
async function uploadToDrive(filePath, name, size, isPublic) {
  try { return await uploadOnce(filePath, name, size, isPublic); }
  catch (e) { gFolder = null; gTok = null; throw e; }          // folder removed / login expired: look again next time
}
async function uploadOnce(filePath, name, size, isPublic) {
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
  if (!isPublic) return id;
  const perm = JSON.stringify({ role: 'reader', type: 'anyone' });
  let shared = null;
  try {
    shared = await gReq({ method: 'POST', hostname: 'www.googleapis.com', path: '/drive/v3/files/' + id + '/permissions',
      headers: { Authorization: 'Bearer ' + tok, 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(perm) } }, perm);
  } catch (e) {}
  if (!shared || shared.status < 200 || shared.status > 299) {   // nobody could open it: keep the phone copy and retry
    await removeFromDrive(id).catch(() => {});
    throw new Error('drive share: ' + (shared ? shared.status : 'no answer'));
  }
  return id;
}
// ---- direct upload: the phone only creates the Drive upload session; the sender's device then sends the file
// straight to Google (never through the tunnel or this phone). origin lets the browser read Google's answers (CORS).
async function driveSession(name, size, origin) {
  try {
    const tok = await driveToken();
    const folder = await driveFolder(tok);
    const meta = JSON.stringify({ name, parents: [folder] });
    const headers = { Authorization: 'Bearer ' + tok, 'Content-Type': 'application/json; charset=UTF-8',
      'Content-Length': Buffer.byteLength(meta), 'X-Upload-Content-Length': size };
    if (origin && /^https?:\/\/[A-Za-z0-9.\-]+(:\d+)?$/.test(origin)) headers.Origin = origin;
    const init = await gReq({ method: 'POST', hostname: 'www.googleapis.com',
      path: '/upload/drive/v3/files?uploadType=resumable&fields=id', headers }, meta);
    const loc = init.headers.location;
    if (!loc) throw new Error('drive session: ' + init.status + ' ' + init.body.slice(0, 200));
    return loc;
  } catch (e) { gFolder = null; gTok = null; throw e; }
}
// the sender says the file is on Drive: check it is really ours and complete, then (optionally) open it to anyone with the link
async function driveFinalize(id, name, size, isPublic) {
  const tok = await driveToken();
  const r = await gReq({ method: 'GET', hostname: 'www.googleapis.com',
    path: '/drive/v3/files/' + encodeURIComponent(id) + '?fields=id,name,size', headers: { Authorization: 'Bearer ' + tok } });
  const f = gJson(r);
  if (r.status !== 200 || f.id !== id || +f.size !== +size || f.name !== name) {
    if (r.status === 401) gTok = null;
    throw new Error('drive check: ' + r.status);
  }
  if (!isPublic) return;
  const perm = JSON.stringify({ role: 'reader', type: 'anyone' });
  const shared = await gReq({ method: 'POST', hostname: 'www.googleapis.com', path: '/drive/v3/files/' + encodeURIComponent(id) + '/permissions',
    headers: { Authorization: 'Bearer ' + tok, 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(perm) } }, perm);
  if (shared.status < 200 || shared.status > 299) throw new Error('drive share: ' + shared.status);
}
async function removeFromDrive(id) {
  const tok = await driveToken();
  const r = await gReq({ method: 'DELETE', hostname: 'www.googleapis.com', path: '/drive/v3/files/' + encodeURIComponent(id),
    headers: { Authorization: 'Bearer ' + tok } });
  if (r.status === 401) gTok = null;
  if ([200, 204, 404].indexOf(r.status) < 0) throw new Error('drive delete: ' + r.status);
}
// pass a private Drive file (photo / status) through to the viewer, byte ranges included
async function streamFromDrive(req, res, driveId, headers) {
  // Drive sometimes answers 429 / 5xx or drops the connection for a moment: try again (up to 3 times) before the viewer sees an error
  for (let t = 0; t < 3; t++) {
    const tok = await driveToken();
    const h = { Authorization: 'Bearer ' + tok };
    if (req.headers.range) h.Range = req.headers.range;
    const done = await new Promise((resolve) => {
      let settled = false;
      const fin = (v) => { if (!settled) { settled = true; resolve(v); } };
      const r = https.request({ method: 'GET', hostname: 'www.googleapis.com',
        path: '/drive/v3/files/' + encodeURIComponent(driveId) + '?alt=media', headers: h }, (d) => {
        if (d.statusCode !== 200 && d.statusCode !== 206) {
          if (d.statusCode === 401) gTok = null;
          d.resume();
          if (d.statusCode === 401 || d.statusCode === 429 || d.statusCode >= 500) return fin(false);
          res.writeHead(d.statusCode === 404 ? 404 : 502); res.end(); return fin(true);
        }
        ['content-length', 'content-range'].forEach((k) => { if (d.headers[k]) headers[k] = d.headers[k]; });
        res.writeHead(d.statusCode, headers);
        if (req.method === 'HEAD') { d.destroy(); res.end(); return fin(true); }
        d.on('error', () => res.destroy());
        d.pipe(res);
        res.on('close', () => d.destroy());
        fin(true);
      });
      r.setTimeout(60000, () => r.destroy(new Error('drive timeout')));
      r.on('error', () => { if (!res.headersSent) fin(false); else { res.destroy(); fin(true); } });
      r.end();
    });
    if (done || res.headersSent || res.destroyed) return;
    await new Promise((ok) => setTimeout(ok, 600 * (t + 1)));
  }
  if (!res.headersSent) { res.writeHead(502); res.end(); }
}
if (DRIVE) console.log('Google Drive storage ON');

// ---- daily backup of the chat data (telephone.json = messages / users / groups, media.json) to the Drive folder ----
// One copy per day, named backup-YYYY-MM-DD-<file>; the newest 14 days are kept, older ones are removed. Private (not shared).
const BACKUP_FILES = ['telephone.json', 'media.json'], BACKUP_DAYS = 14;
const BACKUP_STATE = path.join(__dirname, 'backup-state.json');
async function backupToDrive(force) {
  const day = new Date().toISOString().slice(0, 10);
  let last = ''; try { last = JSON.parse(fs.readFileSync(BACKUP_STATE, 'utf8')).day; } catch (e) {}
  if (!force && last === day) return 0;
  let sent = 0;
  for (const f of BACKUP_FILES) {
    const p = path.join(__dirname, f);
    let st; try { st = fs.statSync(p); } catch (e) { continue; }
    if (!st.isFile() || st.size === 0) continue;
    const snap = p + '.backup-tmp';
    fs.copyFileSync(p, snap);                       // a frozen copy: the chat keeps writing while this uploads
    try {
      const nid = await uploadToDrive(snap, 'backup-' + day + '-' + f, st.size, false); sent++;
      if (force) await dropOlderSameName('backup-' + day + '-' + f, nid).catch(() => {});     // today's earlier copy is replaced
    }
    finally { fs.unlink(snap, () => {}); }
  }
  if (!sent) return 0;
  fs.writeFileSync(BACKUP_STATE, JSON.stringify({ day, at: Date.now() }));
  console.log('Backup to Drive done: ' + day);
  // remove old backups
  const tok = await driveToken(), folder = await driveFolder(tok);
  const q = "name contains 'backup-' and '" + folder + "' in parents and trashed=false";
  const r = await gReq({ method: 'GET', hostname: 'www.googleapis.com',
    path: '/drive/v3/files?pageSize=200&orderBy=createdTime%20desc&fields=files(id,name)&q=' + encodeURIComponent(q), headers: { Authorization: 'Bearer ' + tok } });
  if (r.status !== 200) return sent;
  const old = (gJson(r).files || []).filter((x) => /^backup-\d{4}-\d{2}-\d{2}-/.test(x.name)).slice(BACKUP_DAYS * BACKUP_FILES.length);
  for (const x of old) await removeFromDrive(x.id).catch(() => {});
  return sent;
}
async function dropOlderSameName(name, keepId) {
  const tok = await driveToken(), folder = await driveFolder(tok);
  const q = "name='" + name + "' and '" + folder + "' in parents and trashed=false";
  const r = await gReq({ method: 'GET', hostname: 'www.googleapis.com',
    path: '/drive/v3/files?fields=files(id)&q=' + encodeURIComponent(q), headers: { Authorization: 'Bearer ' + tok } });
  if (r.status !== 200) return;
  for (const x of gJson(r).files || []) if (x.id !== keepId) await removeFromDrive(x.id).catch(() => {});
}
if (DRIVE) {
  const tryBackup = () => backupToDrive().catch((e) => console.log('Backup failed, will retry: ' + e.message));
  setTimeout(tryBackup, 120000).unref();            // 2 min after start, then every hour: it only sends once per day
  setInterval(tryBackup, 3600000).unref();
}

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

// real visitor IP when running behind a tunnel (cloudflare / ssh tunnels)
function clientIp(req) {
  const xf = String(req.headers['x-forwarded-for'] || '').split(',')[0].trim();
  return req.headers['cf-connecting-ip'] || xf || req.socket.remoteAddress;
}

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
function mediaIndexLoad() { try { const x = JSON.parse(fs.readFileSync(INDEX_FILE, 'utf8')); if (Array.isArray(x)) mediaIndex = x; } catch (e) {} }
let indexTimer = null;
function saveIndex() {
  clearTimeout(indexTimer);
  indexTimer = setTimeout(() => { fs.writeFile(INDEX_FILE, JSON.stringify(mediaIndex), () => {}); }, 500);
}
// after an upload to Drive the record must point there, not at the file that left the phone
function reindex(msgs) {
  const byId = new Map(msgs.filter((m) => m.file && m.file.driveId).map((m) => [m.id, m.file.driveId]));
  let changed = false;
  mediaIndex.forEach((r) => {
    const driveId = byId.get(r.id);
    if (driveId && (r.driveId !== driveId || r.stored)) { r.driveId = driveId; delete r.stored; changed = true; }
  });
  if (changed) saveIndex();
}
function unindex(id) {                       // "delete for everyone" removes the record too
  const n = mediaIndex.length;
  mediaIndex = mediaIndex.filter((r) => r.id !== id);
  if (mediaIndex.length !== n) saveIndex();
}
function indexMessage(m) {
  const rec = { id: m.id, type: m.type, sender: m.from, to: m.to, text: m.text || '', time: m.ts };
  if (m.file) {
    rec.name = m.file.name; rec.size = m.file.size;
    rec.mime = EXT_MIME[extOf(m.file.name)] || 'application/octet-stream';
    if (m.file.driveId) rec.driveId = m.file.driveId; else rec.stored = m.file.stored;
  }
  mediaIndex.push(rec);
  if (mediaIndex.length > MAX_INDEX) mediaIndex = mediaIndex.slice(-MAX_INDEX);
  saveIndex();
}

// Stream one uploaded file to disk, then hand { stored, name, size, image } to done().
function receive(req, res, origName, done, cap) {
  const limit = cap || maxLocalNow();                 // CCTV recordings pass their own cap (they always land on this phone first)
  const declared = parseInt(req.headers['content-length']) || 0;
  if (declared > limit) { res.writeHead(413, { Connection: 'close' }); return res.end('too big'); }

  const id = crypto.randomBytes(8).toString('hex');
  const tmp = path.join(UPLOAD_DIR, id + '.part');
  const out = fs.createWriteStream(tmp);
  let size = 0, head = Buffer.alloc(0), failed = false, finished = false;

  const fail = (code) => {
    if (failed || finished) return; failed = true;
    out.destroy(); fs.unlink(tmp, () => {});
    if (!res.headersSent) { res.writeHead(code, { Connection: 'close' }); res.end(); }
  };

  req.on('data', (c) => {
    if (failed) return;
    size += c.length;
    if (size > limit) { fail(413); return req.destroy(); }
    if (head.length < 16) head = Buffer.concat([head, c]).slice(0, 16);
    if (!out.write(c)) { req.pause(); out.once('drain', () => req.resume()); }
  });
  req.on('aborted', () => fail(400));
  req.on('error', () => fail(400));
  res.on('error', () => {});
  out.on('error', () => fail(500));
  req.on('end', () => {
    if (failed) return;
    if (size === 0) return fail(400);
    finished = true;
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
        try { done({ stored, name: origName, size, image: isImage }); }
        catch (e) {
          console.log('upload callback: ' + (e && e.stack || e));
          if (!res.headersSent) { try { res.writeHead(500, { Connection: 'close' }); res.end(); } catch (x) {} }
        }
      });
    });
  });
}

// A file that was assembled on disk from chunks: sniff, rename, hand { stored, name, size, image } to done(null | file).
function finishStored(tmp, origName, size, done) {
  let head = Buffer.alloc(16), n = 0;
  try { const fd = fs.openSync(tmp, 'r'); n = fs.readSync(fd, head, 0, 16, 0); fs.closeSync(fd); }
  catch (e) { done(null); return; }
  head = head.slice(0, n);
  let ext = sniffImage(head);
  const isImage = !!ext;
  if (!ext) {
    ext = (path.extname(origName).slice(1).toLowerCase().replace(/[^a-z0-9]/g, '').slice(0, 8)) || 'bin';
    if (IMG_TYPES[ext]) ext = 'bin';
  }
  const stored = crypto.randomBytes(8).toString('hex') + '.' + ext;
  fs.rename(tmp, path.join(UPLOAD_DIR, stored), (err) => {
    if (err) return done(null);
    done({ stored, name: origName, size, image: isImage });
  });
}

// optional TURN relay for calls: turn.json = [{ "urls": [...], "username": "...", "credential": "..." }]
const ICE = [{ urls: ['stun:stun.l.google.com:19302', 'stun:stun1.l.google.com:19302'] }];
try { const t = JSON.parse(fs.readFileSync(path.join(__dirname, 'turn.json'), 'utf8')); if (Array.isArray(t)) ICE.push(...t); } catch (e) {}


// ---- restore of the chat data from the Drive backups (backup-YYYY-MM-DD-telephone.json / media.json) ----
// Runs by itself at start when this phone has no users yet, and on demand: http://localhost:PORT/restore-now?confirm=1 (on the phone itself).
// The newest backup that really holds users is used. What was on the phone before is kept as <file>.before-restore-<time>.
function driveDownload(tok, id) {
  return gReq({ method: 'GET', hostname: 'www.googleapis.com', path: '/drive/v3/files/' + encodeURIComponent(id) + '?alt=media', headers: { Authorization: 'Bearer ' + tok } });
}
async function restoreFromDrive() {
  if (!DRIVE) throw new Error('স্টোরেজ যুক্ত নেই');
  const tok = await driveToken(), folder = await driveFolder(tok);
  const q = "name contains 'backup-' and '" + folder + "' in parents and trashed=false";
  const r = await gReq({ method: 'GET', hostname: 'www.googleapis.com',
    path: '/drive/v3/files?pageSize=200&fields=files(id,name,size)&q=' + encodeURIComponent(q), headers: { Authorization: 'Bearer ' + tok } });
  if (r.status !== 200) throw new Error('backup list: ' + r.status);
  const files = (gJson(r).files || []).filter((x) => /^backup-\d{4}-\d{2}-\d{2}-(telephone|media)\.json$/.test(x.name));
  const days = Array.from(new Set(files.map((x) => x.name.slice(7, 17)))).sort().reverse();
  for (const day of days) {
    const cands = files.filter((x) => x.name === 'backup-' + day + '-telephone.json').sort((a, b) => (+b.size || 0) - (+a.size || 0));
    for (const c of cands) {
      const d = await driveDownload(tok, c.id);
      let j = null; try { j = JSON.parse(d.body); } catch (e) {}
      if (d.status !== 200 || !j || !j.users || Object.keys(j.users).length === 0 || !Array.isArray(j.msgs)) continue;
      const stamp = Date.now();
      const put = (name, body) => {
        const p = path.join(__dirname, name);
        if (fs.existsSync(p)) { try { fs.copyFileSync(p, p + '.before-restore-' + stamp); } catch (e) {} }
        fs.writeFileSync(p + '.restore-tmp', body); fs.renameSync(p + '.restore-tmp', p);
      };
      put('telephone.json', d.body);
      const m = files.filter((x) => x.name === 'backup-' + day + '-media.json').sort((a, b) => (+b.size || 0) - (+a.size || 0))[0];
      if (m) { const md = await driveDownload(tok, m.id); try { JSON.parse(md.body); if (md.status === 200) put('media.json', md.body); } catch (e) {} }
      console.log('Restored chat data from Drive backup of ' + day);
      return { day, users: Object.keys(j.users).length, msgs: j.msgs.length };
    }
  }
  throw new Error('কোনো কাজের backup পাওয়া যায়নি');
}
function localDbEmpty() {
  try { const j = JSON.parse(fs.readFileSync(path.join(__dirname, 'telephone.json'), 'utf8')); return !j.users || Object.keys(j.users).length === 0; }
  catch (e) { return true; }
}

let tel = null;
// ======================= CLOUD MODE: files -> Cloudinary, data -> Firebase Realtime Database =======================
// Files: unsigned upload (cloud name + preset, the same ones RasFocus uses; cloudinary.json next to this file can override them and add
// api_key / api_secret, which only a delete needs). A stored file is named "cld_" + base64url({r: type, v: version, p: path}).
// Data: telephone.json, cctv_people.json, cctv_emb.json are copied to Firebase (jsserver/data/*) a few seconds after every change,
// and read back at start when Firebase is newer (a new / wiped phone picks up everything). Needs rules: jsserver -> read/write auth != null.
const CLD = { cloud: 'de2w78yxh', preset: 'ml_default', key: '', secret: '' };
try {
  const c = JSON.parse(fs.readFileSync(path.join(__dirname, 'cloudinary.json'), 'utf8'));
  if (c.cloud_name) CLD.cloud = c.cloud_name;
  if (c.upload_preset) CLD.preset = c.upload_preset;
  CLD.key = c.api_key || ''; CLD.secret = c.api_secret || '';
} catch (e) {}
const isCld = (id) => /^cld_[A-Za-z0-9_-]+$/.test(String(id || ''));
const cldInfo = (id) => { try { return JSON.parse(Buffer.from(String(id).slice(4).replace(/-/g, '+').replace(/_/g, '/'), 'base64').toString('utf8')); } catch (e) { return null; } };
const cldUrl = (id) => { const j = cldInfo(id); return j ? 'https://res.cloudinary.com/' + CLD.cloud + '/' + j.r + '/upload/v' + j.v + '/' + j.p : ''; };
const CLD_IMG = /^(jpe?g|png|gif|webp|bmp|avif|tiff?|heic|heif)$/, CLD_VID = /^(mp4|m4v|mov|webm|mkv|3gp|avi|mp3|m4a|aac|ogg|oga|wav|opus|flac|amr)$/;
async function cloudUpload(filePath, name) {
  const size = fs.statSync(filePath).size;
  const e = ((/\.([A-Za-z0-9]{1,6})$/.exec(name || '') || [])[1] || '').toLowerCase();
  const rt = CLD_IMG.test(e) ? 'image' : CLD_VID.test(e) ? 'video' : 'raw';
  const pid = 'jsserver/' + crypto.randomBytes(12).toString('hex') + (rt === 'raw' && e ? '.' + e : '');
  const bd = '----jsrv' + crypto.randomBytes(8).toString('hex');
  let head = '';
  [['upload_preset', CLD.preset], ['public_id', pid]].forEach((kv) => { head += '--' + bd + '\r\nContent-Disposition: form-data; name="' + kv[0] + '"\r\n\r\n' + kv[1] + '\r\n'; });
  head += '--' + bd + '\r\nContent-Disposition: form-data; name="file"; filename="' + String(name || 'file').replace(/[^\w.\-]/g, '_') + '"\r\nContent-Type: application/octet-stream\r\n\r\n';
  const tail = '\r\n--' + bd + '--\r\n';
  const pt = new (require('stream').PassThrough)();
  pt.write(head);
  const rs = fs.createReadStream(filePath);
  rs.on('error', (er) => pt.destroy(er));
  rs.on('end', () => pt.end(tail));
  rs.pipe(pt, { end: false });
  const r = await gReq({ method: 'POST', hostname: 'api.cloudinary.com', path: '/v1_1/' + CLD.cloud + '/' + rt + '/upload',
    headers: { 'Content-Type': 'multipart/form-data; boundary=' + bd, 'Content-Length': Buffer.byteLength(head) + size + Buffer.byteLength(tail) } }, pt);
  const j = gJson(r);
  if (!j.public_id || !j.version) throw new Error('cloudinary ' + r.status + ' ' + ((j.error && j.error.message) || r.body.slice(0, 160)));
  const p = j.public_id + (rt !== 'raw' && e ? '.' + e : '');
  return 'cld_' + Buffer.from(JSON.stringify({ r: rt, v: j.version, p })).toString('base64').replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}
async function cloudRemove(id) {
  if (!CLD.key || !CLD.secret) return;                         // an unsigned upload cannot be deleted: only with api_key + api_secret in cloudinary.json
  const j = cldInfo(id); if (!j) return;
  const pid = j.r === 'raw' ? j.p : j.p.replace(/\.[A-Za-z0-9]{1,6}$/, '');
  const ts = Math.floor(Date.now() / 1000);
  const sig = crypto.createHash('sha1').update('public_id=' + pid + '&timestamp=' + ts + CLD.secret).digest('hex');
  const form = 'public_id=' + encodeURIComponent(pid) + '&timestamp=' + ts + '&api_key=' + encodeURIComponent(CLD.key) + '&signature=' + sig;
  const r = await gReq({ method: 'POST', hostname: 'api.cloudinary.com', path: '/v1_1/' + CLD.cloud + '/' + j.r + '/destroy',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded', 'Content-Length': Buffer.byteLength(form) } }, form);
  if (r.status < 200 || r.status > 299) throw new Error('cloudinary delete ' + r.status);
}
// a file kept in Cloudinary, read through this phone (old pages / private-looking photos): bytes are only passed along, never stored
function streamFromCloud(req, res, id, headers) {
  return new Promise((resolve) => {
    const u = cldUrl(id);
    if (!u) { res.writeHead(404); res.end(); return resolve(); }
    const x = new URL(u), h = {};
    if (req.headers.range) h.Range = req.headers.range;
    const r = https.request({ method: 'GET', hostname: x.hostname, path: x.pathname, headers: h }, (d) => {
      if (d.statusCode !== 200 && d.statusCode !== 206) { d.resume(); res.writeHead(d.statusCode === 404 ? 404 : 502); res.end(); return resolve(); }
      ['content-length', 'content-range'].forEach((k) => { if (d.headers[k]) headers[k] = d.headers[k]; });
      res.writeHead(d.statusCode, headers);
      if (req.method === 'HEAD') { d.destroy(); res.end(); return resolve(); }
      d.on('error', () => res.destroy());
      d.pipe(res);
      res.on('close', () => { d.destroy(); resolve(); });
    });
    r.setTimeout(60000, () => r.destroy(new Error('cloudinary timeout')));
    r.on('error', () => { if (!res.headersSent) { res.writeHead(502); res.end(); } else res.destroy(); resolve(); });
    r.end();
  });
}

const FB = { host: 'rasfocus-c746d-default-rtdb.firebaseio.com', key: 'AIzaSyBcsyn2COOfawUn0MVvQsM08_FUdlDd8Mw', tok: null, exp: 0 };   // same project / public web key as the page and RemoteService
const FB_AUTH = path.join(__dirname, 'fb-auth.json');
async function fbToken() {
  if (FB.tok && Date.now() < FB.exp - 60000) return FB.tok;
  let refresh = null;
  try { refresh = JSON.parse(fs.readFileSync(FB_AUTH, 'utf8')).refreshToken; } catch (e) {}
  let r = null, j = {};
  if (refresh) {
    const form = 'grant_type=refresh_token&refresh_token=' + encodeURIComponent(refresh);
    r = await gReq({ method: 'POST', hostname: 'securetoken.googleapis.com', path: '/v1/token?key=' + FB.key,
      headers: { 'Content-Type': 'application/x-www-form-urlencoded', 'Content-Length': Buffer.byteLength(form) } }, form);
    j = gJson(r);
    if (j.id_token) { FB.tok = j.id_token; FB.exp = Date.now() + (+j.expires_in || 3600) * 1000; return FB.tok; }
  }
  const body = JSON.stringify({ returnSecureToken: true });
  r = await gReq({ method: 'POST', hostname: 'identitytoolkit.googleapis.com', path: '/v1/accounts:signUp?key=' + FB.key,
    headers: { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(body) } }, body);
  j = gJson(r);
  if (!j.idToken) throw new Error('firebase login ' + r.status);
  try { fs.writeFileSync(FB_AUTH, JSON.stringify({ refreshToken: j.refreshToken })); } catch (e) {}
  FB.tok = j.idToken; FB.exp = Date.now() + (+j.expiresIn || 3600) * 1000;
  return FB.tok;
}
async function fbReq(method, p, body) {
  const tok = await fbToken();
  const data = body === undefined ? null : JSON.stringify(body);
  const h = { 'Content-Type': 'application/json' };
  if (data !== null) h['Content-Length'] = Buffer.byteLength(data);
  const r = await gReq({ method, hostname: FB.host, path: '/' + p + '.json?auth=' + encodeURIComponent(tok), headers: h }, data === null ? undefined : data);
  if (r.status === 401) FB.tok = null;
  if (r.status < 200 || r.status > 299) throw new Error('firebase ' + r.status + ' ' + r.body.slice(0, 120));
  return gJson(r);
}
const CLOUD_FILES = { 'telephone.json': 'telephone', 'cctv_people.json': 'cctv_people', 'cctv_emb.json': 'cctv_emb' };
const cloudSeen = {};                                         // file -> mtime already copied to / read from Firebase
const CHUNK = 400000;
async function cloudPushFile(name) {
  const f = path.join(__dirname, name);
  if (!fs.existsSync(f)) return;
  const mt = fs.statSync(f).mtimeMs, txt = fs.readFileSync(f, 'utf8'), c = [];
  for (let i = 0; i < txt.length; i += CHUNK) c.push(txt.slice(i, i + CHUNK));
  await fbReq('PUT', 'jsserver/data/' + CLOUD_FILES[name], { t: Math.floor(mt), n: c.length, c });
  cloudSeen[name] = mt;
}
async function cloudPullFile(name) {                           // Firebase newer than this phone's copy: take it
  const k = CLOUD_FILES[name], f = path.join(__dirname, name);
  const t = await fbReq('GET', 'jsserver/data/' + k + '/t');
  if (!t) return false;
  const mt = fs.existsSync(f) ? fs.statSync(f).mtimeMs : 0;
  if (!(+t > mt + 1500)) { cloudSeen[name] = mt; return false; }
  const d = await fbReq('GET', 'jsserver/data/' + k);
  const c = Array.isArray(d.c) ? d.c : Object.keys(d.c || {}).sort((a, b) => a - b).map((x) => d.c[x]);
  const txt = c.join('');
  JSON.parse(txt);                                             // never write a half / broken copy
  fs.writeFileSync(f + '.cloud-tmp', txt); fs.renameSync(f + '.cloud-tmp', f);
  cloudSeen[name] = fs.statSync(f).mtimeMs;
  console.log('Cloud: ' + name + ' restored from Firebase');
  return true;
}
async function cloudPull() { for (const n of Object.keys(CLOUD_FILES)) { try { await cloudPullFile(n); } catch (e) { console.log('Cloud pull: ' + e.message); } } }
let cloudTimer = null, cloudBusy = false;
async function cloudSyncOnce(force) {
  if (cloudBusy || MODE !== 'cloud') return;
  cloudBusy = true;
  try {
    for (const n of Object.keys(CLOUD_FILES)) {
      const f = path.join(__dirname, n);
      if (!fs.existsSync(f)) continue;
      if (force || fs.statSync(f).mtimeMs > (cloudSeen[n] || 0) + 500) { try { await cloudPushFile(n); } catch (e) { console.log('Cloud push: ' + e.message); } }
    }
  } finally { cloudBusy = false; }
}
function cloudSyncStart(force) {
  if (!cloudTimer) { cloudTimer = setInterval(() => { cloudSyncOnce(false); }, 6000); if (cloudTimer.unref) cloudTimer.unref(); }
  if (force) { Object.keys(cloudSeen).forEach((k) => { cloudSeen[k] = 0; }); setTimeout(() => cloudSyncOnce(true), 300); }
}
async function cloudCheck() {                                  // the owner switched to cloud: is Firebase really writable?
  try { await fbReq('PUT', 'jsserver/ping', { t: Date.now() }); return { ok: true }; } catch (e) { return { ok: false, err: String(e.message || e).slice(0, 160) }; }
}
if (MODE === 'cloud') cloudSyncStart(false);

const driveAdapter = DRIVE ? { upload: (stored, name, size, isPublic) => uploadToDrive(path.join(UPLOAD_DIR, stored), name, size, isPublic),
  remove: (id) => isCld(id) ? cloudRemove(id) : removeFromDrive(id), session: driveSession, finalize: driveFinalize } : null;
const cloudAdapter = { upload: (stored, name) => cloudUpload(path.join(UPLOAD_DIR, stored), name),
  remove: (id) => isCld(id) ? cloudRemove(id) : (DRIVE ? removeFromDrive(id) : Promise.resolve()) };      // no session / finalize: no direct-to-storage upload, files come through the phone and move on
function initTel() {
  mediaIndexLoad();
  tel = require('./tel')({
  dir: __dirname, uploadDir: UPLOAD_DIR, get maxFile() { return maxFileNow(); }, get maxLocal() { return maxLocalNow(); }, mode: () => MODE, setMode,
  clientIp, receive, finish: finishStored, removeFile, kindOf, index: indexMessage, reindex, unindex,
  hasFile: (stored) => fs.existsSync(path.join(UPLOAD_DIR, stored)),
  get drive() { return MODE === 'cloud' ? cloudAdapter : (DRIVE ? driveAdapter : null); },
  realDrive: DRIVE, cloudCheck,
  ice: () => ICE,
  streamDrive: (req, res, id, headers) => isCld(id) ? streamFromCloud(req, res, id, headers) : DRIVE ? streamFromDrive(req, res, id, headers) : (res.writeHead(404), res.end()),
  driveToken: DRIVE ? async () => ({ token: await driveToken(), exp: gTokExp }) : null      // TEST: viewers read a video straight from Google (scope drive.file = only this app's own files, ~1 h)
  });
}

// audio / video play inside the chat, so they need their real type and byte ranges
function serveFile(req, res, id) {
  if (!/^[a-f0-9]{16}\.[a-z0-9]{1,8}$/.test(id)) { res.writeHead(404); return res.end(); }
  const fp = path.join(UPLOAD_DIR, id);
  fs.stat(fp, (err, st) => {
    const onDisk = !err && st.isFile();
    const driveId = onDisk || !DRIVE ? '' : tel.driveIdOf(id);
    if (!onDisk && !driveId) { res.writeHead(404); return res.end('Not found'); }
    const ext = path.extname(id).slice(1);
    const media = EXT_KIND.audio.indexOf(ext) >= 0 || EXT_KIND.video.indexOf(ext) >= 0;
    const orig = tel.nameOfFile(id) || id;
    const headers = {
      'Cache-Control': 'public, max-age=31536000, immutable',
      'X-Content-Type-Options': 'nosniff',
      'Content-Security-Policy': "sandbox; default-src 'none'",
      'Accept-Ranges': 'bytes'
    };
    if (IMG_TYPES[ext]) headers['Content-Type'] = IMG_TYPES[ext];
    else if (media) headers['Content-Type'] = EXT_MIME[ext] || 'application/octet-stream';
    else headers['Content-Type'] = 'application/octet-stream';
    if (!IMG_TYPES[ext] && (!media || /[?&]dl=1/.test(req.url))) headers['Content-Disposition'] = "attachment; filename*=UTF-8''" + encodeURIComponent(orig);

    if (!onDisk) {
      return streamFromDrive(req, res, driveId, headers).catch(() => { if (!res.headersSent) { res.writeHead(502); res.end(); } });
    }

    let start = 0, end = st.size - 1, code = 200;
    const r = /^bytes=(\d*)-(\d*)$/.exec(req.headers.range || '');
    if (r && (r[1] || r[2])) {
      if (r[1]) { start = +r[1]; if (r[2]) end = Math.min(+r[2], end); }
      else start = Math.max(0, st.size - +r[2]);
      if (start > end || start >= st.size) { res.writeHead(416, { 'Content-Range': 'bytes */' + st.size }); return res.end(); }
      code = 206; headers['Content-Range'] = 'bytes ' + start + '-' + end + '/' + st.size;
    }
    headers['Content-Length'] = end - start + 1;
    res.writeHead(code, headers);
    if (req.method === 'HEAD' || st.size === 0) return res.end();
    const rs = fs.createReadStream(fp, { start, end });
    rs.on('error', () => res.destroy());
    res.on('close', () => rs.destroy());
    rs.pipe(res);
  });
}

// ---- "Backup" button of the server panel: every file still on the phone goes to Drive, then the chat data (JSON) is saved there too.
// After it the phone holds no media: the chat shows everything from Drive.
const backupJob = { running: false, step: '', total: 0, left: 0, ok: null, msg: '', at: 0 };
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
async function runBackup() {
  if (backupJob.running) return;
  Object.assign(backupJob, { running: true, step: 'files', total: 0, left: 0, ok: null, msg: '' });
  let timer = null;
  try {
    if (!DRIVE) throw new Error('স্টোরেজ যুক্ত নেই');
    backupJob.total = backupJob.left = tel.driveLeft();
    timer = setInterval(() => { backupJob.left = tel.driveLeft(); }, 1000);
    const left = await tel.flushToDrive();
    clearInterval(timer); timer = null;
    backupJob.left = left;
    backupJob.step = 'json';
    await sleep(1500);                                   // the database now knows the Drive addresses: save that state
    const sent = await backupToDrive(true);
    if (!sent) throw new Error('ব্যাকআপ করার মতো চ্যাট ডাটা নেই');
    backupJob.step = 'clean';
    await sleep(6500);                                   // local copies are removed a few seconds after they reached Drive
    try {
      fs.readdirSync(UPLOAD_DIR).forEach((f) => {         // dead half-uploads older than 1 hour
        if (!/\.(part|chunks)$/.test(f)) return;
        const p = path.join(UPLOAD_DIR, f);
        try { if (Date.now() - fs.statSync(p).mtimeMs > 3600000) fs.unlinkSync(p); } catch (e) {}
      });
    } catch (e) {}
    backupJob.left = tel.driveLeft();
    backupJob.ok = backupJob.left === 0;
    backupJob.msg = backupJob.ok ? '' : backupJob.left + 'টি ফাইল যায়নি (নেট সমস্যা), আবার চাপুন';
  } catch (e) {
    backupJob.ok = false; backupJob.msg = String(e && e.message || e);
    console.log('Backup button failed: ' + backupJob.msg);
  } finally {
    if (timer) clearInterval(timer);
    backupJob.running = false; backupJob.step = 'done'; backupJob.at = Date.now();
  }
}
const isLocalReq = (req) => {
  const ip0 = req.socket.remoteAddress || '';
  return (ip0 === '127.0.0.1' || ip0 === '::1' || ip0 === '::ffff:127.0.0.1') && !req.headers['x-forwarded-for'] && !req.headers['cf-connecting-ip'];
};

// The same screen (ui.html) runs here and on the fixed web page; the page calls this API with CORS.
const ALLOWED_ORIGINS = ['https://raseledutools.github.io'];
const server = http.createServer((req, res) => {
  const origin = req.headers.origin;
  if (origin && (ALLOWED_ORIGINS.indexOf(origin) >= 0 || /^http:\/\/(localhost|127\.0\.0\.1)(:\d+)?$/.test(origin))) {
    res.setHeader('Access-Control-Allow-Origin', origin);
    res.setHeader('Vary', 'Origin');
    res.setHeader('Access-Control-Allow-Methods', 'GET, POST, OPTIONS');
    res.setHeader('Access-Control-Allow-Headers', 'Content-Type, Authorization');
    res.setHeader('Access-Control-Max-Age', '600');
  }
  if (req.method === 'OPTIONS') { res.writeHead(204); return res.end(); }
  const pathname = req.url.split('?')[0];
  if (req.method === 'GET' && (pathname === '/' || pathname === '/index.html')) {
    return fs.readFile(path.join(__dirname, 'ui.html'), (err, html) => {
      if (err) { res.writeHead(500); return res.end('ui.html missing'); }
      res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store' });
      res.end(html);
    });
  }

  if (tel.handle(req, res)) return;

  if ((req.method === 'GET' || req.method === 'HEAD') && pathname.startsWith('/files/')) return serveFile(req, res, pathname.slice(7));

  if (req.method === 'GET' && req.url.split('?')[0] === '/drive-setup') {
    const ip0 = req.socket.remoteAddress || '';
    const local = (ip0 === '127.0.0.1' || ip0 === '::1' || ip0 === '::ffff:127.0.0.1') &&
      !req.headers['x-forwarded-for'] && !req.headers['cf-connecting-ip'];
    if (!local) { res.writeHead(403); return res.end('only on the phone itself'); }
    if (!DRIVE_CFG) { res.writeHead(200, { 'Content-Type': 'text/plain; charset=utf-8' }); return res.end('drive.json নেই। GitHub secret DRIVE_JSON দিয়ে APK আবার build করুন।'); }
    res.writeHead(302, { Location: startDriveSetup() });
    return res.end();
  }

  if (pathname === '/restore-now') {
    if (!isLocalReq(req)) { res.writeHead(403); return res.end('only on the phone itself'); }
    const hdr = { 'Content-Type': 'text/plain; charset=utf-8', 'Cache-Control': 'no-store' };
    if (!/(^|[?&])confirm=1(&|$)/.test(req.url.split('?')[1] || '')) {
      res.writeHead(200, hdr);
      return res.end('এই ফোনের বর্তমান chat data এর সবচেয়ে নতুন backup দিয়ে বদলে যাবে (পুরনোটা .before-restore ফাইলে থাকবে)।\nচালাতে খুলুন: /restore-now?confirm=1');
    }
    return restoreFromDrive().then((r) => { tel.reloadDb(); mediaIndexLoad(); res.writeHead(200, hdr);
      res.end('✅ Restore হয়েছে: backup ' + r.day + ', ' + r.users + ' জন user, ' + r.msgs + 'টি message। অ্যাপে আবার login করুন।'); })
      .catch((e) => { res.writeHead(500, hdr); res.end('❌ ' + (e && e.message || e)); });
  }

  if (pathname === '/backup-now' || pathname === '/backup-status') {
    if (!isLocalReq(req)) { res.writeHead(403); return res.end('only on the phone itself'); }
    if (pathname === '/backup-now' && req.method === 'POST' && !backupJob.running) { Object.assign(backupJob, { step: 'starting', ok: null, msg: '' }); setImmediate(runBackup); }
    let local = 0; try { local = fs.readdirSync(UPLOAD_DIR).length; } catch (e) {}
    res.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
    return res.end(JSON.stringify(Object.assign({ drive: DRIVE, local }, backupJob)));
  }

  res.writeHead(404); res.end('Not found');
});

server.requestTimeout = 0;
server.headersTimeout = 60000;
server.timeout = 0;
server.on('clientError', (e, sock) => { try { sock.destroy(); } catch (x) {} });
(async () => {
  if (DRIVE && localDbEmpty()) { try { await restoreFromDrive(); } catch (e) { console.log('Auto restore skipped: ' + e.message); } }
  const boot = () => {
    initTel();
    server.listen(PORT, '0.0.0.0', () => console.log('Telephone chat running on port ' + PORT));
  };
  if (MODE === 'cloud') Promise.race([cloudPull(), new Promise((ok) => setTimeout(ok, 8000))]).catch(() => {}).then(boot);   // Firebase may hold newer data
  else boot();
})();
