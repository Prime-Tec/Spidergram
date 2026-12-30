// Beside the app for Windows: its own test (src/spidergram/runtime/cross.test.ts) also learns to send a sticker on and to
// say which stickers it has. Changes the copy that pc.sh has brought, nothing in the repository of that app.
import { readFileSync, writeFileSync } from 'node:fs';

const file = process.argv[2];
let text = readFileSync(file, 'utf8').replaceAll('\r\n', '\n');

function put(before, add) {
  if (text.split(before).length !== 2) throw new Error(`not there once: ${before}`);
  text = text.replace(before, () => add + before);
}

put('  /** What has come for this person. */\n', `  /** What Telegram has under this address. */
  files = new Map<string, Uint8Array>();

  override call(from: Phone, method: string, params: any): unknown {
    if (method === 'downloadMedia') {
      const bytes = this.files.get(params.url);
      return bytes && { dataBlob: new Blob([bytes.slice()]), mimeType: 'application/octet-stream' };
    }
    if (method === 'sendMessage' && params.attachment) {
      const { text, attachment: { blobUrl, filename } } = params;
      this.sending = this.sending.then(async () => {
        const bytes = await (await fetch(blobUrl)).arrayBuffer();
        await board.add(\`telegram \${params.chat.id}\`, {
          from: from.uid.toString(), text, name: filename, file: Buffer.from(bytes).toString('base64'),
        });
      });
      return undefined;
    }
    return super.call(from, method, params);
  }

`);

put('    let phone: Phone | undefined;\n', `    const askFile = (url: string, body?: Uint8Array) => fetch(\`\${URL}\${url.slice(url.indexOf('?'))}\`, {
      method: 'POST', body: body as any,
    });
    mailbox.http.putBytes = async (url, data) => (await askFile(url, data)).status;
    mailbox.http.getBytes = async (url) => {
      const res = await askFile(url);
      if (!res.ok) throw new Error(\`file: \${res.status}\`);
      return new Uint8Array(await res.arrayBuffer());
    };
`);

put("        case 'look':\n", `        case 'forward sticker': {
          const from = chatWith(954009n);
          telegram.files.set('sticker88001', Buffer.from(more.sticker, 'base64'));
          telegram.files.set('sticker88001?size=f', Buffer.from(more.effect, 'base64'));
          phone!.win.onWorkerUpdate({ '@type': 'updateChat', id: from.id, chat: from } as any);
          await phone!.api('forwardMessages', {
            fromChat: from,
            toChat: phone!.peer,
            messages: [{
              id: 860,
              chatId: from.id,
              senderId: from.id,
              isOutgoing: false,
              date: now(),
              content: {
                sticker: {
                  mediaType: 'sticker',
                  id: '88001',
                  stickerSetInfo: { isMissing: true },
                  emoji: '🕷',
                  isLottie: true,
                  isVideo: false,
                  hasEffect: true,
                  width: 512,
                  height: 512,
                },
              },
            }],
          });
          return undefined;
        }
        case 'stickers': {
          const bytesOf = async (url: string) => {
            const res = await phone!.win.beforeCallApi('downloadMedia', [{ url, mediaFormat: 0 }] as any) as any;
            const blob = res.response?.dataBlob;
            if (!blob) return undefined;
            const data = new Uint8Array(await (typeof blob === 'string' ? await fetch(blob) : blob).arrayBuffer());
            return Buffer.from(unpackTgsIfGzip(data)).toString('base64');
          };
          const out = [];
          for (const { content: { sticker }, forwardInfo } of phone!.chat.values()) {
            if (!sticker) continue;
            out.push({
              emoji: sticker.emoji,
              isLottie: sticker.isLottie,
              hasEffect: Boolean(sticker.hasEffect),
              isForwarded: Boolean(forwardInfo),
              sticker: await bytesOf(\`sticker\${sticker.id}\`),
              effect: await bytesOf(\`sticker\${sticker.id}?size=f\`),
            });
          }
          return out;
        }
`);

for (const [was, is] of [
  ['    const act = async ({ what, text, at, me, other, isOnline }: any)', '    const act = async ({ what, text, at, me, other, isOnline, ...more }: any)'],
  ["} from './laterTestWorld';\n", "} from './laterTestWorld';\nimport { unpackTgsIfGzip } from '../core/stickers';\n"],
]) {
  if (text.split(was).length !== 2) throw new Error(`not there once: ${was}`);
  text = text.replace(was, () => is);
}
writeFileSync(file, text);
