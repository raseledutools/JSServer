// Telephone API (zero dependency): the Rajib Tutorial app's Telephone, served by this phone.
// Number + PIN login, 1:1 chats, groups, status (24h), read ticks, typing, online / last seen,
// reactions, reply, forward, delete, and signalling for voice / video calls. All under /tel/*.
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');

const MAIN = 'g_main';              // the old public "Group Chat": every member is in it
const CCTV = 'g_cctv';              // CCTV recordings of the CC camera land here (posted by the pseudo user below)
const CCTV_USER = 'cctv';
const BOT = 'helper';                // the AI assistant everybody can chat with (pseudo user)
const MAX_KEEP = 3000;
const DAY = 24 * 3600 * 1000;

module.exports = function createTelephone(opt) {
  const DIR = opt.dir;
  const UPLOAD_DIR = opt.uploadDir;
  const DB_FILE = path.join(DIR, 'telephone.json');

  let db = null, saveTimer = null, writing = false, again = false;

  // messages of the old single group chat (messages.json) move into "Group Chat"
  function migrateOldChat() {
    let old = [];
    try { old = JSON.parse(fs.readFileSync(path.join(DIR, 'messages.json'), 'utf8')); } catch (e) { return; }
    old.forEach((m) => {
      if (!m || !m.name) return;
      const n = { id: newId(), from: 'old:' + m.name, fromName: m.name, to: MAIN, type: 'text',
        text: String(m.text || ''), ts: +m.time || Date.now(), rev: ++db.rev, dl: [], read: [], reacts: {} };
      if (m.file) {
        n.file = { name: m.file.name, size: m.file.size };
        if (m.file.driveId) n.file.driveId = m.file.driveId; else n.file.stored = m.file.stored;
        n.type = m.file.image ? 'image' : opt.kindOf(m.file);
      }
      db.msgs.push(n);
    });
    save();
  }

  function newId() { return Date.now().toString(36) + crypto.randomBytes(5).toString('hex'); }

  function save() {
    if (saveTimer) return;
    saveTimer = setTimeout(() => { saveTimer = null; flush(); }, 400);
  }
  function flush() {
    if (writing) { again = true; return; }
    writing = true;
    const tmp = DB_FILE + '.tmp';
    fs.writeFile(tmp, JSON.stringify(db), (err) => {
      const done = () => { writing = false; if (again) { again = false; flush(); } };
      if (err) return done();
      fs.rename(tmp, DB_FILE, done);
    });
  }

  try { db = JSON.parse(fs.readFileSync(DB_FILE, 'utf8')); } catch (e) {
    // never overwrite a database we could not read
    if (fs.existsSync(DB_FILE)) { try { fs.renameSync(DB_FILE, DB_FILE + '.bad-' + Date.now()); } catch (x) {} }
  }
  if (!db) {
    db = { epoch: crypto.randomBytes(6).toString('hex'), rev: 0, users: {}, msgs: [], groups: {}, stories: [] };
    db.groups[MAIN] = { id: MAIN, name: 'Group Chat', members: [], admin: '', createdAt: Date.now() };
    migrateOldChat();
  }

  // ---- long poll ------------------------------------------------------------
  const waiters = new Set();
  let wakeTimer = null;
  const wakeSet = new Set();        // numbers to wake; '*' = everyone
  function wake(who) {
    (who || ['*']).forEach((n) => wakeSet.add(n));
    if (wakeTimer) return;
    wakeTimer = setTimeout(() => {
      wakeTimer = null;
      const all = wakeSet.has('*');
      Array.from(waiters).forEach((w) => { if (all || wakeSet.has(w.num)) w.done(); });
      wakeSet.clear();
    }, 40);
  }

  const lastPoll = new Map();       // number -> time of the last sync request
  const typing = new Map();         // "to|from" -> time
  const signals = new Map();        // number -> [{seq, from, room, kind, data, dev, toDev, ts}]
  let sigSeq = Date.now();
  const fails = new Map();          // number -> {n, until}
  const regs = new Map();           // ip -> [times]
  const lastUpload = new Map();

  // ---- helpers --------------------------------------------------------------
  function normNum(s) {
    let d = String(s || '').replace(/\D/g, '');
    if (d.length === 13 && d.startsWith('880')) d = d.slice(2);
    if (d.length === 10 && d.startsWith('1')) d = '0' + d;
    return /^\d{6,15}$/.test(d) ? d : '';
  }
  const clean = (s, n) => String(s == null ? '' : s).replace(/[\x00-\x08\x0b-\x1f\x7f]/g, '').trim().slice(0, n);
  const sha = (s) => crypto.createHash('sha256').update(s).digest('hex');
  const isGroup = (id) => String(id).startsWith('g_');
  const has = (o, k) => Object.prototype.hasOwnProperty.call(o, k);
  const user = (n) => (has(db.users, n) ? db.users[n] : null);
  const group = (id) => (has(db.groups, id) ? db.groups[id] : null);
  const inGroup = (g, n) => !!g && (g.id === MAIN || g.members.indexOf(n) >= 0);
  const canSee = (m, n) => (isGroup(m.to) ? inGroup(group(m.to), n) : m.from === n || m.to === n);
  const audience = (m) => {
    if (!isGroup(m.to)) return [m.from, m.to];
    const g = group(m.to);
    return !g || g.id === MAIN ? ['*'] : g.members;
  };
  function changed() { db.rev++; save(); wake(); }       // users / groups / status changed
  function touch(m) { m.rev = ++db.rev; save(); wake(audience(m)); }
  const findMsg = (id) => db.msgs.find((m) => m.id === id);

  function fileInUse(stored) {
    return db.msgs.some((m) => m.file && m.file.stored === stored) || db.stories.some((s) => s.file && s.file.stored === stored);
  }
  const withFile = () => db.msgs.concat(db.stories).filter((x) => x.file);
  // A message / status lost its file. keepDrive: old messages trimmed from the list keep their Drive copy.
  function dropFile(file, keepDrive) {
    if (!file) return;
    if (file.stored && !fileInUse(file.stored)) opt.removeFile(file.stored);
    if (file.driveId && !keepDrive && !withFile().some((x) => x.file.driveId === file.driveId)) queueDriveDelete(file.driveId);
  }

  // ---- Drive queue: uploads and deletes are retried until they work, also after a restart --------
  function queueDriveDelete(id) {
    db.driveDel = db.driveDel || [];
    if (db.driveDel.indexOf(id) < 0) db.driveDel.push(id);
    save(); setImmediate(pump);
  }
  const tries = new Map();          // job -> { n, at }
  let pumping = false;
  function nextJob() {
    const ready = (k) => !tries.has(k) || tries.get(k).at <= Date.now();
    const del = (db.driveDel || []).find((id) => ready('d' + id));
    if (del) return { key: 'd' + del, del };
    if (opt.mode && opt.mode() === 'server') return null;        // "all on the server": nothing moves to Drive by itself
    const x = withFile().find((y) => y.file.stored && !y.file.driveId && ready('u' + y.file.stored) && opt.hasFile(y.file.stored));
    return x ? { key: 'u' + x.file.stored, file: x.file } : null;
  }
  // photos and status media stay private (served through the phone); the rest is opened straight from Drive
  const keepsName = (x) => !x.to || x.type === 'image' || x.from === CCTV_USER;
  async function moveToDrive(file) {
    const stored = file.stored;
    const isPublic = !withFile().filter((x) => x.file.stored === stored).every(keepsName);
    const driveId = await opt.drive.upload(stored, file.name, file.size, isPublic);
    const refs = withFile().filter((x) => x.file.stored === stored);
    if (!refs.length) { opt.removeFile(stored); return queueDriveDelete(driveId); }      // deleted while uploading
    refs.forEach((x) => {
      const f = { driveId, name: x.file.name, size: x.file.size };
      if (!isPublic) f.stored = stored;                    // keeps its /files/ address
      x.file = f;
      if (x.to) touch(x);
    });
    changed();
    opt.reindex(refs);
    setTimeout(() => opt.removeFile(stored), 5000);        // after the database is safely written
  }
  async function pump() {
    if (!opt.drive || pumping) return;
    pumping = true;
    let job;
    try {
      while ((job = nextJob())) {
        if (job.del) {
          await opt.drive.remove(job.del);
          db.driveDel = db.driveDel.filter((id) => id !== job.del); save();
        } else await moveToDrive(job.file);
        tries.delete(job.key);
      }
    } catch (e) {                                           // try again later: 30s, 1m, 2m ... at most 30m
      const jk = job ? job.key : 'x';
      const n = ((tries.get(jk) || {}).n || 0) + 1;
      tries.set(jk, { n, at: Date.now() + Math.min(30000 * Math.pow(2, n - 1), 1800000) });
      console.log('Drive failed, will retry (' + n + '): ' + e.message);
    } finally { pumping = false; }
  }
  // files still waiting on this phone (or Drive deletions still to do)
  const driveLeft = () => withFile().filter((y) => y.file.stored && !y.file.driveId && opt.hasFile(y.file.stored)).length + (db.driveDel || []).length;
  // "Backup" button: send everything that is still on the phone to Drive now (retrying), resolves with how many are left
  async function flushToDrive() {
    if (!opt.drive) throw new Error('no drive');
    for (let i = 0; i < 4; i++) {
      const t0 = Date.now();
      while (pumping && Date.now() - t0 < 600000) await new Promise((r) => setTimeout(r, 500));
      tries.clear();
      await pump();
      if (!driveLeft()) break;
      await new Promise((r) => setTimeout(r, 3000));
    }
    return driveLeft();
  }
  const driveIdOf = (stored) => {
    const x = withFile().find((y) => y.file.stored === stored && y.file.driveId);
    return x ? x.file.driveId : '';
  };

  // Web Push for the web page (closed browser too). A problem here must never stop the chat itself.
  let webPush = null;
  try { webPush = require('./webpush')(DIR); } catch (e) { console.log('Web Push off: ' + e.message); }
  function pushNotify(m) {
    if (!webPush) return;
    const to = (audience(m)[0] === '*' ? Object.keys(db.users) : audience(m)).filter((n) => n !== m.from);
    const u = user(m.from), g = isGroup(m.to) ? group(m.to) : null;
    const who = (u && u.name) || m.fromName || m.from;
    const call = m.type === 'call';
    const body = call ? '📞 Incoming ' + m.text + ' call' : m.type === 'text' ? m.text : m.type === 'image' ? m.text || '📷 Photo'
      : m.type === 'audio' ? '🎤 Voice message' : m.type === 'video' ? '🎥 Video' : '📎 ' + ((m.file && m.file.name) || 'File');
    const alive = (num, th) => !!user(num) && user(num).tokens.indexOf(th) >= 0;
    const payload = { title: g ? g.name + ' · ' + who : who, body: String(body).slice(0, 180), tag: isGroup(m.to) ? m.to : m.from, call, id: m.id, image: pictureLink(m) };
    webPush.send(to, alive, payload, call ? 45 : DAY / 1000);       // a call that cannot be delivered at once is useless later
    if (!call) return;
    // a browser pop-up cannot ring by itself: repeat it every 4 s while the call is unanswered (each one sounds + vibrates again)
    let n = 0;
    const iv = setInterval(() => {
      const cur = findMsg(m.id);
      if (cur && cur.ans === 0 && ++n < 10) { webPush.send(to, alive, payload, 20); return; }
      clearInterval(iv);
      webPush.send(to, alive, { close: true, tag: 'call', title: cur && cur.ans === 1 ? 'Call answered' : 'Call ended', body: '' }, 20);   // remove the ringing pop-up
    }, 4000);
    if (iv.unref) iv.unref();
  }
  // the photo for a browser notification: the browser fetches it from this phone over the current public link
  function pictureLink(m) {
    if (m.type !== 'image' || !m.file || !m.file.stored) return '';
    try {
      const u = fs.readFileSync(path.join(process.env.HOME || '', 'tunnel', path.basename(DIR) + '.url'), 'utf8').trim();
      return /^https:\/\/[a-z0-9.-]+$/i.test(u) ? u + '/files/' + encodeURIComponent(m.file.stored) : '';
    } catch (e) { return ''; }
  }
  const bearerHash = (req) => sha(String(req.headers.authorization || '').replace(/^Bearer\s+/i, ''));

  function addMsg(m) {
    Object.assign(m, { id: newId(), ts: Date.now(), dl: [], read: [], reacts: {} });
    db.msgs.push(m);
    if (opt.index) opt.index(m);
    if (db.msgs.length > MAX_KEEP) db.msgs.splice(0, db.msgs.length - MAX_KEEP).forEach((x) => dropFile(x.file, true));
    typing.delete(m.to + '|' + m.from);
    touch(m);
    try { pushNotify(m); } catch (e) { console.log('push: ' + e.message); }
    if (m.to === BOT && m.from !== BOT && m.type !== 'call') setImmediate(() => botAnswer(m.from));
    return m;
  }

  function target(me, to) {        // a chat the user may write to
    to = String(to || '');
    if (isGroup(to)) return inGroup(group(to), me) ? to : '';
    if (to === BOT) return user(BOT) ? BOT : '';
    const n = normNum(to);
    return n && n !== me ? n : '';
  }

  // ---- Helper: an AI assistant in the chat. The owner gives an API key of any "OpenAI compatible" service; the key stays
  // in bot.json on this phone (never sent to any app, not part of the Drive backup). Each person's chat with it is private.
  const BOT_FILE = path.join(DIR, 'bot.json');
  const KEYLESS = 'https://text.pollinations.ai/openai';          // free public service that answers without any key (default)
  const botCfg = { on: true, base: KEYLESS, model: 'gpt-oss-20b', key: '' };
  const ready = () => !!botCfg.key || botCfg.base === KEYLESS;
  try { Object.assign(botCfg, JSON.parse(fs.readFileSync(BOT_FILE, 'utf8'))); } catch (e) {}
  const botBusy = new Set();
  const botUsed = new Map();        // number -> [times]
  function ensureBot() {            // only beside real people: an otherwise empty database must stay 'empty' (auto restore)
    if (db.users[BOT] || !Object.keys(db.users).some((n) => n !== BOT && n !== CCTV_USER)) return;
    db.users[BOT] = { name: 'Helper 🤖', salt: '', hash: '', tokens: [], createdAt: Date.now(), seen: 0 };
    changed();
  }
  function askAI(cfg, messages) {
    return new Promise((resolve, reject) => {
      let u;
      try { u = new URL(cfg.base.replace(/\/+$/, '') + '/chat/completions'); } catch (e) { return reject(new Error('url')); }
      const body = Buffer.from(JSON.stringify({ model: cfg.model, messages }));
      const lib = u.protocol === 'http:' ? require('http') : require('https');
      const r = lib.request(u, { method: 'POST', headers: Object.assign({ 'Content-Type': 'application/json', 'Content-Length': body.length }, cfg.key ? { Authorization: 'Bearer ' + cfg.key } : {}) }, (res) => {
        const parts = []; let size = 0;
        res.on('data', (c) => { size += c.length; if (size > 1000000) r.destroy(new Error('too big')); else parts.push(c); });
        res.on('error', reject);
        res.on('end', () => {
          let j = null; try { j = JSON.parse(Buffer.concat(parts).toString('utf8')); } catch (e) {}
          if (res.statusCode !== 200) { const e = new Error('http ' + res.statusCode); e.status = res.statusCode; return reject(e); }
          const t = j && j.choices && j.choices[0] && j.choices[0].message && j.choices[0].message.content;
          if (typeof t !== 'string' || !t.trim()) return reject(new Error('empty answer'));
          resolve(t.trim());
        });
      });
      const timer = setTimeout(() => r.destroy(new Error('timeout')), 60000);
      r.on('close', () => clearTimeout(timer));
      r.on('error', reject);
      r.end(body);
    });
  }
  const botWhy = (e) => e.status === 401 || e.status === 403 ? 'API key ভুল বা অনুমতি নেই' : e.status === 404 ? 'model বা ঠিকানা ভুল'
    : e.status === 429 ? 'API এর সীমা শেষ, পরে চেষ্টা করুন' : e.status ? 'সার্ভিস সমস্যা (' + e.status + ')' : 'ইন্টারনেট বা সার্ভিসে যোগাযোগ হচ্ছে না';
  function botSay(to, text) { addMsg({ from: BOT, to, type: 'text', text: clean(text, 4000) || '…' }); }
  // ---- Helper as a personal agent: short commands written to Helper are carried out on the phones ("flash on", "cctv flash off",
  // "cctv front camera", "ফোন খুঁজে দাও" ...). Plain word rules run first (no AI / key needed); if they do not match, the AI may
  // answer with one [[CMD {json}]] line (owner only). Only the owner can run any of it. Every action is checked here, never trusted.
  const phoneQ = [];                                      // commands for the app on THIS (server) phone, handed out by /tel/cam/wake
  const phoneState = { torch: false, err: '', at: 0 };    // what that app reported back
  const ONW = /(^|[^a-z])(on|chalu|jalao|jalo|jolao|start|enable)([^a-z]|$)|(^|\s)অন(\s|$)|চালু|জ্বালা|জ্বাল|জালা|খোল|বাজাও|খুঁজ|khuj/;
  const OFFW = /(^|[^a-z])(off|bondho|bondo|nibhao|nivao|stop|disable|band)([^a-z]|$)|(^|\s)অফ(\s|$)|বন্ধ|নিভা|নিভি|থামা/;
  const CCTVW = /cctv|cc ?cam|সিসি|ক্যামেরা|camera|(^|[^a-z])cam([^a-z]|$)/;
  const FLASHW = /flash|torch|light|ফ্ল্যাশ|ফ্লাশ|ফ্লেশ|টর্চ|লাইট/;
  const TOG = [                                            // [config key, words, name]; order matters (first match wins)
    ['motionTorch', /(motion|মোশন).*(flash|torch|light|লাইট|ফ্ল্যাশ|ফ্লাশ|টর্চ)|(flash|torch|light|লাইট|ফ্ল্যাশ|ফ্লাশ|টর্চ).*(motion|মোশন)/, 'মোশনে অটো লাইট'],
    ['voice', /voice|ভয়েস|ঘোষণা|সতর্কবাণী|warn(ing)? ?speak/, 'সার্ভার ফোনের বাংলা ভয়েস সতর্কবাণী'],
    ['stranger', /stranger|অচেনা/, 'অচেনা মানুষ এলার্ট'],
    ['lineCross', /line ?cross|লাইন/, 'লাইন পার হওয়ার এলার্ট'],
    ['loiter', /loiter|ঘোরাঘুরি|ঘুরঘুর/, 'ঘোরাঘুরির এলার্ট'],
    ['objAnimal', /animal|পশু|কুকুর|বিড়াল/, 'পশুর এলার্ট'],
    ['objVehicle', /vehicle|গাড়ি|গাড়ী/, 'গাড়ির এলার্ট'],
    ['objBag', /(^|[^a-z])bag([^a-z]|$)|ব্যাগ/, 'ফেলে যাওয়া ব্যাগের এলার্ট'],
    ['rec', /record|রেকর্ড/, 'রেকর্ডিং'],
    ['intercom', /intercom|talk|কথা বল|মাইক/, 'ইন্টারকম (কথা বলা)'],
    ['offlineWork', /offline|অফলাইন/, 'অফলাইন ওয়ার্ক'],
    ['motion', /motion|মোশন|alert|এলার্ট|অ্যালার্ট/, 'মোশন এলার্ট'],
  ];
  const AGENT_HELP = 'আমি এই কমান্ডগুলো চালাতে পারি (শুধু মালিকের জন্য):\n'
    + '• flash on / flash off — এই সার্ভার ফোনের ফ্ল্যাশ\n• cctv flash on / off — CCTV ক্যামেরার ফ্ল্যাশ\n'
    + '• cctv chalu / bondho — CCTV ক্যামেরা চালু বা বন্ধ\n• cctv front camera / back camera\n• cctv quality low / mid / high\n'
    + '• cctv motion / recording / stranger / animal / vehicle / bag on-off\n• cctv status — CCTV এর অবস্থা\n• ফোন খুঁজে দাও / phone ring stop — সার্ভার ফোন বাজবে';
  function agentParse(raw) {                               // text -> action object, or null when it is no command
    const t = String(raw || '').toLowerCase().trim();
    if (!t || t.length > 100) return null;
    if (/^(help|commands?|কমান্ড|কমান্ড লিস্ট|কমান্ডগুলো)$/.test(t)) return { t: 'help' };
    const cctv = CCTVW.test(t), flash = FLASHW.test(t);
    if (cctv && /status|স্ট্যাটাস|অবস্থা/.test(t)) return { t: 'status' };
    if (/\?|কিনা|নাকি|কি না/.test(t)) return null;          // a question, not an order
    const on = ONW.test(t), off = OFFW.test(t);
    if (/(phone|ফোন|mobile|মোবাইল).*(ring|বাজা|খুঁজ|khuj|find)|(ring|find|খুঁজ|খুজ|khuj|বাজা).*(phone|ফোন|মোবাইল)/.test(t) && !cctv)
      return { t: 'ring', on: !(off && !on) };
    if (cctv && /front|সামনে|selfie|সেলফি/.test(t)) return { t: 'side', side: 'front' };
    if (cctv && /(^|[^a-z])(back|rear)([^a-z]|$)|পেছন|পিছ/.test(t)) return { t: 'side', side: 'back' };
    if (cctv && /quality|কোয়ালিটি/.test(t)) {
      const q = /high|বেশি|হাই|hd/.test(t) ? 'high' : /low|কম|লো/.test(t) ? 'low' : /mid|medium|মাঝারি/.test(t) ? 'mid' : '';
      return q ? { t: 'quality', q } : null;
    }
    if (on === off) return null;                            // neither (or both): leave it to the AI chat
    if (cctv) { for (const g of TOG) if (g[1].test(t)) return { t: 'toggle', k: g[0], on }; }
    if (flash) return { t: 'torch', target: cctv ? 'cctv' : 'phone', on };
    if (cctv) return { t: 'cam', on };
    return null;
  }
  function agentRun(who, a) {                               // action object -> reply text. All checks are here (the AI's JSON is untrusted)
    if (!a || typeof a !== 'object') return '⚠ কমান্ডটা বুঝতে পারিনি।';
    if (a.t === 'help') return isOwner(who) ? AGENT_HELP : 'কমান্ড শুধু মালিক চালাতে পারেন। আমাকে সাধারণ প্রশ্ন করতে পারেন।';
    if (!isOwner(who)) return '🔒 এই কমান্ড শুধু মালিক চালাতে পারেন।';
    const kind = rtcOn() ? 'rtc' : camOn() ? 'jpeg' : '';
    const live = () => 'CCTV ক্যামেরা এখন চালু নেই। আগে "cctv chalu" লিখুন।';
    if (a.t === 'status') {
      return 'CCTV: ' + (kind ? 'চালু (' + (kind === 'rtc' ? 'WebRTC' : 'JPEG') + ', ' + ((kind === 'rtc' ? rtc.side : cam.side) === 'front' ? 'সামনের' : 'পেছনের') + ' ক্যামেরা)' : camCfg.camOn === false ? 'থামানো আছে' : 'বন্ধ')
        + '\nফ্ল্যাশ: ' + (camState.torch ? 'জ্বলছে' : 'নেভানো') + ' · কোয়ালিটি: ' + camCfg.quality
        + '\nমোশন এলার্ট: ' + (camCfg.motion ? 'চালু' : 'বন্ধ') + ' · রেকর্ডিং: ' + (camCfg.rec ? 'চালু' : 'বন্ধ');
    }
    if (a.t === 'torch') {
      if (typeof a.on !== 'boolean') return '⚠ চালু না বন্ধ, বুঝতে পারিনি।';
      if (a.target === 'cctv') {
        if (!kind) return a.on ? live() : 'CCTV ক্যামেরা বন্ধই আছে, ফ্ল্যাশও নেভানো।';
        camCfg.torch = a.on; cfgChanged();
        if (a.on) setTimeout(() => { if (camState.torchOk === false) botSay(who, '⚠ ক্যামেরার ফ্ল্যাশ জ্বলেনি। সম্ভবত সামনের ক্যামেরা চলছে (তাতে ফ্ল্যাশ নেই)। "cctv back camera" লিখে দেখুন।'); }, 3500);
        return 'CCTV ক্যামেরার ফ্ল্যাশ ' + (a.on ? 'চালু' : 'বন্ধ') + ' করলাম 🔦';
      }
      if (a.target !== 'phone') return '⚠ কোন ফোনের ফ্ল্যাশ, বুঝতে পারিনি।';
      return phoneDo(who, { c: 'torch', on: a.on }, a.on ? '🔦 সার্ভার ফোনের ফ্ল্যাশ চালু করলাম।' : 'সার্ভার ফোনের ফ্ল্যাশ বন্ধ করলাম।');
    }
    if (a.t === 'ring') {
      if (typeof a.on !== 'boolean') return '⚠ বুঝতে পারিনি।';
      return phoneDo(who, { c: 'ring', on: a.on }, a.on ? '🔔 সার্ভার ফোন বাজাচ্ছি (১ মিনিট, বন্ধ করতে "phone ring stop")।' : 'ফোনের বাজানো বন্ধ করলাম।');
    }
    if (a.t === 'side') {
      if (a.side !== 'front' && a.side !== 'back') return '⚠ সামনে না পেছনে?';
      if (!kind) return live();
      camCfg.side = a.side; cfgChanged();
      return 'CCTV ' + (a.side === 'front' ? 'সামনের' : 'পেছনের') + ' ক্যামেরায় বদলালাম 📷';
    }
    if (a.t === 'quality') {
      if (['low', 'mid', 'high'].indexOf(a.q) < 0) return '⚠ কোয়ালিটি বুঝতে পারিনি।';
      camCfg.quality = a.q; cfgChanged();
      return 'CCTV কোয়ালিটি ' + a.q + ' করলাম।';
    }
    if (a.t === 'cam') {
      if (typeof a.on !== 'boolean') return '⚠ চালু না বন্ধ, বুঝতে পারিনি।';
      if (a.on) {
        camReq.at = Date.now(); camReq.front = camCfg.side === 'front'; camReq.rtc = camCfg.mode !== 'jpeg' && !camCfg.batterySafe; camState.startErr = '';
        camCfg.camOn = true; cfgChanged();
        return 'CCTV ক্যামেরা চালুর অনুরোধ পাঠালাম 📷 (ফোনে কয়েক সেকেন্ড লাগতে পারে)।';
      }
      camCfg.camOn = false; cfgChanged();
      return 'CCTV ক্যামেরা থামালাম।';
    }
    if (a.t === 'toggle') {
      const g = TOG.find((x) => x[0] === a.k);
      if (!g || typeof a.on !== 'boolean') return '⚠ কমান্ডটা বুঝতে পারিনি।';
      camCfg[g[0]] = a.on; cfgChanged();
      return g[2] + ' ' + (a.on ? 'চালু' : 'বন্ধ') + ' করলাম ✅';
    }
    return '⚠ কমান্ডটা বুঝতে পারিনি।';
  }
  function phoneDo(who, cmd, okText) {                      // queue a command for the app on this phone, then confirm what really happened
    const sentAt = Date.now();
    phoneQ.push(Object.assign({ at: sentAt }, cmd));
    if (phoneQ.length > 10) phoneQ.shift();
    phoneState.err = '';
    setTimeout(() => {
      if (phoneState.at < sentAt) botSay(who, '⚠ ফোনের অ্যাপ সাড়া দেয়নি। অ্যাপ/সার্ভার চালু আছে কিনা দেখুন।');
      else if (phoneState.err) botSay(who, '⚠ ' + (phoneState.err === 'camera_in_use' ? 'ক্যামেরা এখন CCTV এ ব্যস্ত, তাই ফোনের ফ্ল্যাশ জ্বলল না। "cctv flash on" ব্যবহার করুন।' : phoneState.err === 'no_flash' ? 'এই ফোনে ফ্ল্যাশ পাইনি।' : 'ফোনে কমান্ড চালানো গেল না (' + phoneState.err + ')।'));
    }, 3500);
    return okText;
  }
  function agentTry(who, raw) {                             // 'who' wrote 'raw' to Helper; a reply text when it was a command, else null
    const a = agentParse(raw);
    return a ? agentRun(who, a) : null;
  }
  const AGENT_AI = ' The owner can also ask you to operate the phone or CCTV. When the request is such an order and is not a plain question, answer with ONLY one line [[CMD {json}]] and nothing else, json being one of: '
    + '{"t":"torch","target":"phone","on":true} (flashlight of the server phone; target "cctv" = the CCTV camera light), {"t":"side","side":"front"} (or "back"), {"t":"cam","on":true} (CCTV camera on/off), '
    + '{"t":"ring","on":true} (make the server phone ring so it can be found), {"t":"quality","q":"low"} (low/mid/high), {"t":"status"}. Otherwise answer normally.';

  function botAnswer(who) {
    if (botBusy.has(who) || !user(BOT)) return;                    // newer messages are picked up when the running answer ends
    const chat = db.msgs.filter((m) => !m.del && (m.from === who && m.to === BOT || m.from === BOT && m.to === who));
    const last = chat[chat.length - 1];
    if (!last || last.from !== who) return;
    chat.forEach((m) => { if (m.from === who && m.read.indexOf(BOT) < 0) { m.dl.push(BOT); m.read.push(BOT); touch(m); } });
    if (!botCfg.on) return botSay(who, 'Helper এখন বন্ধ আছে।');
    const ag = last.text ? agentTry(who, last.text) : null;          // a device command: no AI and no key needed
    if (ag) return botSay(who, ag);
    if (!ready()) return botSay(who, 'Helper এখনো চালু হয়নি। মালিককে মেনু → "🤖 Helper সেটিং" থেকে API key দিতে বলুন।');
    if (!last.text) return botSay(who, 'আমি এখন শুধু লেখা পড়তে পারি। লিখে পাঠান।');
    const now = Date.now(), used = (botUsed.get(who) || []).filter((t) => now - t < 600000);
    if (used.length >= 20) return botSay(who, 'অনেক প্রশ্ন হয়ে গেছে। কয়েক মিনিট পরে আবার লিখুন।');
    used.push(now); botUsed.set(who, used);
    const messages = [{ role: 'system', content: 'You are Helper, a friendly assistant inside a private chat app. Answer in the language the person writes (Bangla by default). Keep answers short and clear, in plain text without markdown.' + (isOwner(who) ? AGENT_AI : '') }]
      .concat(chat.filter((m) => m.text).slice(-12).map((m) => ({ role: m.from === BOT ? 'assistant' : 'user', content: m.text })));
    botBusy.add(who);
    const typingOn = () => { typing.set(who + '|' + BOT, Date.now()); db.rev++; wake([who]); };
    typingOn();
    const tick = setInterval(typingOn, 3000);
    const done = (text) => {
      clearInterval(tick); botBusy.delete(who); typing.delete(who + '|' + BOT);
      const newer = db.msgs.some((m) => m.from === who && m.to === BOT && !m.del && m.read.indexOf(BOT) < 0);
      const cm = /\[\[CMD\s*(\{[^\]]*\})\s*\]\]/.exec(String(text || ''));
      if (cm) { let a = null; try { a = JSON.parse(cm[1]); } catch (e) {} text = agentRun(who, a); }
      botSay(who, text);
      if (newer) botAnswer2(who);
    };
    askAI(botCfg, messages).then(done, (e) => { console.log('helper: ' + e.message); done('⚠ উত্তর দিতে পারলাম না: ' + botWhy(e)); });
  }
  // a message that arrived while the last answer was being made: put it after that answer and answer it too
  function botAnswer2(who) {
    const m = db.msgs.filter((x) => x.from === who && x.to === BOT && !x.del && x.read.indexOf(BOT) < 0).pop();
    if (!m) return;
    db.msgs.splice(db.msgs.indexOf(m), 1); db.msgs.push(m);
    botAnswer(who);
  }
  const botInfo = () => ({ on: botCfg.on, base: botCfg.base, model: botCfg.model, hasKey: !!botCfg.key });
  function botSet(res, me, d, req) {
    if (!isOwner(me, req)) return fail(res, 403, 'owner only');
    const base = clean(d.base, 200).replace(/\/+$/, ''), model = clean(d.model, 80), key = clean(d.key, 400);
    if (!/^https:\/\/[^\s]+$/.test(base) && !/^http:\/\/127\.0\.0\.1[:\/]/.test(base)) return fail(res, 400, 'url');
    if (!model) return fail(res, 400, 'model');
    if (base !== botCfg.base && !key) botCfg.key = '';             // a saved key is never sent to another service
    Object.assign(botCfg, { base, model, on: d.on !== false });
    if (key) botCfg.key = key;
    try { fs.writeFileSync(BOT_FILE, JSON.stringify(botCfg), { mode: 0o600 }); } catch (e) { return fail(res, 500, 'disk'); }
    if (!ready() || !botCfg.on) return json(res, 200, Object.assign(botInfo(), { test: '' }));
    askAI(botCfg, [{ role: 'user', content: 'Say OK' }]).then(() => json(res, 200, Object.assign(botInfo(), { test: 'ok' })),
      (e) => json(res, 200, Object.assign(botInfo(), { test: botWhy(e) })));
  }
  setImmediate(ensureBot);

  function purgeStories() {
    const old = db.stories.filter((s) => Date.now() - s.ts > DAY);
    if (!old.length) return;
    db.stories = db.stories.filter((s) => Date.now() - s.ts <= DAY);
    old.forEach((s) => dropFile(s.file));
    changed();
  }
  setInterval(purgeStories, 60000).unref();

  function snapshot(me, since, sigAfter, dev) {
    const full = since <= 0 || since > db.rev;
    const now = Date.now();
    const msgs = db.msgs.filter((m) => (full || m.rev > since) && canSee(m, me));
    const users = Object.keys(db.users).map((n) => {
      const u = db.users[n];
      const hide = u.hideSeen && n !== me;
      return { num: n, name: u.name, on: n === BOT || !hide && now - (lastPoll.get(n) || 0) < 35000, seen: hide ? 0 : u.seen || 0 };
    });
    const groups = Object.keys(db.groups).map((k) => db.groups[k]).filter((g) => inGroup(g, me))
      .map((g) => ({ id: g.id, name: g.name, admin: g.admin, members: g.id === MAIN ? Object.keys(db.users) : g.members }));
    const stories = db.stories.filter((s) => now - s.ts <= DAY).map((s) => {
      const o = Object.assign({}, s);
      if (s.from !== me) o.views = []; return o;
    });
    const ty = [];
    typing.forEach((t, k) => {
      if (now - t > 5000) { typing.delete(k); return; }
      const [to, from] = k.split('|');
      if (from === me) return;
      if (to === me) ty.push({ chat: from, from });
      else if (isGroup(to) && inGroup(group(to), me)) ty.push({ chat: to, from });
    });
    const sig = (signals.get(me) || []).filter((s) => s.seq > sigAfter && now - s.ts < 60000 && (!s.toDev || s.toDev === dev));
    return { epoch: db.epoch, rev: db.rev, full, now, msgs, users, groups, stories, typing: ty,
      signals: sig, ice: iceList(), maxFile: opt.maxFile, maxLocal: opt.maxLocal, drive: !!opt.drive, realDrive: !!opt.realDrive, mode: opt.mode ? opt.mode() : 'drive' };
  }

  // ---- HTTP -----------------------------------------------------------------
  function json(res, code, obj) {
    if (res.headersSent || res.destroyed) return;
    res.writeHead(code, { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store' });
    res.end(JSON.stringify(obj));
  }
  const fail = (res, code, error) => json(res, code, { error });

  function readJson(req, res, cb) {
    let size = 0; const parts = [];
    req.on('data', (c) => { size += c.length; if (size > 200000) req.destroy(); else parts.push(c); });
    req.on('end', () => {
      let d;
      try { d = JSON.parse(Buffer.concat(parts).toString('utf8') || '{}'); } catch (e) { return fail(res, 400, 'bad json'); }
      if (!d || typeof d !== 'object') return fail(res, 400, 'bad json');
      try { cb(d); } catch (e) { console.log('tel: ' + e.stack); fail(res, 500, 'server error'); }
    });
  }

  function auth(req) {
    const t = String(req.headers.authorization || '').replace(/^Bearer\s+/i, '');
    const num = t.split(':')[0];
    const u = user(num);
    return u && u.tokens.indexOf(sha(t)) >= 0 ? num : '';
  }

  function login(req, res, d) {
    const num = normNum(d.number);
    const pin = String(d.pin || '');
    if (!num) return fail(res, 400, 'number');
    if (pin.length < 4 || pin.length > 64) return fail(res, 400, 'pin');
    const now = Date.now();
    const f = fails.get(num);
    if (f && f.until > now) return fail(res, 429, 'wait');
    let u = user(num);
    if (u) {
      const h = crypto.scryptSync(pin, u.salt, 32);
      if (!crypto.timingSafeEqual(h, Buffer.from(u.hash, 'hex'))) {
        const n = ((f && f.n) || 0) + 1;
        fails.set(num, { n: n >= 5 ? 0 : n, until: n >= 5 ? now + 5 * 60000 : 0 });
        return fail(res, 403, 'wrong pin');
      }
    } else {
      const ip = opt.clientIp(req);
      const list = (regs.get(ip) || []).filter((t) => now - t < 3600000);
      if (list.length >= 20) return fail(res, 429, 'wait');
      list.push(now); regs.set(ip, list);
      const salt = crypto.randomBytes(16).toString('hex');
      u = db.users[num] = { name: '', salt, hash: crypto.scryptSync(pin, salt, 32).toString('hex'), tokens: [], createdAt: now, seen: now };
    }
    fails.delete(num);
    const name = clean(d.name, 30);
    if (name) u.name = name;
    ensureBot();
    const token = num + ':' + crypto.randomBytes(24).toString('hex');
    u.tokens.push(sha(token));
    if (u.tokens.length > 10) u.tokens.shift();
    syncCctv(true);
    changed();
    json(res, 200, { token, num, name: u.name });
  }

  /* a long name is shortened in the middle part: the extension (.mp4, .pdf ...) always stays */
  function safeName(n) {
    const s = String(n || 'file').replace(/[\\/\x00-\x1f]/g, '_').trim() || 'file';
    if (s.length <= 100) return s;
    const m = /\.[A-Za-z0-9]{1,8}$/.exec(s), ext = m ? m[0] : '';
    return s.slice(0, 100 - ext.length).trim() + ext;
  }

  function upload(req, res, me, q) {
    // the same upload sent again (the answer got lost on a weak link): do not post it twice
    const cid = clean(q.get('cid'), 40);
    if (cid && q.get('story') !== '1') {
      const old = db.msgs.find((x) => x.cid === cid && x.from === me);
      if (old) { req.resume(); return json(res, 200, { ok: true, id: old.id }); }
    }
    const chunked = q.get('total') != null;          // new clients send the file in small resumable pieces
    const now = Date.now();
    if (!chunked) {
      if (now - (lastUpload.get(me) || 0) < 800) { res.writeHead(429, { Connection: 'close' }); return res.end(); }
      lastUpload.set(me, now);
    }
    const story = q.get('story') === '1';
    const to = story ? '' : target(me, q.get('to'));
    if (!story && !to) { res.writeHead(400, { Connection: 'close' }); return res.end(); }
    const fname = safeName(q.get('fname'));
    const onFile = (file) => {
      let type = file.image ? 'image' : opt.kindOf(file);
      if (q.get('kind') === 'audio' && !file.image) type = 'audio';      // voice notes are .webm / .mp4
      delete file.image;
      if (story) {
        if (type !== 'image' && type !== 'video') { opt.removeFile(file.stored); return fail(res, 400, 'photo or video only'); }
        addStory(me, { type, file, text: clean(q.get('caption'), 300) });
        setImmediate(pump);
        return json(res, 200, { ok: true });
      }
      const m = { from: me, to, type, text: clean(q.get('caption'), 1000), file };
      if (cid) m.cid = cid;
      const dur = parseInt(q.get('dur'), 10);
      if (dur > 0) m.dur = Math.min(dur, DAY);
      reply(m, { rt: q.get('rt'), rn: q.get('rn') });
      addMsg(m);
      json(res, 200, { ok: true, id: m.id });
      setImmediate(pump);
    };
    if (chunked) return chunk(req, res, me, q, cid, fname, onFile);
    opt.receive(req, res, fname, onFile);
  }

  // ---- resumable upload: the file arrives in pieces (POST ...&off=N&total=T), each piece is a small request,
  // so a stalled or dropped connection only repeats one piece. GET /tel/upload-status?cid= tells where to continue.
  const CHUNK_MAX = 8 * 1024 * 1024;
  const finished = new Map();                      // me:cid -> time; a lost final answer can be repeated
  const partPath = (me, cid) => path.join(UPLOAD_DIR, 'up_' + sha(me + ':' + cid).slice(0, 24) + '.chunks');
  const partSize = (p) => { try { return fs.statSync(p).size; } catch (e) { return 0; } };
  const countParts = () => { try { return fs.readdirSync(UPLOAD_DIR).filter((f) => /^up_[a-f0-9]{24}\.chunks$/.test(f)).length; } catch (e) { return 0; } };

  function uploadStatus(res, me, cid) {
    const key = me + ':' + cid;
    if (finished.has(key) || db.msgs.some((x) => x.cid === cid && x.from === me)) return json(res, 200, { done: true });
    json(res, 200, { size: partSize(partPath(me, cid)) });
  }

  function chunk(req, res, me, q, cid, fname, onFile) {
    const bad = (code, msg) => { req.resume(); fail(res, code, msg); };
    if (!/^[A-Za-z0-9_-]{6,40}$/.test(cid || '')) return bad(400, 'cid');
    const total = parseInt(q.get('total'), 10), off = parseInt(q.get('off'), 10);
    if (!(total > 0) || total > (opt.maxLocal || opt.maxFile) || !(off >= 0) || off > total) return bad(400, 'range');
    const key = me + ':' + cid;
    if (finished.has(key)) { req.resume(); return json(res, 200, { ok: true, done: true }); }
    const part = partPath(me, cid), cur = partSize(part);
    if (off !== cur) { req.resume(); return json(res, 409, { size: cur }); }      // not where the server is: continue from there
    if (!cur && countParts() >= 30) return bad(429, 'busy');

    const pieces = []; let got = 0, dead = false;
    req.on('data', (c) => {
      if (dead) return;
      got += c.length;
      if (got > CHUNK_MAX || off + got > total) { dead = true; fail(res, 413, 'piece'); req.destroy(); return; }
      pieces.push(c);
    });
    // a piece that was cut off on a weak link is not thrown away: the bytes that arrived are kept, the sender goes on from there
    const keep = () => {
      if (dead) return;
      dead = true;
      if (!got || off + got >= total || partSize(part) !== cur) return;
      try { fs.appendFileSync(part, Buffer.concat(pieces)); } catch (e) { try { fs.truncateSync(part, cur); } catch (x) {} }
    };
    req.on('aborted', keep);
    req.on('error', keep);
    req.on('end', () => {
      if (dead) return;
      if (!got) return fail(res, 400, 'empty');
      if (partSize(part) !== cur) return json(res, 409, { size: partSize(part) });      // an older copy of this piece got there first
      try { fs.appendFileSync(part, Buffer.concat(pieces)); }
      catch (e) { try { fs.truncateSync(part, cur); } catch (x) {} return fail(res, 500, 'disk'); }
      const size = cur + got;
      if (size < total) return json(res, 200, { size });
      finished.set(key, Date.now());
      res.on('finish', () => { if (res.statusCode !== 200) finished.delete(key); });
      opt.finish(part, fname, total, (file) => {
        if (!file) { finished.delete(key); return fail(res, 500, 'store'); }
        try { onFile(file); }
        catch (e) { console.log('upload callback: ' + (e && e.stack || e)); finished.delete(key); fail(res, 500, 'store'); }
      });
    });
  }

  // ---- direct-to-Drive upload (videos / files): this phone only hands out the Drive upload session (POST /tel/drive-init)
  // and records the message when the sender reports the file is complete (POST /tel/drive-done). The bytes go sender -> Google.
  const directs = new Map();                      // me:cid -> { to, fname, size, kind, dur, rt, rn, caption, url, ts }
  function driveInit(req, res, me, d) {
    if (!opt.drive || !opt.drive.session) return fail(res, 404, 'no drive');
    const cid = clean(d.cid, 40);
    if (!/^[A-Za-z0-9_-]{6,40}$/.test(cid)) return fail(res, 400, 'cid');
    if (db.msgs.some((x) => x.cid === cid && x.from === me)) return json(res, 200, { done: true });
    const size = parseInt(d.size, 10);
    if (!(size > 0) || size > opt.maxFile) return fail(res, 413, 'size');
    const md = opt.mode ? opt.mode() : 'drive';
    if (md === 'server' || md === 'cloud' || (md === 'fast' && size <= opt.maxLocal)) return fail(res, 404, 'no direct');     // this mode sends it through the phone
    const to = target(me, d.to);
    if (!to) return fail(res, 400, 'to');
    const key = me + ':' + cid;
    const old = directs.get(key);
    if (old && old.url && !d.fresh && old.size === size) return json(res, 200, { url: old.url });
    const fname = safeName(d.fname);
    const origin = String(req.headers.origin || d.origin || '');
    opt.drive.session(fname, size, origin).then((url) => {
      directs.set(key, { to, fname, size, kind: clean(d.kind, 10), dur: parseInt(d.dur, 10) || 0, rt: d.rt, rn: d.rn,
        caption: clean(d.caption, 1000), url, ts: Date.now() });
      json(res, 200, { url, isNew: true });       // brand-new session: the client can start sending at once (no status question)
    }).catch((e) => { console.log('drive-init: ' + e.message); fail(res, 502, 'drive'); });
  }
  function driveDone(req, res, me, d) {
    const cid = clean(d.cid, 40), id = clean(d.id, 120);
    if (db.msgs.some((x) => x.cid === cid && x.from === me)) return json(res, 200, { ok: true, done: true });
    const p = directs.get(me + ':' + cid);
    if (!p || !/^[A-Za-z0-9_-]{10,120}$/.test(id)) return fail(res, 400, 'unknown upload');
    if (p.busy) return fail(res, 429, 'busy');
    p.busy = true;
    // photos stay private on the storage (read only through this app's token); other files are opened by link
    const isImg = p.kind === 'image' || /\.(jpe?g|png|webp|gif|heic|heif|bmp)$/i.test(p.fname);
    opt.drive.finalize(id, p.fname, p.size, !isImg).then(() => {
      if (db.msgs.some((x) => x.cid === cid && x.from === me)) return json(res, 200, { ok: true, done: true });
      const file = { driveId: id, name: p.fname, size: p.size };
      let type = opt.kindOf(file);
      if (p.kind === 'audio') type = 'audio';
      if (isImg && p.kind !== 'audio') type = 'image';
      const m = { from: me, to: p.to, type, text: p.caption, file, cid };
      if (p.dur > 0) m.dur = Math.min(p.dur, DAY);
      reply(m, { rt: p.rt, rn: p.rn });
      addMsg(m);
      directs.delete(me + ':' + cid);
      json(res, 200, { ok: true, id: m.id });
    }).catch((e) => { p.busy = false; console.log('drive-done: ' + e.message); fail(res, 502, 'drive'); });
  }
  setInterval(() => { const now = Date.now(); for (const [k, v] of directs) if (now - v.ts > 6 * 86400000) directs.delete(k); }, 3600000).unref();

  // forget stale half-finished uploads (24 h) and old "finished" marks (15 min)
  setInterval(() => {
    const now = Date.now();
    for (const [k, t] of finished) if (now - t > 900000) finished.delete(k);
    try {
      fs.readdirSync(UPLOAD_DIR).filter((f) => /^up_[a-f0-9]{24}\.chunks$/.test(f)).forEach((f) => {
        const p = path.join(UPLOAD_DIR, f);
        try { if (now - fs.statSync(p).mtimeMs > 86400000) fs.unlinkSync(p); } catch (e) {}
      });
    } catch (e) {}
  }, 600000).unref();

  function reply(m, d) {
    const rt = clean(d.rt, 120);
    if (rt) { m.rt = rt; m.rn = clean(d.rn, 40); }
  }

  function addStory(me, s) {
    Object.assign(s, { id: newId(), from: me, ts: Date.now(), views: [] });
    db.stories.push(s);
    const mine = db.stories.filter((x) => x.from === me);
    if (mine.length > 30) { db.stories.splice(db.stories.indexOf(mine[0]), 1); dropFile(mine[0].file); }
    changed();
  }

  const actions = {
    send(me, d, res) {
      const to = target(me, d.to);
      if (!to) return fail(res, 400, 'to');
      if (d.fwd) {                                  // forward: reuse the stored file
        const s = findMsg(String(d.fwd));
        if (!s || s.del || s.type === 'call' || !canSee(s, me)) return fail(res, 404, 'gone');
        const m = { from: me, to, type: s.type, text: s.text, fw: true };
        if (s.file) m.file = Object.assign({}, s.file);
        if (s.dur) m.dur = s.dur;
        return json(res, 200, { ok: true, id: addMsg(m).id });
      }
      const cid = clean(d.cid, 40);                 // retried request: do not post twice
      if (cid) { const old = db.msgs.find((x) => x.cid === cid && x.from === me); if (old) return json(res, 200, { ok: true, id: old.id }); }
      let m;
      if (d.type === 'call') {
        if (isGroup(to)) return fail(res, 400, 'no group calls');
        const room = clean(d.room, 60);
        if (!room) return fail(res, 400, 'room');
        m = { from: me, to, type: 'call', text: d.text === 'video' ? 'video' : 'voice', room, ans: 0 };
      } else {
        const text = clean(d.text, 4000);
        if (!text) return fail(res, 400, 'empty');
        m = { from: me, to, type: 'text', text };
        reply(m, d);
      }
      if (cid) m.cid = cid;
      json(res, 200, { ok: true, id: addMsg(m).id });
    },
    ack(me, d, res) {
      (Array.isArray(d.ids) ? d.ids.slice(0, 500) : []).forEach((id) => {
        const m = findMsg(String(id));
        if (!m || m.from === me || !canSee(m, me)) return;
        let changed = false;
        if (m.dl.indexOf(me) < 0) { m.dl.push(me); changed = true; }
        if (d.read && m.read.indexOf(me) < 0) { m.read.push(me); changed = true; }
        if (changed) touch(m);
      });
      json(res, 200, { ok: true });
    },
    react(me, d, res) {
      const m = findMsg(String(d.id));
      if (!m || m.del || !canSee(m, me)) return fail(res, 404, 'gone');
      const e = clean(d.emoji, 8);
      if (e) m.reacts[me] = e; else delete m.reacts[me];
      touch(m); json(res, 200, { ok: true });
    },
    delete(me, d, res) {
      const m = findMsg(String(d.id));
      if (!m || m.from !== me) return fail(res, 404, 'gone');
      const f = m.file;
      Object.assign(m, { del: true, text: '', reacts: {} });
      delete m.file; delete m.rt; delete m.rn;
      dropFile(f);
      opt.unindex(m.id);
      touch(m); json(res, 200, { ok: true });
    },
    call(me, d, res) {                              // 1 accepted, 2 declined (receiver), 3 no answer (caller)
      const m = findMsg(String(d.id));
      if (!m || m.type !== 'call' || !canSee(m, me)) return fail(res, 404, 'gone');
      const a = +d.ans;
      const allowed = m.to === me ? a === 1 || a === 2 : a === 3;
      if (!allowed || m.ans !== 0) return json(res, 200, { ok: false, ans: m.ans });
      m.ans = a; if (a === 1) m.dev = clean(d.dev, 40);
      touch(m); json(res, 200, { ok: true, ans: a });
    },
    signal(me, d, res) {
      const to = normNum(d.to);
      if (!user(to) || to === me) return fail(res, 404, 'user');
      const kind = clean(d.kind, 12);
      if (['ready', 'offer', 'answer', 'ice', 'bye'].indexOf(kind) < 0) return fail(res, 400, 'kind');
      const q = (signals.get(to) || []).filter((s) => Date.now() - s.ts < 60000).slice(-199);
      q.push({ seq: ++sigSeq, from: me, room: clean(d.room, 60), kind, data: d.data || null,
        dev: clean(d.dev, 40), toDev: clean(d.toDev, 40), ts: Date.now() });
      signals.set(to, q);
      wake([to]); json(res, 200, { ok: true });
    },
    typing(me, d, res) {
      const to = target(me, d.to);
      if (to) { typing.set(to + '|' + me, Date.now()); db.rev++; wake(isGroup(to) ? audience({ from: me, to }) : [to]); }
      json(res, 200, { ok: true });
    },
    profile(me, d, res) {
      const u = user(me);
      if (typeof d.name === 'string') u.name = clean(d.name, 30);
      if (typeof d.hideSeen === 'boolean') u.hideSeen = d.hideSeen;
      changed(); json(res, 200, { ok: true, name: u.name, hideSeen: !!u.hideSeen });
    },
    group(me, d, res) {
      const members = (Array.isArray(d.members) ? d.members : []).map(normNum).filter((n) => user(n));
      if (d.op === 'create') {
        const name = clean(d.name, 40);
        if (!name) return fail(res, 400, 'name');
        const id = 'g_' + newId();
        db.groups[id] = { id, name, members: Array.from(new Set([me].concat(members))), admin: me, createdAt: Date.now() };
        changed();
        return json(res, 200, { ok: true, id });
      }
      const g = group(String(d.id));
      if (!g || g.id === MAIN || !inGroup(g, me)) return fail(res, 404, 'group');
      if (g.id === CCTV) return fail(res, 403, 'controllers only');      // members = the controller numbers of the Server page
      if (d.op === 'rename') {
        const name = clean(d.name, 40);
        if (!name) return fail(res, 400, 'name');
        g.name = name;
      } else if (d.op === 'add') {
        g.members = Array.from(new Set(g.members.concat(members)));
        db.msgs.forEach((m) => { if (m.to === g.id) m.rev = ++db.rev; });       // new people get the history
      } else if (d.op === 'leave') {
        g.members = g.members.filter((n) => n !== me);
        if (g.admin === me) g.admin = g.members[0] || '';
        if (!g.members.length) {
          const gone = db.msgs.filter((m) => m.to === g.id);
          db.msgs = db.msgs.filter((m) => m.to !== g.id);
          delete db.groups[g.id];
          gone.forEach((m) => { dropFile(m.file); opt.unindex(m.id); });
        }
      } else return fail(res, 400, 'op');
      changed(); json(res, 200, { ok: true });
    },
    story(me, d, res) {
      if (d.op === 'view') {
        const s = db.stories.find((x) => x.id === d.id);
        if (s && s.from !== me && s.views.indexOf(me) < 0) { s.views.push(me); db.rev++; save(); wake([s.from]); }
      } else if (d.op === 'delete') {
        const s = db.stories.find((x) => x.id === d.id && x.from === me);
        if (s) { db.stories.splice(db.stories.indexOf(s), 1); dropFile(s.file); changed(); }
      } else {
        const text = clean(d.text, 700);
        if (!text) return fail(res, 400, 'empty');
        const bg = /^#[0-9a-f]{6}$/i.test(d.bg) ? d.bg : '#1f7aec';
        addStory(me, { type: 'text', text, bg });
      }
      json(res, 200, { ok: true });
    },
    logout(me, d, res, req) {
      const t = String(req.headers.authorization || '').replace(/^Bearer\s+/i, '');
      const u = user(me);
      u.tokens = u.tokens.filter((x) => x !== sha(t));
      if (webPush) webPush.removeLogin(sha(t));
      lastPoll.delete(me); u.seen = Date.now();
      changed(); json(res, 200, { ok: true });
    }
  };

  // ---------- CC camera: this (server) phone films, every logged-in phone can watch ----------
  // The app's camera service keeps ONE streaming upload open (127.0.0.1 only) and sends frames as [u32 len][u16 rot][u8 side][jpeg].
  // Viewers hold ONE streaming download (/tel/cam/stream, same framing), so frames arrive as fast as the network allows;
  // a slow viewer just skips frames (no growing delay). /tel/cam/frame (one picture per request) is the fallback.
  const cam = { jpg: null, seq: 0, at: 0, rot: 0, w: 0, h: 0, side: 'back', viewers: new Map(), waiters: new Set(), streams: new Set(), sids: new Map(), sent: 0, skipped: 0 };
  const CAM_WIN = 3;                                       // pictures a viewer may be behind before we hold back
  const CAM_STALE = 9000;
  const camOn = () => !!cam.jpg && Date.now() - cam.at < CAM_STALE;
  const camViewers = () => { const t = Date.now(); let n = cam.streams.size; cam.viewers.forEach((ts, k) => { if (t - ts > 15000) cam.viewers.delete(k); else n++; }); return n; };
  const isLocal = (req) => {
    const ip0 = req.socket.remoteAddress || '';
    return (ip0 === '127.0.0.1' || ip0 === '::1' || ip0 === '::ffff:127.0.0.1') && !req.headers['x-forwarded-for'] && !req.headers['cf-connecting-ip'];
  };
  const camWake = () => { cam.waiters.forEach((w) => w()); };
  function camFrameBuf(jpg, rot, side) {
    const hdr = Buffer.alloc(7);
    hdr.writeUInt32BE(jpg.length, 0); hdr.writeUInt16BE(rot, 4); hdr[6] = side === 'front' ? 1 : 0;
    return Buffer.concat([hdr, jpg]);
  }
  function camStore(jpg, rot, side, w, h) {
    if (rtc.waiters.size || rtc.at) rtcDropPoll();           // pictures are arriving: this is JPEG mode, an old WebRTC poller must not keep saying 'rtc'
    cam.jpg = jpg; cam.seq++; cam.at = Date.now(); cam.rot = rot; cam.side = side;
    if (w) cam.w = w; if (h) cam.h = h;
    camWake();
    if (!cam.streams.size) return;
    const b = camFrameBuf(jpg, rot, side);
    cam.streams.forEach((s) => {
      // a viewer that is behind (socket full, or too many pictures not yet confirmed) gets nothing now and the newest later:
      // this keeps what is in flight small, so the picture on screen is never old
      if (s.busy || (s.acking && s.sent - s.acked >= CAM_WIN)) { cam.skipped++; return; }
      let ok = true;
      try { ok = s.res.write(b); } catch (e) { cam.streams.delete(s); return; }
      s.sent++; cam.sent++;
      if (!ok) { s.busy = true; s.res.once('drain', () => { s.busy = false; }); }
    });
  }
  function camEndStreams() {
    cam.streams.forEach((s) => { try { s.res.end(); } catch (e) {} });
    cam.streams.clear(); cam.sids.clear();
  }
  setInterval(() => { if (cam.streams.size && !camOn()) camEndStreams(); }, 3000).unref();

  // ---- CC camera over WebRTC (smooth video). A viewer posts its SDP offer to /tel/cam/rtc; the app on this phone (CameraService)
  // picks it up on /tel/cam/rtc/next (127.0.0.1 only), answers it and posts the answer back to /tel/cam/rtc/answer.
  // The video itself then flows peer to peer (or through TURN): this server only carries the two small SDP messages.
  const rtc = { at: 0, side: 'back', q: [], waiters: new Set(), pend: new Map() };
  const rtcOn = () => rtc.waiters.size > 0 || Date.now() - rtc.at < 7000;
  const rtcKick = () => { Array.from(rtc.waiters).forEach((w) => w()); };
  function rtcDropPoll() {
    Array.from(rtc.waiters).forEach((w) => w());           // answers the waiting poller with 'nothing' (the offers stay for a live camera)
    rtc.at = 0;
  }
  function rtcReset() {
    rtc.at = 0; rtc.q.length = 0;
    rtc.pend.forEach((p) => { clearTimeout(p.timer); json(p.res, 200, { on: false }); });
    rtc.pend.clear(); rtcKick();
  }
  function camInfo(res, me, req) {
    // the app tells which mode really runs; only that mode may be shown (old apps: guess from the traffic, as before)
    const actual = camState.mode === 'rtc' || camState.mode === 'jpeg' ? camState.mode : '';
    const kind = actual === 'rtc' ? (rtcOn() ? 'rtc' : '') : actual === 'jpeg' ? (camOn() ? 'jpeg' : '') : (rtcOn() ? 'rtc' : camOn() ? 'jpeg' : '');
    const switching = !!camState.switching && Date.now() - camState.switchAt < 30000;
    const o = { on: !!kind, kind, side: kind === 'rtc' ? rtc.side : cam.side, owner: isOwner(me, req), hint: ownerHint(), paused: camCfg.camOn === false,
      mode: camState.mode || kind, switching, want: camCfg.batterySafe ? 'safe' : camCfg.mode };
    if (camState.modeErr && Date.now() - camState.modeErrAt < 20000) { o.modeErr = camState.modeErr; o.modeErrAt = camState.modeErrAt; }
    if (o.owner) { o.cfg = camCfg; o.state = camState; }
    json(res, 200, o);
  }
  function rtcOffer(res, me, d, req) {
    if (!rtcOn()) return json(res, 200, { on: false });
    const sdp = typeof d.sdp === 'string' ? d.sdp : '';
    if (sdp.length < 50 || sdp.length > 60000 || sdp.indexOf('v=0') !== 0) return fail(res, 400, 'sdp');
    if (/^m=audio /m.test(sdp) && (!camCfg.intercom || !isOwner(me, req))) return fail(res, 403, 'intercom');
    if (rtc.pend.size >= 8) return fail(res, 429, 'busy');
    const id = crypto.randomBytes(6).toString('hex');
    const p = { id, me, sdp, res, timer: null };
    const drop = () => { clearTimeout(p.timer); if (rtc.pend.get(id) === p) rtc.pend.delete(id); const i = rtc.q.indexOf(p); if (i >= 0) rtc.q.splice(i, 1); };
    p.timer = setTimeout(() => { drop(); json(res, 504, { error: 'timeout' }); }, 20000);
    rtc.pend.set(id, p); rtc.q.push(p);
    res.on('close', drop);
    rtcKick();
  }
  function rtcNext(req, res, u) {
    if (!isLocal(req)) return fail(res, 403, 'local only');
    rtc.at = Date.now();
    rtc.side = u.searchParams.get('side') === 'front' ? 'front' : 'back';
    const send = () => {
      const p = rtc.q.shift();
      if (!p) { res.writeHead(204, { 'Cache-Control': 'no-store' }); return res.end(); }
      json(res, 200, { id: p.id, sdp: p.sdp, ice: iceList() });
    };
    if (rtc.q.length) return send();
    const w = () => { if (!rtc.waiters.delete(w)) return; clearTimeout(w.timer); rtc.at = Date.now(); send(); };
    w.timer = setTimeout(w, 8000);
    rtc.waiters.add(w);
    res.on('close', () => { rtc.waiters.delete(w); clearTimeout(w.timer); });
  }
  function rtcAnswer(req, res) {
    if (!isLocal(req)) return fail(res, 403, 'local only');
    readJson(req, res, (d) => {
      const p = rtc.pend.get(clean(d.id, 20));
      if (!p) return json(res, 200, { ok: false });
      clearTimeout(p.timer); rtc.pend.delete(p.id);
      if (d.error || typeof d.sdp !== 'string' || d.sdp.length < 50) json(p.res, 200, { error: 'answer' });
      else json(p.res, 200, { sdp: d.sdp });
      json(res, 200, { ok: true });
    });
  }
  // ---- CC camera settings. The owner (first registered user) changes them from the viewer; the app on this phone follows them
  // through a long poll (GET /tel/cam/cfg?rev=N, 127.0.0.1 only). side / torch are live controls and reset when the camera stops.
  const BOOT = String(Date.now());                             // changes with every start of this server
  const CFG_FILE = path.join(DIR, 'cctv.json');
  const CFG_SAVED = ['quality', 'rec', 'sched', 'from', 'to', 'upWifi', 'upCharging', 'intercom', 'turnOn', 'camOn', 'turnUrls', 'turnUser', 'turnPass', 'motion', 'motionTorch', 'motionSens', 'motionHold', 'motionGap', 'motionPerson', 'motionPhoto', 'detMode', 'dSched', 'dFrom', 'dTo', 'zone', 'zonePart', 'stranger', 'voice', 'voiceText', 'lineCross', 'lineDir', 'loiter', 'loiterSecs', 'objAnimal', 'objVehicle', 'objBag', 'photoBox', 'photoMulti', 'clip', 'devWarn', 'offlineWarn', 'offlineWork', 'offlineCapGB', 'offlineSiren', 'offlineRecord', 'offlineHold', 'offlineVoice', 'offlineLight', 'offlineChime', 'batterySafe', 'sfVoice', 'sfClip', 'sfFlash', 'sfSiren', 'sfBox', 'sfFast', 'doorBeep', 'traffic', 'trafficIn'];
  const camCfg = { rev: Date.now(), mode: '', side: '', quality: 'mid', torch: false, rec: true, sched: false, from: '22:00', to: '06:00',
    upWifi: true, upCharging: false, intercom: true, turnOn: true, camOn: true, turnUrls: '', turnUser: '', turnPass: '',
    motion: true, motionTorch: true, motionSens: 'mid', motionHold: 3, motionGap: 60, motionPerson: true, motionPhoto: true, detMode: 'motion',
    dSched: false, dFrom: '22:00', dTo: '06:00', zone: false, zonePart: 'left',
    stranger: false, voice: false, voiceText: '', lineCross: false, lineDir: 'lr', loiter: false, loiterSecs: 20, objAnimal: false, objVehicle: false, objBag: false,
    photoBox: false, photoMulti: false, clip: false, devWarn: false, offlineWarn: false, offlineWork: false, offlineCapGB: 5, offlineSiren: true, offlineRecord: true, offlineHold: true, offlineVoice: true, offlineLight: true, offlineChime: true, batterySafe: false, doorBeep: true, testSeq: 0, reportSeq: 0, traffic: true, trafficIn: 'near',
    sfVoice: false, sfClip: true, sfFlash: false, sfSiren: true, sfBox: false, sfFast: false };      // battery safe mode options (owner switches)
  const camState = { torch: false, torchOk: true, motionAt: 0, motionCount: 0, mode: '', switching: false, switchAt: 0, modeErr: '', modeErrAt: 0, testAt: 0, testErr: '' };            // what the camera phone really did (reported by the app)
  // Mobile data needs a TURN relay (carrier NAT blocks direct WebRTC). Default: the free public Open Relay servers; the owner can
  // enter his own TURN (metered.ca, Cloudflare, coturn ...) in the CCTV settings. Calls and the CC camera both use this list.
  const DEFAULT_TURN = { urls: ['turn:openrelay.metered.ca:80', 'turn:openrelay.metered.ca:443', 'turn:openrelay.metered.ca:443?transport=tcp',
    'turns:openrelay.metered.ca:443?transport=tcp'], username: 'openrelayproject', credential: 'openrelayproject' };
  function iceList() {
    if (!camCfg.turnOn) return opt.ice();                 // owner switched the TURN relay off: direct / STUN only
    const urls = String(camCfg.turnUrls || '').split(/[\s,]+/).filter((u) => /^(turns?|stun):/i.test(u));
    const turn = urls.length ? { urls, username: camCfg.turnUser || undefined, credential: camCfg.turnPass || undefined } : DEFAULT_TURN;
    return opt.ice().concat([turn]);
  }
  try {
    const sv = JSON.parse(fs.readFileSync(CFG_FILE, 'utf8'));
    CFG_SAVED.forEach((k) => { if (has(sv, k) && typeof sv[k] === typeof camCfg[k]) camCfg[k] = sv[k]; });
    if (!sv.holdV3) camCfg.motionHold = 3;                  // one time: the detection light now goes off 3 s after it came on
  } catch (e) {}
  const cfgWaiters = new Set();
  // Controllers (owners): numbers added on this phone with a name. None added = the first registered user (old behaviour).
  const CTL_FILE = path.join(DIR, 'controllers.json');
  let controllers = [];
  try { controllers = JSON.parse(fs.readFileSync(CTL_FILE, 'utf8')).filter((c) => c && c.num); } catch (e) {}
  const ctlNorm = (v) => normNum(v);                  // exactly the rule the login uses, so a listed number always matches the number that logs in
  // Controllers (owners) are ONLY the numbers added on this phone's Server page. There is no default controller (the first registered user no longer counts).
  const ownerNum = () => { const c = controllers.find((x) => db.users[x.num]); return c ? c.num : controllers.length ? controllers[0].num : ''; };
  const isOwner = (n, req) => !!n && (controllers.some((c) => c.num === n) || (!!req && isLocal(req)));      // a listed controller, or the app on this phone itself
  const ownerHint = () => { const n = ownerNum(); return n.length > 6 ? n.slice(0, 4) + '***' + n.slice(-3) : ''; };
  function ctlSet(res, d) {                       // POST { add: {num,name} } | { del: num } -- 127.0.0.1 only (the app on this phone)
    if (d.add) {
      const num = ctlNorm(d.add.num), name = String(d.add.name || '').trim().slice(0, 40);
      if (num.length < 6 || num.length > 15) return fail(res, 400, 'bad number');
      const c = controllers.find((x) => x.num === num);
      if (c) c.name = name || c.name; else controllers.push({ num, name });
    }
    if (d.del) controllers = controllers.filter((x) => x.num !== ctlNorm(d.del));
    fs.writeFile(CTL_FILE, JSON.stringify(controllers), () => {});
    syncCctv();
    cfgChanged();
    json(res, 200, { list: controllers, first: '' });
  }
  function cfgChanged() {
    camCfg.rev = Math.max(camCfg.rev + 1, Date.now());
    const sv = { holdV3: true }; CFG_SAVED.forEach((k) => { sv[k] = camCfg[k]; });
    fs.writeFile(CFG_FILE, JSON.stringify(sv), () => {});
    Array.from(cfgWaiters).forEach((w) => w());
  }
  function cfgGet(req, res, u) {
    if (!isLocal(req)) return fail(res, 403, 'local only');
    camState.lastPoll = Date.now(); camState.deliberate = false;             // the camera app is alive (it polls here every ~20 s)
    if (u.searchParams.get('wait') === '0' && (+u.searchParams.get('rev') || 0) === camCfg.rev) { res.writeHead(204); return res.end(); }   // battery safe mode: one thread, no long poll
    if ((+u.searchParams.get('rev') || 0) !== camCfg.rev) return json(res, 200, camCfg);
    const w = () => { if (!cfgWaiters.delete(w)) return; clearTimeout(w.timer); json(res, 200, camCfg); };
    w.timer = setTimeout(w, 20000);
    cfgWaiters.add(w);
    res.on('close', () => { cfgWaiters.delete(w); clearTimeout(w.timer); });
  }
  function cfgSet(res, me, d, req) {
    if (!isOwner(me, req)) return fail(res, 403, 'owner only');
    const wasSafe = !!camCfg.batterySafe, modeBefore = camCfg.mode;
    const flag = (k) => { if (typeof d[k] === 'boolean') camCfg[k] = d[k]; };
    ['torch', 'rec', 'sched', 'upWifi', 'upCharging', 'intercom', 'turnOn', 'camOn', 'motion', 'motionTorch', 'motionPerson', 'motionPhoto', 'dSched', 'zone', 'stranger', 'voice', 'lineCross', 'loiter', 'objAnimal', 'objVehicle', 'objBag', 'photoBox', 'photoMulti', 'clip', 'devWarn', 'offlineWarn', 'offlineWork', 'offlineSiren', 'offlineRecord', 'offlineHold', 'offlineVoice', 'offlineLight', 'offlineChime', 'batterySafe', 'sfVoice', 'sfClip', 'sfFlash', 'sfSiren', 'sfBox', 'sfFast', 'doorBeep', 'traffic'].forEach(flag);
    if (['near', 'far', 'lr', 'rl'].indexOf(d.trafficIn) >= 0) camCfg.trafficIn = d.trafficIn;           // which movement means 'came in'
    if (d.lineDir === 'lr' || d.lineDir === 'rl') camCfg.lineDir = d.lineDir;
    if (typeof d.loiterSecs === 'number' && d.loiterSecs >= 5 && d.loiterSecs <= 300) camCfg.loiterSecs = Math.round(d.loiterSecs);
    if (['left', 'center', 'right'].indexOf(d.zonePart) >= 0) camCfg.zonePart = d.zonePart;
    if (['low', 'mid', 'high'].indexOf(d.motionSens) >= 0) camCfg.motionSens = d.motionSens;
    if (d.detMode === 'motion' || d.detMode === 'person') camCfg.detMode = d.detMode;     // exactly one of: movement (then person check) / person only
    if (typeof d.offlineCapGB === 'number' && d.offlineCapGB >= 1 && d.offlineCapGB <= 64) camCfg.offlineCapGB = Math.round(d.offlineCapGB);
    if (typeof d.motionHold === 'number' && d.motionHold >= 3 && d.motionHold <= 300) camCfg.motionHold = Math.round(d.motionHold);
    if (typeof d.motionGap === 'number' && d.motionGap >= 10 && d.motionGap <= 600) camCfg.motionGap = Math.round(d.motionGap);
    ['from', 'to', 'dFrom', 'dTo'].forEach((k) => { if (/^([01]\d|2[0-3]):[0-5]\d$/.test(String(d[k]))) camCfg[k] = String(d[k]); });
    if (['low', 'mid', 'high'].indexOf(d.quality) >= 0) camCfg.quality = d.quality;
    if (d.mode === 'rtc' || d.mode === 'jpeg') camCfg.mode = d.mode;
    if (typeof d.voiceText === 'string') camCfg.voiceText = d.voiceText.replace(/\s+/g, ' ').trim().slice(0, 300);      // what the camera phone says (empty = built-in)
    ['turnUrls', 'turnUser', 'turnPass'].forEach((k) => { if (typeof d[k] === 'string') camCfg[k] = d[k].trim().slice(0, k === 'turnUrls' ? 400 : 120); });
    if (d.side === 'front' || d.side === 'back') camCfg.side = d.side;
    const modeAsked = d.mode === 'rtc' || d.mode === 'jpeg';
    if (modeAsked && d.batterySafe !== true && camCfg.batterySafe) camCfg.batterySafe = false;       // picking WebRTC / JPEG leaves battery safe mode
    if (camCfg.batterySafe) {
      if (!wasSafe) camCfg.prevMode = modeBefore === 'jpeg' ? 'jpeg' : 'rtc';                         // where to return when safe mode ends
      camCfg.mode = 'jpeg'; camCfg.torch = false; camCfg.camOn = true;                              // battery safe mode: JPEG only, no light, camera stays on
    } else if (wasSafe && !modeAsked) camCfg.mode = camCfg.prevMode || 'rtc';                         // safe mode switched off: back to the mode it had before
    cfgChanged();
    const target = camCfg.batterySafe ? 'safe' : camCfg.mode;
    if (camState.mode && target && target !== camState.mode) { camState.switching = true; camState.switchAt = Date.now(); }   // the controller sees 'switching' at once
    json(res, 200, { ok: true, cfg: camCfg });
  }

  // ---- CCTV recording: the app posts finished mp4 segments here (127.0.0.1 only). Each one becomes a message in the
  // "CCTV" group; the normal Drive queue (pump) then moves it to Drive and frees the phone. Footage stays private (see keepsName).
  // The group starts with the first registered user as its only member; members can add others from the group screen.
  function ensureCctv() {
    let ch = false;
    if (!db.users[CCTV_USER]) { db.users[CCTV_USER] = { name: 'CCTV', salt: '', hash: '', tokens: [], createdAt: Date.now(), seen: 0 }; ch = true; }
    if (!db.groups[CCTV]) { db.groups[CCTV] = { id: CCTV, name: 'CCTV', members: [], admin: '', createdAt: Date.now() }; ch = true; }
    if (syncCctv(true)) ch = true;
    if (ch) changed();
    return true;
  }
  // The CCTV group belongs to the controllers and nobody else: every controller number that has an account is a member (sees the whole history and
  // every new alert / clip), a number removed from the controllers is removed here too. Called when controllers change and whenever someone logs in.
  function syncCctv(quiet) {
    const g = db.groups[CCTV];
    if (!g) return false;
    const want = controllers.map((c) => c.num).filter((n, i, a) => a.indexOf(n) === i && db.users[n] && n !== CCTV_USER && n !== BOT);
    const same = want.length === g.members.length && want.every((n) => g.members.indexOf(n) >= 0);
    if (same) return false;
    const added = want.some((n) => g.members.indexOf(n) < 0);
    g.members = want;
    if (g.admin !== want[0]) g.admin = want[0] || '';
    if (added) db.msgs.forEach((m) => { if (m.to === CCTV) m.rev = ++db.rev; });       // a new controller gets the whole history
    if (!quiet) changed();
    return true;
  }
  // Motion seen by the camera phone (127.0.0.1 only): one alert message in the CCTV group (members' phones get a notification from it),
  // at most one per motionGap seconds. The torch itself is switched by the app on the camera phone.
  let lastMotionMsg = 0;
  const lastMsgAt = {};                                       // per alert kind: when the last message was made
  function alertText(n, names, txt) {
    const t = new Date(Date.now() + 6 * 3600000);          // Bangladesh time (UTC+6), whatever the phone's zone is
    const pad = (x) => String(x).padStart(2, '0');
    const hh = t.getUTCHours(), ap = hh >= 12 ? 'PM' : 'AM';
    const who = txt ? txt : names
      ? names + ' ধরা পড়েছেন' + (n > 0 && n > names.split(', ').length ? ' (সাথে আরও ' + (n - names.split(', ').length) + ' জন)' : '')
      : n > 0 ? 'মানুষ ধরা পড়েছে' + (n > 1 ? ' (' + n + ' জন)' : '') : 'সামনে নড়াচড়া ধরা পড়েছে';
    return '🚨 CCTV: ' + who
      + ' (' + pad(hh % 12 || 12) + ':' + pad(t.getUTCMinutes()) + ':' + pad(t.getUTCSeconds()) + ' ' + ap + ')'
      + (camCfg.motionTorch && !txt ? ' · লাইট জ্বলেছে' : '');
  }

  // ---- Named / allowed people. The camera phone sends the appearance (embedding) of every person in an alert photo (header X-Emb,
  // base64 int8 vectors, biggest person first); we keep them per photo message for a while. When the owner long-presses that photo in
  // the CCTV group and gives it a name, or allows it, that person's embedding is saved here. The camera app reads the list
  // (GET /tel/cam/people, 127.0.0.1 only) and matches every person it sees: allowed -> no photo / no alarm, named -> alert uses the name.
  const PEOPLE_FILE = path.join(DIR, 'cctv_people.json');
  const EMB_FILE = path.join(DIR, 'cctv_emb.json');
  const MATCH = 0.80;                                       // same threshold as the app (cosine similarity)
  let people = [];                                          // { id, name, allow, e: [base64 ...], ts }
  let embByMsg = {};                                        // message id -> [base64 ...]
  try { const a = JSON.parse(fs.readFileSync(PEOPLE_FILE, 'utf8')); if (Array.isArray(a)) people = a; } catch (e) {}
  try { const o = JSON.parse(fs.readFileSync(EMB_FILE, 'utf8')); if (o && typeof o === 'object') embByMsg = o; } catch (e) {}
  const savePeople = () => fs.writeFile(PEOPLE_FILE, JSON.stringify(people), () => {});
  const saveEmb = () => fs.writeFile(EMB_FILE, JSON.stringify(embByMsg), () => {});
  const unpackEmb = (s) => { const b = Buffer.from(String(s), 'base64'); const v = new Float64Array(b.length); for (let i = 0; i < b.length; i++) v[i] = (b[i] << 24 >> 24) / 127; return v; };
  function cosine(a, b) {
    if (a.length !== b.length || !a.length) return 0;
    let d = 0, na = 0, nb = 0;
    for (let i = 0; i < a.length; i++) { d += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i]; }
    return na && nb ? d / Math.sqrt(na * nb) : 0;
  }
  function findPerson(b64) {
    const v = unpackEmb(b64); let best = null, bs = MATCH;
    people.forEach((p) => p.e.forEach((x) => { const s = cosine(v, unpackEmb(x)); if (s >= bs) { bs = s; best = p; } }));
    return best;
  }
  function rememberEmb(id, list) {
    embByMsg[id] = list;
    const ids = Object.keys(embByMsg);
    if (ids.length > 80) ids.slice(0, ids.length - 80).forEach((k) => { delete embByMsg[k]; });
    saveEmb();
  }
  function parseEmbHeader(req) {
    const h = String(req.headers['x-emb'] || '');
    return h.split(',').map((s) => s.trim()).filter((s) => /^[A-Za-z0-9+/=]{200,3000}$/.test(s)).slice(0, 3);
  }
  // POST /tel/cam/person { id: <photo message id>, name: '...', allow: bool } (owner only). Saves the biggest person of that photo
  // AND every other kept photo that shows the same person (so one tap learns him from all the angles / clothes / light we have seen).
  const PEOPLE_MAX_EMB = 24, PEOPLE_JOIN = 0.70;
  function personSet(res, me, d, req) {
    if (!isOwner(me, req)) return fail(res, 403, 'owner only');
    const list = embByMsg[String(d.id || '')];
    if (!list || !list.length) return fail(res, 404, 'no person data');
    const name = clean(d.name, 40), allow = d.allow === true;
    if (!name && !allow) return fail(res, 400, 'name or allow');
    const me0 = list[0], v0 = unpackEmb(me0);
    const found = [me0];                                      // this photo first, then the same person in the other kept photos
    Object.keys(embByMsg).forEach((k) => {
      (embByMsg[k] || []).forEach((x) => { if (found.indexOf(x) < 0 && cosine(v0, unpackEmb(x)) >= PEOPLE_JOIN) found.push(x); });
    });
    let ex = findPerson(me0);
    if (ex) {
      ex.name = name || ex.name;
      if (allow) ex.allow = true;                             // naming an allowed person later must not switch the allow off
    } else {
      ex = { id: newId(), name, allow, e: [], ts: Date.now() };
      people.push(ex);
    }
    found.forEach((x) => { if (ex.e.indexOf(x) < 0) ex.e.push(x); });
    if (ex.e.length > PEOPLE_MAX_EMB) ex.e = ex.e.slice(-PEOPLE_MAX_EMB);
    savePeople();
    json(res, 200, { ok: true, name: ex.name || '', allow: !!ex.allow, pics: found.length });
  }
  // GET /tel/cam/people (127.0.0.1 only): what the camera app matches against.
  function peopleGet(req, res) {
    if (!isLocal(req)) return fail(res, 403, 'local only');
    json(res, 200, people.map((p) => ({ n: p.name, a: !!p.allow, e: p.e })));
  }
  // POST /tel/cam/person-del { id: <photo message id> } (owner only): forget the person that photo shows.
  function personDel(res, me, d, req) {
    if (!isOwner(me, req)) return fail(res, 403, 'owner only');
    const list = embByMsg[String(d.id || '')];
    const ex = list && list.length ? findPerson(list[0]) : null;
    if (!ex) return fail(res, 404, 'unknown person');
    people = people.filter((p) => p !== ex);
    savePeople();
    json(res, 200, { ok: true });
  }
  // GET /tel/cam/who?id=<photo message id> (owner only): is the person of this photo already named / allowed?
  function personWho(res, me, u, req) {
    if (!isOwner(me, req)) return fail(res, 403, 'owner only');
    const list = embByMsg[clean(u.searchParams.get('id'), 40)];
    const ex = list && list.length ? findPerson(list[0]) : null;
    json(res, 200, { has: !!(list && list.length), name: ex ? ex.name : '', allow: ex ? !!ex.allow : false, known: !!ex });
  }
  // POST /tel/cam/motion?n=<people seen, 0 = unknown>&names=<named people>: body is either a JPEG (photo of the moment, sent as an image message) or JSON / empty (text only).
  function camMotion(req, res, u) {
    if (!isLocal(req)) { req.resume(); return fail(res, 403, 'local only'); }
    const now = Date.now();
    camState.motionAt = now; camState.motionCount++;
    // kinds: '' = normal person / movement alert; stranger / cross / loiter / object = special alerts with their own text and their own message gap;
    // sys = a status message (battery, network) without siren; extra = one more photo of the same event (no siren, no gap)
    const k = String(u.searchParams.get('kind') || '');
    const kind = ['stranger', 'cross', 'loiter', 'object', 'sys', 'extra', 'known', 'test', 'report'].indexOf(k) >= 0 ? k : '';
    const gaps = { '': camCfg.motionGap * 1000, stranger: 10000, cross: 8000, loiter: 20000, object: camCfg.motionGap * 1000, sys: 0, extra: 0, known: 15000, test: 0, report: 0 };
    if (!camCfg.motion && kind !== 'sys' && kind !== 'test' && kind !== 'report') { req.resume(); return json(res, 200, { ok: true, off: true }); }
    if (gaps[kind] && now - (lastMsgAt[kind] || 0) < gaps[kind]) { req.resume(); return json(res, 200, { ok: true, skip: true }); }
    if (!ensureCctv()) { req.resume(); return fail(res, 409, 'no users yet'); }
    lastMsgAt[kind] = now;
    lastMotionMsg = now;
    const isAlert = kind !== 'sys' && kind !== 'extra' && kind !== 'known' && kind !== 'test' && kind !== 'report';       // a test photo: no siren
    const noSiren = !!camCfg.batterySafe && !camCfg.sfSiren;                     // battery safe mode option: no siren on the controller phones        // known = an allowed person: a normal photo message, no siren
    const n = Math.max(0, Math.min(30, parseInt(u.searchParams.get('n'), 10) || 0));
    const text = kind === 'extra' ? '📷' : kind === 'report' ? alertText(0, '', clean(u.searchParams.get('txt'), 300)).replace('🚨 CCTV:', '📊 CCTV:') : kind === 'known' || kind === 'test' ? alertText(n, clean(u.searchParams.get('names'), 120), clean(u.searchParams.get('txt'), 120)).replace('🚨 CCTV:', 'CCTV:') : alertText(n, clean(u.searchParams.get('names'), 120), clean(u.searchParams.get('txt'), 120));
    const embs = parseEmbHeader(req);
    const sendText = () => { const m = { from: CCTV_USER, to: CCTV, type: 'text', text, alert: isAlert, nosiren: noSiren }; addMsg(m); json(res, 200, { ok: true, id: m.id }); };
    if (String(req.headers['content-type'] || '').indexOf('image/') !== 0) {
      return readJson(req, res, () => sendText());
    }
    opt.receive(req, res, 'cctv-' + now + '.jpg', (file) => {
      if (!file.image) { opt.removeFile(file.stored); return sendText(); }        // not a picture after all: text only
      delete file.image;
      const m = { from: CCTV_USER, to: CCTV, type: 'image', text, file, alert: isAlert, nosiren: noSiren };
      if (embs.length) m.person = true;                                           // the photo can be named / allowed (long press)
      addMsg(m);
      if (embs.length) rememberEmb(m.id, embs);
      json(res, 200, { ok: true, id: m.id });
      setImmediate(pump);                                                          // the normal Drive queue moves it off the phone
    });
  }
  // The controller asks for the camera: the app on this phone polls /tel/cam/wake (127.0.0.1 only) and starts it.
  const camReq = { at: 0, front: false, rtc: true, polled: 0 };
  // Owner's test button: the app (any mode, battery safe too) takes ONE picture right now and sends it to the CCTV group.
  function camTest(res, me, req, d) {
    if (!isOwner(me, req)) return fail(res, 403, 'owner only');
    if (!camState.mode) return json(res, 200, { ok: false, err: 'off' });                         // no camera running
    const seq = Date.now();
    if (d && d.report === true) camCfg.reportSeq = seq; else camCfg.testSeq = seq;                  // report = the hour count right now
    cfgChanged();
    json(res, 200, { ok: true, seq });
  }
  function camStartAsk(res, me, d, req) {
    if (!isOwner(me, req)) return fail(res, 403, 'owner only');
    camReq.at = Date.now(); camReq.front = !!d.front; camReq.rtc = d.rtc !== false && !camCfg.batterySafe;
    camState.startErr = '';
    if (camCfg.camOn === false) { camCfg.camOn = true; cfgChanged(); }
    json(res, 200, { ok: true, app: Date.now() - camReq.polled < 15000 });
  }
  // The app on this phone says the internet is back (offline work): jobs that failed while it was away wait no longer, the Drive queue runs now.
  function camNetUp(req, res) {
    req.resume();
    if (!isLocal(req)) return fail(res, 403, 'local only');
    tries.clear();
    setImmediate(pump);
    json(res, 200, { ok: true });
  }
  function camWakePoll(req, res) {
    if (!isLocal(req)) return fail(res, 403, 'local only');
    camReq.polled = Date.now();
    const go = camReq.at > 0 && Date.now() - camReq.at < 30000;
    camReq.at = 0;
    const out = go ? { start: true, front: camReq.front, rtc: camReq.rtc } : { start: false };
    const fresh = phoneQ.splice(0).filter((c) => Date.now() - c.at < 30000);
    if (fresh.length) out.phone = fresh.map((c) => ({ c: c.c, on: c.on }));
    json(res, 200, out);
  }
  function camStateSet(req, res) {
    if (!isLocal(req)) { req.resume(); return fail(res, 403, 'local only'); }
    readJson(req, res, (d) => {
      if (typeof d.startErr === 'string') camState.startErr = d.startErr.slice(0, 20);
      if (d.reset === true) camState.startErr = '';
      if (typeof d.torch === 'boolean') camState.torch = d.torch;
      if (typeof d.torchOk === 'boolean') camState.torchOk = d.torchOk;
      if (d.testOk === true) { camState.testAt = Date.now(); camState.testErr = ''; }                // the test picture was taken and sent
      if (typeof d.testErr === 'string') { camState.testAt = Date.now(); camState.testErr = d.testErr.slice(0, 20); }
      if (typeof d.safe === 'boolean') camState.safe = d.safe;
      if (d.mode === 'rtc' || d.mode === 'jpeg' || d.mode === 'safe') camState.mode = d.mode;       // the mode that REALLY runs (reported by the app)
      if (typeof d.switching === 'boolean') { camState.switching = d.switching; camState.switchAt = Date.now(); }
      if (d.modeErr === 'rtc' || d.modeErr === 'jpeg') {                                          // the app could not start the asked mode and went back
        camState.modeErr = d.modeErr; camState.modeErrAt = Date.now();
        if (camState.mode !== 'safe' && camCfg.mode !== camState.mode) { camCfg.mode = camState.mode; cfgChanged(); }   // drop the wish that did not work
      }                              // the app really runs in battery safe mode
      if (typeof d.phoneTorch === 'boolean' || typeof d.phoneErr === 'string') {          // the app answers a command of the Helper
        if (typeof d.phoneTorch === 'boolean') phoneState.torch = d.phoneTorch;
        phoneState.err = typeof d.phoneErr === 'string' ? d.phoneErr.slice(0, 30) : '';
        phoneState.at = Date.now();
      }
      if (d.reset === true && camCfg.camOn === false) { camCfg.camOn = true; cfgChanged(); }       // a fresh camera start is never 'paused'
      json(res, 200, { ok: true });
    });
  }
  // A video that lives on Drive, read through this phone (the browser cannot read Drive links itself: no CORS). Only files of
  // messages the caller may see; byte ranges work, so the viewer can download it in parallel pieces and then play it.
  function dlf(req, res, me, id) {
    if (!opt.streamDrive) { res.writeHead(404); return res.end(); }
    const x = withFile().find((y) => y.file.driveId === id && (!y.to || canSee(y, me)));
    if (!x) { res.writeHead(404); return res.end(); }
    const headers = { 'Content-Type': 'application/octet-stream', 'Cache-Control': 'private, max-age=3600', 'Accept-Ranges': 'bytes',
      'X-Content-Type-Options': 'nosniff' };
    opt.streamDrive(req, res, id, headers).catch(() => { if (!res.headersSent) { res.writeHead(502); res.end(); } });
  }
  function dltoken(req, res, me, id) {
    // a short-lived Google token so the viewer's own phone can read the video straight from Drive (no phone / tunnel in between).
    // Only handed out for a file this person is allowed to see; it can only reach files this app created (drive.file scope).
    if (!opt.driveToken || /^cld_/.test(id) || (opt.mode && opt.mode() === 'server')) { res.writeHead(404); return res.end(); }     // "all on the server": viewers read through this phone
    const x = withFile().find((y) => y.file.driveId === id && (!y.to || canSee(y, me)));
    if (!x) { res.writeHead(404); return res.end(); }
    opt.driveToken().then((t) => {
      res.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
      res.end(JSON.stringify({ token: t.token, exp: t.exp }));
    }).catch(() => { if (!res.headersSent) { res.writeHead(502); res.end(); } });
  }
  function camRec(req, res, u) {
    if (!isLocal(req)) { req.resume(); return fail(res, 403, 'local only'); }
    if (!ensureCctv()) { req.resume(); return fail(res, 409, 'no users yet'); }
    const cid = clean(u.searchParams.get('cid'), 60);
    if (cid && db.msgs.some((x) => x.cid === cid && x.from === CCTV_USER)) { req.resume(); return json(res, 200, { ok: true, dup: true }); }
    const fname = clean(u.searchParams.get('name'), 80).replace(/[\\/]/g, '_') || 'cctv.mp4';
    const caption = clean(u.searchParams.get('caption'), 200);
    opt.receive(req, res, fname, (file) => {
      if (!file) return fail(res, 500, 'save');
      delete file.image;
      const m = { from: CCTV_USER, to: CCTV, type: 'video', text: caption, file };
      if (cid) m.cid = cid;
      addMsg(m);
      json(res, 200, { ok: true, id: m.id });
      setImmediate(pump);
    }, 300 * 1024 * 1024);
  }
  function camPush(req, res) {
    if (!isLocal(req)) { fail(res, 403, 'local only'); return; }
    try { req.socket.setNoDelay(true); } catch (e) {}
    if (String(req.headers['content-type'] || '').indexOf('x-cam') >= 0) {      // streaming upload from the app
      let acc = Buffer.alloc(0);
      req.on('data', (c) => {
        acc = acc.length ? Buffer.concat([acc, c]) : c;
        while (acc.length >= 7) {
          const len = acc.readUInt32BE(0);
          if (len < 100 || len > 3 * 1024 * 1024) { req.destroy(); return; }
          if (acc.length < 7 + len) break;
          const rot = acc.readUInt16BE(4) % 360, side = acc[6] === 1 ? 'front' : 'back';
          const jpg = Buffer.from(acc.subarray(7, 7 + len));
          acc = acc.subarray(7 + len);
          if (jpg[0] === 0xff && jpg[1] === 0xd8) camStore(jpg, rot, side);
        }
      });
      req.on('end', () => json(res, 200, { ok: true }));
      req.on('error', () => {});
      return;
    }
    const parts = []; let size = 0, dead = false;                                 // old apps: one picture per request
    req.on('data', (c) => {
      size += c.length;
      if (size > 3 * 1024 * 1024) { dead = true; parts.length = 0; fail(res, 413, 'big'); req.destroy(); return; }
      parts.push(c);
    });
    req.on('end', () => {
      if (dead) return;
      const buf = Buffer.concat(parts);
      if (buf.length < 100 || buf[0] !== 0xff || buf[1] !== 0xd8) return fail(res, 400, 'jpeg');
      camStore(buf, (+req.headers['x-rot'] || 0) % 360, req.headers['x-cam'] === 'front' ? 'front' : 'back', +req.headers['x-w'] || 0, +req.headers['x-h'] || 0);
      json(res, 200, { ok: true, v: camViewers() });
    });
    req.on('error', () => {});
  }
  function camOff(req, res) {
    if (!isLocal(req)) { fail(res, 403, 'local only'); return; }
    cam.jpg = null; cam.at = 0; camWake(); camEndStreams(); rtcReset();
    camState.torch = false; camState.torchOk = true; camState.safe = false; camState.mode = ''; camState.switching = false;
    if (new URL(req.url, 'http://x').searchParams.get('end') === '1') camState.deliberate = true;           // the app ended normally: not an 'offline' case
    if (new URL(req.url, 'http://x').searchParams.get('end') === '1' && camCfg.camOn === false) { camCfg.camOn = true; cfgChanged(); }   // the camera service ended: no 'paused' left behind
    if (camCfg.side || camCfg.torch || camCfg.mode) { camCfg.side = ''; camCfg.torch = false; camCfg.mode = ''; cfgChanged(); }
    json(res, 200, { ok: true });
  }
  // The camera app polls the settings every ~20 s. If it goes silent without ending normally (phone off, app killed, no network),
  // the CCTV group gets a warning (switch: offlineWarn), and another message when it is back. Works only while this server phone runs.
  let offWarned = false;
  const offTimer = setInterval(() => {
    try {
      const lp = camState.lastPoll || 0, now = Date.now();
      if (!camCfg.offlineWarn || !lp) return;
      const hm = (ms) => { const t = new Date(ms + 6 * 3600000), h = t.getUTCHours(); return String(h % 12 || 12).padStart(2, '0') + ':' + String(t.getUTCMinutes()).padStart(2, '0') + ' ' + (h >= 12 ? 'PM' : 'AM'); };
      if (!camState.deliberate && !offWarned && now - lp > 90000) {
        offWarned = true;
        if (ensureCctv()) addMsg({ from: CCTV_USER, to: CCTV, type: 'text', text: '⚠️ CCTV ক্যামেরা বন্ধ বা অফলাইন হয়ে গেছে (শেষ সংযোগ ' + hm(lp) + ')', alert: true });
      } else if (offWarned && now - lp < 40000) {
        offWarned = false;
        if (ensureCctv()) addMsg({ from: CCTV_USER, to: CCTV, type: 'text', text: '✅ CCTV ক্যামেরা আবার চালু হয়েছে (' + hm(now) + ')' });
      }
    } catch (e) {}
  }, 20000);
  if (offTimer.unref) offTimer.unref();
  function camStream(req, res, me) {
    if (!camOn()) { res.setHeader('Cache-Control', 'no-store'); return json(res, 200, { on: false }); }
    try { req.socket.setNoDelay(true); } catch (e) {}
    const sid = crypto.randomBytes(6).toString('hex');
    res.writeHead(200, { 'Content-Type': 'application/x-cam', 'Cache-Control': 'no-store', 'X-Accel-Buffering': 'no', 'X-Sid': sid, 'Access-Control-Expose-Headers': 'X-Sid' });
    const s = { res, me, sid, busy: false, sent: 0, acked: 0, acking: false };
    cam.streams.add(s); cam.sids.set(sid, s);
    res.on('close', () => { cam.streams.delete(s); cam.sids.delete(sid); });
    try { res.write(camFrameBuf(cam.jpg, cam.rot, cam.side)); s.sent++; } catch (e) {}
  }
  function camFrame(req, res, me, u) {
    cam.viewers.set(me, Date.now());
    const after = +u.searchParams.get('seq') || 0;
    const send = () => {
      if (res.writableEnded) return;
      cam.viewers.set(me, Date.now());
      if (!camOn()) { res.setHeader('Cache-Control', 'no-store'); return json(res, 200, { on: false }); }
      if (cam.seq === after) { res.writeHead(204, { 'Cache-Control': 'no-store', 'X-Seq': String(cam.seq) }); return res.end(); }
      res.writeHead(200, {
        'Content-Type': 'image/jpeg', 'Content-Length': cam.jpg.length, 'Cache-Control': 'no-store',
        'X-Seq': String(cam.seq), 'X-Rot': String(cam.rot), 'X-W': String(cam.w), 'X-H': String(cam.h), 'X-Cam': cam.side,
        'Access-Control-Expose-Headers': 'X-Seq, X-Rot, X-W, X-H, X-Cam'
      });
      res.end(cam.jpg);
    };
    if (!camOn() || cam.seq !== after) return send();
    const w = () => { if (!cam.waiters.delete(w)) return; clearTimeout(w.timer); send(); };
    w.timer = setTimeout(w, 10000);
    cam.waiters.add(w);
    res.on('close', () => { cam.waiters.delete(w); clearTimeout(w.timer); });
  }

  // ---------- Remote screen: the controller (owner) watches THIS phone's screen live and can touch / type on it ----------
  // The app on this phone (ScreenShareService) pushes JPEG pictures of the screen to /tel/scr/push (127.0.0.1 only) while someone watches,
  // and long-polls /tel/scr/poll (127.0.0.1 only) for input commands. Both switches (screen share, input) are set on THIS phone in the app;
  // the controller can only use what the phone allows. Coordinates are 0..1 of the screen, so any viewer size works.
  const scr = { jpg: null, seq: 0, at: 0, w: 0, h: 0, share: false, input: false, a11y: false, dim: false, err: '', waiters: new Set(), pollers: new Set(), cmds: [], viewAt: 0, polledAt: 0, stateAt: 0 };
  const SCR_STALE = 6000;
  const scrLive = () => scr.share && !!scr.jpg && Date.now() - scr.at < SCR_STALE;
  const scrWant = () => Date.now() - scr.viewAt < 8000;
  const scrInputOk = () => scr.input && scr.a11y && Date.now() - scr.stateAt < 30000;
  function scrPush(req, res, u) {
    if (!isLocal(req)) { req.resume(); return fail(res, 403, 'local only'); }
    const parts = []; let n = 0, bad = false;
    req.on('data', (c) => { n += c.length; if (n > 3 * 1024 * 1024) { bad = true; req.destroy(); return; } parts.push(c); });
    req.on('end', () => {
      if (bad) return;
      const jpg = Buffer.concat(parts);
      if (jpg.length < 100) return fail(res, 400, 'jpeg');
      scr.jpg = jpg; scr.seq++; scr.at = Date.now(); scr.share = true;
      scr.w = Math.max(0, Math.min(10000, +u.searchParams.get('w') || scr.w));
      scr.h = Math.max(0, Math.min(10000, +u.searchParams.get('h') || scr.h));
      scr.waiters.forEach((w) => w());
      json(res, 200, { ok: true, want: scrWant() });
    });
    req.on('error', () => {});
  }
  function scrState(req, res) {
    if (!isLocal(req)) { req.resume(); return fail(res, 403, 'local only'); }
    readJson(req, res, (d) => {
      if (typeof d.share === 'boolean') { scr.share = d.share; if (!d.share) scr.jpg = null; }
      if (typeof d.input === 'boolean') scr.input = d.input;
      if (typeof d.a11y === 'boolean') scr.a11y = d.a11y;
      if (typeof d.dim === 'boolean') scr.dim = d.dim;
      if (typeof d.err === 'string') scr.err = d.err.slice(0, 200);
      if (d.w > 0) scr.w = Math.min(10000, +d.w);
      if (d.h > 0) scr.h = Math.min(10000, +d.h);
      scr.stateAt = Date.now();
      scr.waiters.forEach((w) => w());
      json(res, 200, { ok: true, want: scrWant() });
    });
  }
  function scrPoll(req, res) {
    if (!isLocal(req)) return fail(res, 403, 'local only');
    scr.polledAt = Date.now();
    const send = () => {
      if (res.writableEnded) return;
      scr.cmds = scr.cmds.filter((c) => Date.now() - c.at < 5000);
      const out = scr.cmds.splice(0, 20).map((c) => c.d);
      json(res, 200, { cmds: out, want: scrWant() });
    };
    if (scr.cmds.length) return send();
    const w = () => { if (!scr.pollers.delete(w)) return; clearTimeout(w.timer); send(); };
    w.timer = setTimeout(w, 15000);
    scr.pollers.add(w);
    res.on('close', () => { scr.pollers.delete(w); clearTimeout(w.timer); });
  }
  function scrInfo(res, me, req) {
    if (!isOwner(me, req)) return fail(res, 403, 'owner only');
    json(res, 200, { app: Date.now() - scr.polledAt < 40000, share: scr.share, live: scrLive(), a11y: scr.a11y, inputAllowed: scr.input, input: scrInputOk(), dim: scr.dim, err: scr.err, w: scr.w, h: scr.h });
  }
  function scrFrame(req, res, me, u) {
    if (!isOwner(me, req)) return fail(res, 403, 'owner only');
    const was = scrWant();
    scr.viewAt = Date.now();
    if (!was) scr.pollers.forEach((w) => w());           // tell the phone at once that somebody is watching
    const after = +u.searchParams.get('seq') || 0;
    const send = () => {
      if (res.writableEnded) return;
      scr.viewAt = Date.now();
      if (!scrLive()) { res.setHeader('Cache-Control', 'no-store'); return json(res, 200, { on: false, share: scr.share, err: scr.err }); }
      if (scr.seq === after) { res.writeHead(204, { 'Cache-Control': 'no-store', 'X-Seq': String(scr.seq) }); return res.end(); }
      res.writeHead(200, { 'Content-Type': 'image/jpeg', 'Content-Length': scr.jpg.length, 'Cache-Control': 'no-store',
        'X-Seq': String(scr.seq), 'X-W': String(scr.w), 'X-H': String(scr.h), 'Access-Control-Expose-Headers': 'X-Seq, X-W, X-H' });
      res.end(scr.jpg);
    };
    if ((!scrLive() && !scr.share) || (scrLive() && scr.seq !== after)) return send();      // sharing is on but no picture yet: wait for the first one
    const w = () => { if (!scr.waiters.delete(w)) return; clearTimeout(w.timer); send(); };
    w.timer = setTimeout(w, 10000);
    scr.waiters.add(w);
    res.on('close', () => { scr.waiters.delete(w); clearTimeout(w.timer); });
  }
  const n01 = (v) => { v = +v; return isFinite(v) ? Math.max(0, Math.min(1, v)) : null; };
  function scrInput(res, me, d, req) {
    if (!isOwner(me, req)) return fail(res, 403, 'owner only');
    if (!scrInputOk()) return fail(res, 403, 'input off');             // the phone's own switch (and the accessibility permission) decide
    let c = null;
    const t = String(d.t || '');
    if (t === 'tap' || t === 'long') {
      const x = n01(d.x), y = n01(d.y);
      if (x === null || y === null) return fail(res, 400, 'xy');
      c = { t, x, y };
    } else if (t === 'swipe') {
      const x1 = n01(d.x1), y1 = n01(d.y1), x2 = n01(d.x2), y2 = n01(d.y2);
      if ([x1, y1, x2, y2].some((v) => v === null)) return fail(res, 400, 'xy');
      c = { t, x1, y1, x2, y2, ms: Math.max(50, Math.min(2000, Math.round(+d.ms || 250))) };
    } else if (t === 'key') {
      const k = String(d.k || '');
      if (['back', 'home', 'recents', 'notif', 'lock'].indexOf(k) < 0) return fail(res, 400, 'key');
      c = { t, k };
    } else if (t === 'dim') {
      c = { t, on: !!d.on };
    } else if (t === 'text') {
      c = { t, s: String(d.s == null ? '' : d.s).slice(0, 500), del: !!d.del };
    } else return fail(res, 400, 'cmd');
    if (scr.cmds.length > 40) scr.cmds.shift();
    scr.cmds.push({ at: Date.now(), d: c });
    scr.pollers.forEach((w) => w());
    json(res, 200, { ok: true });
  }

  function handle(req, res) {
    const u = new URL(req.url, 'http://x');
    if (!u.pathname.startsWith('/tel/')) return false;
    const op = u.pathname.slice(5);
    if (req.method === 'GET' && op === 'ping') { json(res, 200, { tel: 1, boot: BOOT, maxFile: opt.maxFile, maxLocal: opt.maxLocal, drive: !!opt.drive, realDrive: !!opt.realDrive, mode: opt.mode ? opt.mode() : 'drive' }); return true; }
    if (req.method === 'POST' && op === 'login') { readJson(req, res, (d) => login(req, res, d)); return true; }
    if (req.method === 'POST' && op === 'cam/push') { camPush(req, res); return true; }
    if (req.method === 'POST' && op === 'cam/off') { camOff(req, res); return true; }
    if (req.method === 'POST' && op === 'cam/rec') { camRec(req, res, u); return true; }
    if (req.method === 'GET' && op === 'cam/cfg') { cfgGet(req, res, u); return true; }
    if (req.method === 'POST' && op === 'cam/motion') { camMotion(req, res, u); return true; }
    if (req.method === 'GET' && op === 'cam/wake') { camWakePoll(req, res); return true; }
    if (req.method === 'POST' && op === 'cam/netup') { camNetUp(req, res); return true; }
    if (req.method === 'GET' && op === 'cam/people') { peopleGet(req, res); return true; }
    if (req.method === 'POST' && op === 'cam/state') { camStateSet(req, res); return true; }
    if (req.method === 'GET' && op === 'cam/viewers') { if (!isLocal(req)) fail(res, 403, 'local only'); else { const t = cam.sent + cam.skipped; const cong = t ? cam.skipped / t : 0; cam.sent = 0; cam.skipped = 0; json(res, 200, { v: camViewers(), cong: Math.round(cong * 100) / 100 }); } return true; }
    if (req.method === 'GET' && op === 'cam/rtc/next') { rtcNext(req, res, u); return true; }
    if (req.method === 'POST' && op === 'cam/rtc/answer') { rtcAnswer(req, res); return true; }
    if (req.method === 'POST' && op === 'scr/push') { scrPush(req, res, u); return true; }
    if (req.method === 'POST' && op === 'scr/state') { scrState(req, res); return true; }
    if (req.method === 'GET' && op === 'scr/poll') { scrPoll(req, res); return true; }
    if (op === 'ctl') {
      if (!isLocal(req)) { fail(res, 403, 'local only'); return true; }
      if (req.method === 'GET') json(res, 200, { list: controllers, first: '' });
      else readJson(req, res, (d) => ctlSet(res, d));
      return true;
    }
    const me = auth(req);
    if (!me) { res.setHeader('Connection', 'close'); fail(res, 401, 'login'); return true; }
    if (req.method === 'GET' && op === 'push/key') { if (webPush) json(res, 200, { key: webPush.publicKey }); else fail(res, 404, 'off'); return true; }
    if (req.method === 'POST' && op === 'push/sub') {
      readJson(req, res, (d) => (webPush && webPush.add(me, bearerHash(req), d) ? json(res, 200, { ok: true }) : fail(res, 400, 'subscription')));
      return true;
    }
    if (req.method === 'GET' && op === 'cam/info') { camInfo(res, me, req); return true; }
    if (req.method === 'GET' && op === 'scr/info') { scrInfo(res, me, req); return true; }
    if (req.method === 'GET' && op === 'scr/frame') { scrFrame(req, res, me, u); return true; }
    if (req.method === 'POST' && op === 'scr/input') { readJson(req, res, (d) => scrInput(res, me, d, req)); return true; }
    if (req.method === 'GET' && op.startsWith('dltoken/')) { dltoken(req, res, me, decodeURIComponent(op.slice(8))); return true; }
    if ((req.method === 'GET' || req.method === 'HEAD') && op.startsWith('dlf/')) { dlf(req, res, me, decodeURIComponent(op.slice(4))); return true; }
    if (req.method === 'POST' && op === 'cam/cfg') { readJson(req, res, (d) => cfgSet(res, me, d, req)); return true; }
    if (req.method === 'GET' && op === 'bot') { if (!isOwner(me, req)) fail(res, 403, 'owner only'); else json(res, 200, botInfo()); return true; }
    if (req.method === 'POST' && op === 'bot') { readJson(req, res, (d) => botSet(res, me, d, req)); return true; }
    if (req.method === 'POST' && op === 'cam/test') { readJson(req, res, (d) => camTest(res, me, req, d)); return true; }
    if (req.method === 'POST' && op === 'cam/start') { readJson(req, res, (d) => camStartAsk(res, me, d, req)); return true; }
    if (req.method === 'POST' && op === 'cam/person') { readJson(req, res, (d) => personSet(res, me, d, req)); return true; }
    if (req.method === 'POST' && op === 'cam/person-del') { readJson(req, res, (d) => personDel(res, me, d, req)); return true; }
    if (req.method === 'GET' && op === 'cam/who') { personWho(res, me, u, req); return true; }
    if (req.method === 'POST' && op === 'cam/rtc') { readJson(req, res, (d) => rtcOffer(res, me, d, req)); return true; }
    if (req.method === 'GET' && op === 'cam/frame') { camFrame(req, res, me, u); return true; }
    if (req.method === 'GET' && op === 'cam/stream') { camStream(req, res, me); return true; }
    if (req.method === 'GET' && op === 'cam/ack') {
      const st = cam.sids.get(clean(u.searchParams.get('sid'), 20));
      if (st && st.me === me) { const n = +u.searchParams.get('n') || 0; if (n > st.acked) st.acked = Math.min(n, st.sent); st.acking = true; }
      res.writeHead(204); res.end(); return true;
    }

    if (req.method === 'GET' && op === 'sync') {
      const since = +u.searchParams.get('since') || 0;
      const sigAfter = +u.searchParams.get('sig') || 0;
      const dev = clean(u.searchParams.get('dev'), 40);
      const first = !lastPoll.has(me) || Date.now() - lastPoll.get(me) > 35000;
      lastPoll.set(me, Date.now()); db.users[me].seen = Date.now(); save();
      if (first) { db.rev++; wake(Object.keys(db.users).filter((n) => n !== me)); }
      const stale = u.searchParams.get('epoch') !== db.epoch;
      const send = () => json(res, 200, Object.assign(snapshot(me, stale ? 0 : since, sigAfter, dev), { owner: isOwner(me, req) }));
      const pendingSig = (signals.get(me) || []).some((s) => s.seq > sigAfter && Date.now() - s.ts < 60000 && (!s.toDev || s.toDev === dev));
      const wait = u.searchParams.get('wait') === '1' && !stale && since === db.rev && !pendingSig;
      if (!wait) { send(); return true; }
      const w = { num: me };
      w.done = () => { if (!waiters.delete(w)) return; clearTimeout(w.timer); lastPoll.set(me, Date.now()); send(); };
      w.timer = setTimeout(w.done, 15000);
      waiters.add(w);
      res.on('close', () => { waiters.delete(w); clearTimeout(w.timer); });
      return true;
    }
    if (req.method === 'POST' && op === 'storage-mode') {            // owner picks where files live: server / drive / fast / cloud (Cloudinary files + Firebase data)
      readJson(req, res, (d) => {
        if (!isOwner(me, req)) return fail(res, 403, 'owner only');
        const m = String(d.mode || '');
        if (['server', 'drive', 'fast', 'cloud'].indexOf(m) < 0 || !opt.setMode) return fail(res, 400, 'mode');
        if (!opt.setMode(m)) return fail(res, 409, 'no storage');
        changed(); setImmediate(pump);
        if (m === 'cloud' && opt.cloudCheck) return opt.cloudCheck().then((c) => json(res, 200, { ok: true, mode: opt.mode(), cloud: c }));
        json(res, 200, { ok: true, mode: opt.mode() });
      });
      return true;
    }
    if (req.method === 'GET' && op === 'upload-status') { uploadStatus(res, me, clean(u.searchParams.get('cid'), 40)); return true; }
    if (req.method === 'POST' && op === 'upload') { upload(req, res, me, u.searchParams); return true; }
    if (req.method === 'POST' && op === 'drive-init') { readJson(req, res, (d) => driveInit(req, res, me, d)); return true; }
    if (req.method === 'POST' && op === 'drive-done') { readJson(req, res, (d) => driveDone(req, res, me, d)); return true; }
    if (req.method === 'POST' && has(actions, op)) { readJson(req, res, (d) => actions[op](me, d, res, req)); return true; }
    fail(res, 404, 'not found');
    return true;
  }

  const nameOfFile = (stored) => {
    const m = db.msgs.find((x) => x.file && x.file.stored === stored);
    return m ? m.file.name : '';
  };

  // repair records left behind by an earlier version, then finish whatever is still waiting
  opt.reindex(db.msgs);
  setInterval(pump, 10000).unref();
  setImmediate(pump);

  // used after a restore from Drive: swap the in-memory database for the file now on disk
  function reloadDb() {
    const nd = JSON.parse(fs.readFileSync(DB_FILE, 'utf8'));
    if (!nd || !nd.users || !Array.isArray(nd.msgs)) throw new Error('bad database file');
    db = nd;
    if (!db.groups) db.groups = {};
    if (!db.stories) db.stories = [];
    opt.reindex(db.msgs);
    wake();
  }

  return { handle, nameOfFile, driveIdOf, driveLeft, flushToDrive, reloadDb };
};
