# Spidergram backup channel (Yandex Cloud)

A mailbox for encrypted messages, so encrypted chats keep working when Telegram is blocked.
The app talks to it over plain HTTPS to a Russian host (Yandex Cloud), which ТСПУ has no reason to
block. Foreign hosts (Cloudflare, Hetzner, DigitalOcean, OVH) are cut at ~16 KB per connection in
Russia since 2025, so this cannot live next to the push relay in `relay/`.

The server stores only ciphertext. A box belongs to one group key: the client sends
`k = HKDF(group secret, "spidergram/1/relay")`, the box is `SHA-256("spidergram/relay-box/1" || k)`.
Items are signed by the sending device (see `SpiderRelayCodec.java`), so the server can drop or delay
messages but cannot read or forge them. Items expire after 90 days (YDB TTL), as long as the keys live.

## Deployment (done 2026-12-01)

- Cloud `cloud-foehn-930`, folder `default` (b1g5f40rr4jt2uimdict), billing account without a card
  (free tier: 1M function calls, YDB serverless 1 GB / 1M RU per month).
- Function `spider-relay` (d4e91natrhc78fg4tu0p), Python 3.12, 128 MB, 5 s, public,
  URL https://functions.yandexcloud.net/d4e91natrhc78fg4tu0p (hard-coded in `SpiderRelay.java`).
- Service account `spider-relay` with the folder role `ydb.editor` only.
- YDB serverless `spider` (etn14tq7oug6ibf3c447), limits 10 RU/s and 1 GB.
  Environment: `YDB_ENDPOINT=grpcs://ydb.serverless.yandexcloud.net:2135`,
  `YDB_DATABASE=/ru-central1/b1g7h57lnnhtt72g3c52/etn14tq7oug6ibf3c447`.
- The tables are created by the function on first use.

To update: zip `index.py` + `requirements.txt` and upload it as a new version in the console
(Cloud Functions → spider-relay → Редактор → ZIP-архив, entry point `index.handler`).

## API

```
POST {"op":"ping"}                                   -> {"ok":true}
POST {"op":"send","k":b64,"d":b64}                    -> {"seq":n}
POST {"op":"poll","boxes":[{"k":b64,"after":n},...]}  -> {"boxes":[{"last":n,"items":[{"s":n,"d":b64}]}],"more":bool}
```
