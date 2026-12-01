# Spidergram push relay

Telegram's servers deliver pushes through Google only to the official app. Every other client can
subscribe to **Web Push** (`account.registerDevice`, `token_type = 10`): Telegram then POSTs each push to
an https address chosen by the client.

Spidergram registers `https://spidergram-push.spidergram.workers.dev/p/<Firebase token>` (see
`SpiderPush.java`). This Cloudflare Worker answers every such POST by sending the phone an **empty**,
high-priority message of Spidergram's own Firebase project (`{"spw": "1"}`). The push body, which
Telegram encrypts for the phone, is never read or forwarded: Cloudflare and Google only learn that a
push happened. The app wakes up, fetches the new messages over its normal Telegram connection,
decrypts them and shows notifications; messages that arrived encrypted stay silent.

| Answer | Meaning for Telegram |
|---|---|
| 201 | delivered to FCM |
| 410 | the app was removed / token invalid: drop the subscription |
| 404 | not a relay address |
| 502 | FCM or Google sign-in failed; Telegram may retry |

## Deploy

```
npm install
npx wrangler login
npx wrangler deploy
npx wrangler secret put SA_KEY < path\to\service-account.json
```

`SA_KEY` is the Firebase service-account JSON (Firebase console → Project settings → Service
accounts → Generate new private key). Never commit it.

`node test.mjs` checks the worker with Google's endpoints mocked (201 on success, 410 for
UNREGISTERED / invalid tokens, 502 when FCM fails, one OAuth call per hour, real RS256 signature).
