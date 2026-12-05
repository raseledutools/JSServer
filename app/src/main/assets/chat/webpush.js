// Web Push for the Telephone web page (zero dependency): notifications reach a PC / phone browser even when the page is closed.
// This phone signs (VAPID, RFC 8292) and encrypts (aes128gcm, RFC 8291) every notification itself and posts it to the
// browser's own push service. Keys and subscriptions live in push.json next to telephone.json.
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const https = require('https');

const SUBJECT = 'https://raseledutools.github.io';
// only real browser push services: a logged-in user must not be able to make this phone call any address
const HOSTS = ['fcm.googleapis.com', '.push.services.mozilla.com', '.notify.windows.com', '.push.apple.com'];
const MAX_PER_USER = 10;

const b64 = (b) => Buffer.from(b).toString('base64url');
const unb64 = (s) => Buffer.from(String(s || ''), 'base64url');
const hkdf = (salt, ikm, info, len) => Buffer.from(crypto.hkdfSync('sha256', ikm, salt, info, len));

function allowed(endpoint) {
  try {
    const u = new URL(endpoint);
    return u.protocol === 'https:' && !u.port && HOSTS.some((h) => (h[0] === '.' ? u.hostname.endsWith(h) : u.hostname === h));
  } catch (e) { return false; }
}

function encrypt(sub, text) {
  const ua = unb64(sub.p256dh), auth = unb64(sub.auth);
  const ec = crypto.createECDH('prime256v1');
  const as = ec.generateKeys();
  const ikm = hkdf(auth, ec.computeSecret(ua), Buffer.concat([Buffer.from('WebPush: info\0'), ua, as]), 32);
  const salt = crypto.randomBytes(16);
  const c = crypto.createCipheriv('aes-128-gcm', hkdf(salt, ikm, 'Content-Encoding: aes128gcm\0', 16), hkdf(salt, ikm, 'Content-Encoding: nonce\0', 12));
  const data = Buffer.concat([c.update(Buffer.concat([Buffer.from(text), Buffer.from([2])])), c.final(), c.getAuthTag()]);
  const head = Buffer.alloc(5);
  head.writeUInt32BE(4096, 0); head[4] = as.length;
  return Buffer.concat([salt, head, as, data]);
}

module.exports = function createWebPush(dir) {
  const FILE = path.join(dir, 'push.json');
  let st = { key: null, subs: [] };
  try { const s = JSON.parse(fs.readFileSync(FILE, 'utf8')); if (s && Array.isArray(s.subs)) st = s; } catch (e) {}
  const save = () => { try { fs.writeFileSync(FILE, JSON.stringify(st), { mode: 0o600 }); } catch (e) { console.log('push save: ' + e.message); } };
  if (!st.key) {
    st.key = crypto.generateKeyPairSync('ec', { namedCurve: 'prime256v1' }).privateKey.export({ format: 'jwk' });
    st.subs = [];
    save();
  }
  const signKey = crypto.createPrivateKey({ key: st.key, format: 'jwk' });
  const publicKey = b64(Buffer.concat([Buffer.from([4]), unb64(st.key.x), unb64(st.key.y)]));

  function vapid(endpoint) {
    const head = b64(JSON.stringify({ typ: 'JWT', alg: 'ES256' }));
    const body = b64(JSON.stringify({ aud: new URL(endpoint).origin, exp: Math.floor(Date.now() / 1000) + 12 * 3600, sub: SUBJECT }));
    const sig = crypto.sign('sha256', Buffer.from(head + '.' + body), { key: signKey, dsaEncoding: 'ieee-p1363' });
    return 'vapid t=' + head + '.' + body + '.' + b64(sig) + ', k=' + publicKey;
  }

  const drop = (endpoint) => {
    const n = st.subs.length;
    st.subs = st.subs.filter((s) => s.endpoint !== endpoint);
    if (st.subs.length !== n) save();
  };

  function post(sub, payload, ttl) {
    try {
      const body = encrypt(sub, JSON.stringify(payload));
      const r = https.request(sub.endpoint, { method: 'POST', timeout: 15000, headers: {
        Authorization: vapid(sub.endpoint), TTL: String(ttl), Urgency: 'high',
        'Content-Encoding': 'aes128gcm', 'Content-Type': 'application/octet-stream', 'Content-Length': body.length
      } }, (res) => {
        res.resume();
        if (res.statusCode === 404 || res.statusCode === 410) drop(sub.endpoint);         // the browser gave this subscription up
        else if (res.statusCode >= 300) console.log('push: HTTP ' + res.statusCode);
      });
      r.on('timeout', () => r.destroy(new Error('timeout')));
      r.on('error', (e) => console.log('push: ' + e.message));
      r.end(body);
    } catch (e) { console.log('push: ' + e.message); }
  }

  return {
    publicKey,
    // one browser = one subscription; it belongs to the login (token hash) that registered it last
    add(num, th, d) {
      const endpoint = String((d && d.endpoint) || ''), k = (d && d.keys) || {};
      if (endpoint.length > 1000 || !allowed(endpoint)) return false;
      const ua = unb64(k.p256dh), auth = unb64(k.auth);
      if (ua.length !== 65 || ua[0] !== 4 || auth.length !== 16) return false;
      try { const t = crypto.createECDH('prime256v1'); t.generateKeys(); t.computeSecret(ua); } catch (e) { return false; }
      st.subs = st.subs.filter((s) => s.endpoint !== endpoint);
      const mine = st.subs.filter((s) => s.num === num);
      if (mine.length >= MAX_PER_USER) st.subs.splice(st.subs.indexOf(mine[0]), 1);
      st.subs.push({ num, th, endpoint, p256dh: k.p256dh, auth: k.auth });
      save();
      return true;
    },
    removeLogin(th) {
      const n = st.subs.length;
      st.subs = st.subs.filter((s) => s.th !== th);
      if (st.subs.length !== n) save();
    },
    // to: numbers; valid(num, th): is that login still alive
    send(to, valid, payload, ttl) {
      st.subs.filter((s) => to.indexOf(s.num) >= 0 && valid(s.num, s.th)).forEach((s) => post(s, payload, ttl));
    }
  };
};
