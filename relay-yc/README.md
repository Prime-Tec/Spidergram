# Spidergram backup channel (Yandex Cloud)

A mailbox for encrypted messages, so encrypted chats keep working when Telegram is blocked.
The app talks to it over plain HTTPS to a Russian host (Yandex Cloud), which ТСПУ has no reason to
block. Foreign hosts (Cloudflare, Hetzner, DigitalOcean, OVH) are cut at ~16 KB per connection in
Russia since 2025, so this cannot live next to the push relay in `relay/`.

The server stores only ciphertext. A box belongs to one group key: the client sends
`k = HKDF(group secret, "spidergram/1/relay")`, the box is `SHA-256("spidergram/relay-box/1" || k)`.
Items are signed by the sending device (see `SpiderRelayCodec.java`), so the server can drop or delay
messages but cannot read or forge them. Items expire after 90 days (YDB TTL), as long as the keys live.
Since spider.25 the whole item is sealed once more (v3), so the server does not learn who wrote, read or
reacted either; it sees that something of some size was put into a box.

## Deployment (done 2026-12-01)

- Cloud `cloud-foehn-930`, folder `default` (b1g5f40rr4jt2uimdict), billing account without a card
  (free tier: 1M function calls, YDB serverless 1 GB / 1M RU per month).
- Function `spider-relay` (d4e91natrhc78fg4tu0p), Python 3.12, 128 MB, 30 s, public,
  URL https://functions.yandexcloud.net/d4e91natrhc78fg4tu0p (hard-coded in `SpiderRelay.java`).
- Service account `spider-relay` with the folder role `ydb.editor`, and `storage.uploader` for the files
  (it may read, list and overwrite them, not delete them).
- YDB serverless `spider` (etn14tq7oug6ibf3c447), limits 10 RU/s and 1 GB.
  Environment: `YDB_ENDPOINT=grpcs://ydb.serverless.yandexcloud.net:2135`,
  `YDB_DATABASE=/ru-central1/b1g7h57lnnhtt72g3c52/etn14tq7oug6ibf3c447`.
- The tables are created by the function on first use.

To update: zip `index.py` + `requirements.txt` and upload it as a new version in the console
(Cloud Functions → spider-relay → Редактор → ZIP-архив, entry point `index.handler`).

## What happens when it fills up

- **Files** (bucket `spidergram-media-k7q2x9`, capped at 1 GB, lifecycle rule 14 days): from 800 MB on the
  function empties the oldest files until 550 MB are left (`_make_room`; one upload in 12 looks). Files of the
  last hour are never touched. If the bucket is full all the same (HTTP 400 `BucketMaxSizeExceeded`), it makes
  room at once and tries again; only if that does not help the app is told that the storage is full (507).
- **Messages** (YDB, 1 GB): hundreds of bytes each. From 700 MB on they are kept 45 days instead of 90, from
  850 MB on 14 days (`_tidy`; one message in 300 looks); YDB deletes expired ones in the background.
- **Operations** are the real limit: 1M request units a month are free, 1M more cost about 13 roubles. A query
  costs its processor time, about 10 units, nearly all of it for compiling it; a key-value read costs one unit
  per row. So polls and "live" records use the key-value calls, a quiet poll costs one unit per box, and the app
  looks often only into the chat on the screen (`SpiderRelay.tick`). `"cost":true` in a request shows its price.
  Above the free tier a billing account without money is suspended, and the channel stops with it.

## Waking closed apps

A phone registers its Firebase token with the boxes it reads (table `subs`, 30 days). After posting a
message that only exists here, the sender asks for `wake`: the function POSTs to the push relay in
`relay/` (it holds the Firebase key), which sends every other phone of the box an empty message. So the
server also knows which push addresses share a box, and when they were woken; never any content.

## API

```
POST {"op":"ping"}                                   -> {"ok":true}
POST {"op":"send","k":b64,"d":b64[,"ttl":days]}       -> {"seq":n}
POST {"op":"poll","boxes":[{"k":b64,"after":n},...]}  -> {"boxes":[{"last":n,"items":[{"s":n,"d":b64}],"live":[[age,b64],...],"upto":n}],"more":bool}
                                                        (up to 24 boxes; "upto": what was asked for has expired up to here)
POST {"op":"live","k":b64,"dev":hex,"d":b64}          -> {"ok":true}     (typing, "I have the chat open")
POST {"op":"reg","boxes":[k,...],"devs":[hex,...],"token":t}  -> {"ok":true}
POST {"op":"wake","k":b64,"dev":hex}                  -> {"woken":n}
POST ?op=put&o=<32 hex>&n=<chunk>  (raw bytes)        -> {"ok":true}     (507 = full)
POST ?op=get&o=<32 hex>&n=<chunk>                     -> raw bytes       (404 = gone)
```
