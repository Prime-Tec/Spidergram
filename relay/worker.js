// Spidergram push relay (Cloudflare Worker).
//
// Telegram delivers Web Push (account.registerDevice, token_type 10) to any https address; Spidergram
// registers https://<this worker>/p/<Firebase token>. For every push we send the phone an EMPTY
// high-priority message of Spidergram's own Firebase project ({"spw": "1"}). The push body (encrypted
// by Telegram for the phone) is never read or forwarded: Google and Cloudflare only see that some
// push happened. The app wakes up and fetches the messages over its normal Telegram connection.
//
// Secret: SA_KEY = the Firebase service-account JSON (Project settings -> Service accounts).

const FCM_SCOPE = 'https://www.googleapis.com/auth/firebase.messaging';
const TOKEN_RE = /^\/p\/([A-Za-z0-9_:\-]{20,512})$/;
const MAX_TTL = 2419200; // FCM's limit: 28 days

let cachedAccess = null; // { token, exp }

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (request.method === 'GET' && url.pathname === '/') {
      return new Response('Spidergram push relay\n');
    }
    const m = url.pathname.match(TOKEN_RE);
    if (request.method !== 'POST' || !m) {
      return new Response('not found\n', { status: 404 });
    }
    const ttl = Math.max(0, Math.min(parseInt(request.headers.get('TTL') || '86400', 10) || 0, MAX_TTL));
    let res;
    try {
      res = await sendWake(env, m[1], ttl);
    } catch (e) {
      return new Response('relay error\n', { status: 502 });
    }
    if (res.ok) {
      return new Response(null, { status: 201 });
    }
    const body = await res.text();
    if (res.status === 404 || (res.status === 400 && /registration token|UNREGISTERED|INVALID_ARGUMENT/.test(body))) {
      // The app was removed or its token is not valid: tell Telegram the subscription is gone.
      return new Response('gone\n', { status: 410 });
    }
    return new Response('fcm ' + res.status + '\n', { status: 502 });
  },
};

async function sendWake(env, token, ttl) {
  const sa = JSON.parse(env.SA_KEY);
  const access = await accessToken(sa);
  return fetch(`https://fcm.googleapis.com/v1/projects/${sa.project_id}/messages:send`, {
    method: 'POST',
    headers: { Authorization: `Bearer ${access}`, 'Content-Type': 'application/json' },
    body: JSON.stringify({
      message: {
        token,
        data: { spw: '1' },
        android: { priority: 'HIGH', ttl: `${ttl}s`, collapse_key: 'spw' },
      },
    }),
  });
}

async function accessToken(sa) {
  const now = Math.floor(Date.now() / 1000);
  if (cachedAccess && cachedAccess.exp - 300 > now) {
    return cachedAccess.token;
  }
  const enc = new TextEncoder();
  const header = b64url(enc.encode(JSON.stringify({ alg: 'RS256', typ: 'JWT' })));
  const claims = b64url(enc.encode(JSON.stringify({
    iss: sa.client_email,
    scope: FCM_SCOPE,
    aud: 'https://oauth2.googleapis.com/token',
    iat: now,
    exp: now + 3600,
  })));
  const key = await crypto.subtle.importKey(
    'pkcs8', pemToDer(sa.private_key), { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' }, false, ['sign']);
  const signature = await crypto.subtle.sign('RSASSA-PKCS1-v1_5', key, enc.encode(`${header}.${claims}`));
  const jwt = `${header}.${claims}.${b64url(new Uint8Array(signature))}`;
  const r = await fetch('https://oauth2.googleapis.com/token', {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: `grant_type=${encodeURIComponent('urn:ietf:params:oauth:grant-type:jwt-bearer')}&assertion=${jwt}`,
  });
  const j = await r.json();
  if (!j.access_token) {
    throw new Error('oauth: ' + (j.error || r.status));
  }
  cachedAccess = { token: j.access_token, exp: now + (j.expires_in || 3600) };
  return cachedAccess.token;
}

function pemToDer(pem) {
  const b64 = pem.replace(/-----[^-]+-----/g, '').replace(/\s+/g, '');
  const bin = atob(b64);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out.buffer;
}

function b64url(bytes) {
  let s = '';
  for (let i = 0; i < bytes.length; i++) s += String.fromCharCode(bytes[i]);
  return btoa(s).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}
