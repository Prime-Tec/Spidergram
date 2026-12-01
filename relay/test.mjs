import { generateKeyPairSync, createVerify } from 'node:crypto';
const { privateKey, publicKey } = generateKeyPairSync('rsa', { modulusLength: 2048 });
const sa = { project_id: 'spidergram-test', client_email: 'x@spidergram-test.iam.gserviceaccount.com',
  private_key: privateKey.export({ type: 'pkcs8', format: 'pem' }) };
let fcmMode = 200, oauthCalls = 0, lastFcm = null;
globalThis.fetch = async (url, init) => {
  if (url === 'https://oauth2.googleapis.com/token') {
    oauthCalls++;
    const jwt = new URLSearchParams(init.body).get('assertion');
    const [h, c, s] = jwt.split('.');
    const ok = createVerify('RSA-SHA256').update(`${h}.${c}`).verify(publicKey, Buffer.from(s, 'base64url'));
    const claims = JSON.parse(Buffer.from(c, 'base64url'));
    if (!ok || claims.scope !== 'https://www.googleapis.com/auth/firebase.messaging') return new Response(JSON.stringify({ error: 'bad jwt' }), { status: 400 });
    return new Response(JSON.stringify({ access_token: 'AT', expires_in: 3599 }));
  }
  lastFcm = { url, auth: init.headers.Authorization, body: JSON.parse(init.body) };
  if (fcmMode === 200) return new Response('{"name":"projects/x/messages/1"}');
  if (fcmMode === 404) return new Response('{"error":{"status":"NOT_FOUND","details":[{"errorCode":"UNREGISTERED"}]}}', { status: 404 });
  if (fcmMode === 400) return new Response('{"error":{"status":"INVALID_ARGUMENT","message":"The registration token is not a valid FCM registration token"}}', { status: 400 });
  return new Response('{}', { status: 500 });
};
const w = (await import('./worker.js')).default;
const env = { SA_KEY: JSON.stringify(sa) };
const tok = 'dGVzdA:APA91bH-abc_DEF123456789';
const post = (p, ttl) => w.fetch(new Request('https://r.example/' + p, { method: 'POST', headers: ttl ? { TTL: ttl } : {}, body: new Uint8Array([1, 2, 3]) }), env);
const r1 = await post('p/' + tok, '600');
console.log('ok push ->', r1.status, JSON.stringify(lastFcm));
const r2 = await post('p/' + tok); console.log('second push ->', r2.status, 'oauth calls', oauthCalls, 'ttl', lastFcm.body.message.android.ttl);
fcmMode = 404; console.log('unregistered ->', (await post('p/' + tok)).status);
fcmMode = 400; console.log('invalid token ->', (await post('p/' + tok)).status);
fcmMode = 500; console.log('fcm down ->', (await post('p/' + tok)).status);
console.log('GET / ->', (await w.fetch(new Request('https://r.example/'), env)).status);
console.log('bad path ->', (await post('p/bad token')).status, (await post('x/' + tok)).status);
