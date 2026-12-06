// Cloudflare Worker: "server on by push notification" sender.
// Secrets (Worker settings): FCM_SA = the whole Firebase service-account JSON. Optional var: DB_URL.
// The page POSTs {h: sha256(server password)}; this sends a high-priority FCM data message to the server phone
// (token stored by the phone in jsserver/fcm). The phone checks the hash itself and ignores a wrong one.
const SCOPE = 'https://www.googleapis.com/auth/firebase.messaging https://www.googleapis.com/auth/firebase.database https://www.googleapis.com/auth/userinfo.email';
const CORS = { 'Access-Control-Allow-Origin': '*', 'Access-Control-Allow-Headers': '*', 'Access-Control-Allow-Methods': 'POST, OPTIONS' };
let cached = null;

const b64u = (b) => btoa(String.fromCharCode(...new Uint8Array(b))).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
const out = (o, st) => new Response(JSON.stringify(o), { status: st || 200, headers: { ...CORS, 'Content-Type': 'application/json' } });

async function accessToken(sa) {
  if (cached && cached.exp > Date.now() + 60000) return cached.t;
  const now = Math.floor(Date.now() / 1000);
  const enc = (o) => b64u(new TextEncoder().encode(JSON.stringify(o)));
  const head = enc({ alg: 'RS256', typ: 'JWT' }), body = enc({ iss: sa.client_email, scope: SCOPE, aud: 'https://oauth2.googleapis.com/token', iat: now, exp: now + 3600 });
  const pem = sa.private_key.replace(/-----[^-]+-----/g, '').replace(/\s+/g, '');
  const der = Uint8Array.from(atob(pem), (c) => c.charCodeAt(0));
  const key = await crypto.subtle.importKey('pkcs8', der, { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' }, false, ['sign']);
  const sig = await crypto.subtle.sign('RSASSA-PKCS1-v1_5', key, new TextEncoder().encode(head + '.' + body));
  const r = await fetch('https://oauth2.googleapis.com/token', { method: 'POST', headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: 'grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Ajwt-bearer&assertion=' + head + '.' + body + '.' + b64u(sig) });
  const j = await r.json();
  if (!j.access_token) throw new Error('token: ' + (j.error_description || j.error));
  cached = { t: j.access_token, exp: Date.now() + (j.expires_in || 3600) * 1000 };
  return cached.t;
}

export default {
  async fetch(req, env) {
    if (req.method === 'OPTIONS') return new Response(null, { headers: CORS });
    if (req.method !== 'POST') return out({ ok: true, info: 'jsserver push worker' });
    let b;
    try { b = JSON.parse(await req.text()); } catch (e) { return out({ ok: false, err: 'bad request' }, 400); }
    if (!/^[0-9a-f]{64}$/i.test(String(b.h || ''))) return out({ ok: false, err: 'bad hash' }, 400);
    if (!/^[0-9a-f]{20}$/.test(String(b.sid || ''))) return out({ ok: false, err: 'bad server id' }, 400);
    try {
      const sa = JSON.parse(env.FCM_SA), at = await accessToken(sa);
      const db = env.DB_URL || 'https://rasfocus-c746d-default-rtdb.firebaseio.com';
      const rec = await (await fetch(db + '/jsserver/s/' + b.sid + '/fcm.json?access_token=' + at)).json();
      if (!rec || !rec.token) return out({ ok: false, err: 'phone has no push token yet (open the server phone app once)' }, 404);
      const m = await fetch('https://fcm.googleapis.com/v1/projects/' + sa.project_id + '/messages:send', {
        method: 'POST', headers: { Authorization: 'Bearer ' + at, 'Content-Type': 'application/json' },
        body: JSON.stringify({ message: { token: rec.token, data: { cmd: 'start', h: String(b.h) }, android: { priority: 'HIGH', ttl: '120s' } } }) });
      return out({ ok: m.ok, status: m.status, err: m.ok ? undefined : (await m.text()).slice(0, 200) }, m.ok ? 200 : 502);
    } catch (e) { return out({ ok: false, err: String(e.message || e).slice(0, 160) }, 500); }
  }
};
