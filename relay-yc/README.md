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

## Messages for later

The author leaves a sealed item with a time (`hold`), and the server puts it into its box when the time comes, whether
the author's phone is on or not. For the readers it is an item like any other: apps that know nothing of this receive it
with their usual `poll`. Until then no answer to anybody says that something is waiting.

- **Table `later`**: `id` (a hash of the author's secret for this letter), `v` (which change), `box`, `at` (when), `made`
  (when it was first put, for the order), `d` (the sealed item), `seq` (its number once it is in the box), `ts` (when it was
  sent or taken back; 40 days later the row is deleted), `src` (which address it came from, as a hash with a key; empty as soon
  as it does not wait any more). Some rows of `boxes` belong to it: `later` (when the next letter is due, and when the timer was
  here), `later-count` (how many are waiting), `later-from…` (how many of one address) and `later-salt` (the key of those hashes,
  which the server makes for itself at the first letter).
- **From the second it is due** a letter cannot be changed or taken back any more, even if the timer has not been here yet:
  `hold` and `drop` send it off then and answer `sent`.
- **Timer**: every minute it calls the function, which reads one row and does nothing more unless something is due. What is
  due moves into the boxes in one transaction, then the phones are woken as with `wake`, then the letter is ticked off.
  The next run takes up whatever was left. If the timer is not heard of for 3 hours, new letters are refused (503 `timer`);
  the waiting ones still go, at least 3 minutes late, with somebody's ordinary message (one in 8 looks).
- **Limits**: 16 KB each, 26 days ahead, 3000 waiting altogether (48 MB at most), 200 from one network address
  (an IPv6 network of /64 counts as one). Both answer 507 `full`, and the app leaves the letter to Telegram.
- **What the server sees**: that something of some size will go into some box at some time, when it was put, changed or
  taken back, and from which address the request came. Not who wrote it, nor what it is.

### Cost

Request units, measured on a local YDB with 700-byte items; writes are added by the price list, because the database only
does them at the end of a transaction and does not report them. "Rare" = nothing is in the cache of the database and every
query has to be compiled (about 10 units each on the real one), which is how it mostly is here.

| What | in the cache | rare |
|---|---|---|
| a minute in which nothing is due | 1 | 1 |
| put a letter, change it, take it back | 8–12 | about 30 |
| ask about up to 100 letters | 1 per letter | about 10 |
| the time comes: one letter, one phone | about 30 | about 90 |
| each further letter of the same minute | about 11 | about 11 |

A month with an empty queue: 60 · 24 · 31 = 44 640 units, and 720 at most for noting that the timer was here: 4.5 % of the free
million, and as many calls of the function (of a free million as well). One letter from beginning to end is about 130 units, so
10 a day are 40 000 a month more. Every ordinary message costs 1/8 unit more than before.

### Putting it on the server

The apps may come later: the old ones do not notice the new function. Nothing is lost at any of these steps.

1. The way back first: Cloud Functions → `spider-relay` → Обзор → the version with the tag `$latest`: write down its ID and
   save its `index.py` in a file. It should be the same as the one in commit `fb003aa1`.
2. Zip `index.py` + `requirements.txt` and upload it as described under "To update" above: entry point `index.handler`,
   Python 3.12, 128 MB, 30 s, the same service account and environment variables as the version before.
   The table `later` is made at the first request.
3. Check that it answers (Git Bash; neither writes anything):
   `curl -d '{"op":"ping"}' https://functions.yandexcloud.net/d4e91natrhc78fg4tu0p` → `{"ok":true}`, and
   `curl -d '{"op":"held","own":["AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="]}' …` → `{"held":[null]}`.
4. The timer runs under a service account that may call functions. Make a new one for it in the folder `default`,
   `spider-timer`, with the single role `functions.functionInvoker`.
5. Cloud Functions → Триггеры → Создать триггер. Имя `spider-later`, тип **Таймер**, cron-выражение `* * * * ? *`
   (every minute), запускаемый ресурс **Функция**, функция `spider-relay`, тег `$latest`, сервисный аккаунт `spider-timer`,
   повторные запросы: 1 попытка, интервал 10 секунд, no dead letter queue. The same with the command line:

   ```
   yc serverless trigger create timer --name spider-later --cron-expression '* * * * ? *' \
     --invoke-function-id d4e91natrhc78fg4tu0p --invoke-function-tag '$latest' \
     --invoke-function-service-account-id <ID of spider-timer> --retry-attempts 1 --retry-interval 10s
   ```
6. A timer begins within 5 minutes. After that: the log of the function has a call every minute without errors, and in the
   database (YDB → `spider` → Навигация → SQL-запрос)
   `SELECT box, last, Length(live) AS timer FROM boxes WHERE box = "later"`
   shows `timer` = 4.
7. The next day: YDB → `spider` → Мониторинг, request units: about 1500 a day more than before.

### Taking it back

- **Only the timer** (something is wrong with the letters, or it costs too much): Триггеры → `spider-later` → Остановить
  (`yc serverless trigger pause spider-later`).
  Three hours later new letters are refused and the apps leave them to Telegram alone. The waiting ones go late, see above.
- **Everything**: stop the timer first, then upload the `index.py` saved in step 1 as a new version, with the same settings
  (a new version always gets the tag `$latest`). Everything else works as before; `hold`, `drop` and `held` answer
  400 `op`. The table `later` stays, the old version does not touch it, and nothing in it is sent or lost.
- **Back again**: the new version and the timer. What became due meanwhile goes out at the first run. If that is
  not wanted, take the waiting letters away first, while the timer is stopped and the old version is on:
  `DELETE FROM later WHERE at IS NOT NULL; UPSERT INTO boxes (box, last) VALUES ("later", 0ul), ("later-count", 0ul);`
  `UPDATE boxes SET last = 0ul WHERE box >= "later-from" AND box < "later-frop";`
  The same lines empty the queue if it is full of rubbish (507 `full`).

## API

```
POST {"op":"ping"}                                   -> {"ok":true}
POST {"op":"send","k":b64,"d":b64[,"ttl":days]}       -> {"seq":n}
POST {"op":"poll","boxes":[{"k":b64,"after":n},...]}  -> {"boxes":[{"last":n,"items":[{"s":n,"d":b64}],"live":[[age,b64],...],"upto":n}],"more":bool}
                                                        (up to 24 boxes; "upto": what was asked for has expired up to here)
POST {"op":"live","k":b64,"dev":hex,"d":b64}          -> {"ok":true}     (typing, "I have the chat open")
POST {"op":"reg","boxes":[k,...],"devs":[hex,...],"token":t}  -> {"ok":true}
POST {"op":"wake","k":b64,"dev":hex}                  -> {"woken":n}
POST {"op":"hold","own":b64(32),"v":n,"k":b64,"at":unix,"d":b64} -> {"state":"held","v":n,"at":unix,"ok":bool}
                                                        (a letter for later, or a change of it: the highest v counts; at <= now: send it now;
                                                        400 "time" = over 26 days, 413 = over 16 KB, 507 = full, 503 "timer" = no timer)
POST {"op":"drop","own":b64}                          -> {"state":"gone"}
POST {"op":"held","own":[b64,...]}                    -> {"held":[{"state":"held"|"sent"|"gone",...}|null,...]}   (up to 100)
                                                        (all three: {"state":"sent","seq":n,"v":n} once it is in its box, v = the version that went out)
POST ?op=put&o=<32 hex>&n=<chunk>  (raw bytes)        -> {"ok":true}     (507 = full)
POST ?op=get&o=<32 hex>&n=<chunk>                     -> raw bytes       (404 = gone)
```
