/**
 * The app for Windows without its window: the same page (dist of the bench build) in Chrome.
 *   node pc_page.mjs smoke <out.png>            the first screen, a real number is refused, only test servers
 *   node pc_page.mjs login <phone> <out.png>    logs in with a made-up number (99966XYYYY)
 * PC_DIR: the repository of the app for Windows. PC_PROFILE: where the browser keeps the login.
 */
import fs from 'node:fs';
import { createRequire } from 'node:module';
import path from 'node:path';

const { chromium } = createRequire(path.resolve(process.env.PC_DIR, 'package.json'))('playwright-core');
const [what, ...args] = process.argv.slice(2);
const picture = args.at(-1);
const NET = '/tmp/lab/net.json'; // Chrome's own list of everything that was asked, the workers of the page included
const context = await chromium.launchPersistentContext(process.env.PC_PROFILE || '/tmp/lab/pc-profile', {
  channel: 'chrome', args: [`--log-net-log=${NET}`], viewport: { width: 1100, height: 760 }, locale: 'en-US',
});
const REAL = /yandexcloud|workers\.dev|github\.com|\/apiws(?!_test)|\/apiw1(?!_test)/;
const page = context.pages()[0] || await context.newPage();
const logs = [];
page.on('console', (m) => logs.push(m.text()));

let failed = 0;
let passed = 0;
function check(name, ok, more = '') {
  console.log(`${ok ? 'OK' : 'FAIL'} pc: ${name} ${ok ? '' : more}`);
  if (ok) passed++; else failed++;
}

async function typePhone(phone) {
  const field = page.locator('#sign-in-phone-number');
  if (!await field.isVisible().catch(() => false)) {
    await page.getByRole('button', { name: /phone/i }).first().click({ timeout: 60_000 });
  }
  await field.waitFor({ timeout: 30_000 });
  await field.fill('');
  await field.pressSequentially(`+${phone}`, { delay: 40 });
  await page.locator('#auth-phone-number-form button[type=submit]').click({ timeout: 15_000 });
}

try {
  await page.goto('http://127.0.0.1:1234/');
  await page.locator('#auth-qr-form, #auth-phone-number-form').first().waitFor({ timeout: 90_000 });
  check('the login screen opens', true);
  if (what === 'smoke') {
    await typePhone('79990000000');
    await page.waitForTimeout(3000);
    check('a real number is refused', logs.some((l) => l.includes('spidergram-testlab-build')), logs.slice(-5).join(' | '));
    const answer = await page.evaluate(() => fetch('http://127.0.0.1:8099/', {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: '{"op":"ping"}',
    }).then((r) => r.json()).catch(String));
    check('the page reaches the mailbox server of the bench', answer.ok === true, String(answer));
    check('no code is asked for', !await page.locator('#sign-in-code').isVisible());
  } else {
    const [phone] = args;
    if (!/^99966[123]\d{4}$/.test(phone)) throw new Error('only made-up numbers');
    await typePhone(phone);
    await page.locator('#sign-in-code').waitFor({ timeout: 60_000 });
    const authBefore = await page.evaluate(() => {
      const g = window.__spiderLab?.getGlobal?.();
      const a = g?.auth;
      return a ? {
        state: a.state,
        phoneNumber: a.phoneNumber,
        codeLength: a.codeLength,
        isCodeViaApp: a.isCodeViaApp,
        errorKey: a.errorKey,
        isTestServer: g?.config?.isTestServer,
      } : null;
    });
    const codeLen = (authBefore && authBefore.codeLength >= 5 && authBefore.codeLength <= 6) ? authBefore.codeLength : 5;
    console.log('pc login code screen:', JSON.stringify(authBefore), 'typing len=', codeLen);
    await page.locator('#sign-in-code').click();
    await page.locator('#sign-in-code').pressSequentially(phone[5].repeat(codeLen), { delay: 80 });
    const name = page.locator('#registration-first-name');
    const pwd = page.locator('#sign-in-password');
    const chats = page.locator('#LeftColumn');
    const deadline = Date.now() + 45_000;
    let outcome = '';
    while (Date.now() < deadline) {
      if (await chats.isVisible().catch(() => false)) { outcome = 'chats'; break; }
      if (await name.isVisible().catch(() => false)) { outcome = 'register'; break; }
      if (await pwd.isVisible().catch(() => false)) { outcome = 'password'; break; }
      const st = await page.evaluate(() => {
        const g = window.__spiderLab?.getGlobal?.();
        const a = g?.auth;
        return a ? {
          state: a.state,
          phoneNumber: a.phoneNumber,
          codeLength: a.codeLength,
          errorKey: a.errorKey,
          isLoading: a.isLoading,
          isTestServer: g?.config?.isTestServer,
          inputVal: document.querySelector('#sign-in-code')?.value,
        } : null;
      }).catch(() => null);
      if (st && st.errorKey && !st.isLoading) {
        throw new Error(`AUTH_ERROR: ${JSON.stringify(st)} | console=${logs.slice(-15).join(' | ')}`);
      }
      await page.waitForTimeout(500);
    }
    if (!outcome) {
      const authAfter = await page.evaluate(() => {
        const g = window.__spiderLab?.getGlobal?.();
        const a = g?.auth;
        return {
          auth: a ? { state: a.state, phoneNumber: a.phoneNumber, codeLength: a.codeLength, errorKey: a.errorKey, isLoading: a.isLoading } : null,
          inputVal: document.querySelector('#sign-in-code')?.value,
          body: (document.body.innerText || '').slice(0, 400),
        };
      }).catch(String);
      throw new Error(`TIMEOUT waiting after code | authAfter=${JSON.stringify(authAfter)}`);
    }
    if (outcome === 'password') {
      throw new Error('2FA_REQUIRED');
    }
    if (outcome === 'register') {
      await name.click();
      await name.pressSequentially('Lab', { delay: 40 });
      const submit = page.locator('#auth-registration-form button[type=submit]');
      await submit.waitFor({ timeout: 15_000 });
      await submit.click();
      await chats.waitFor({ timeout: 60_000 });
    }
    const hasBridge = await page.evaluate(() => Boolean(window.__spiderLab));
    check('logged in on the test servers', true);
    check('live test bridge is available', hasBridge);
  }
} catch (e) {
  check(`${what} to its end`, false, String(e).slice(0, 600));
}
await page.screenshot({ path: picture }).catch(() => undefined);
await context.close();
const urls = [...new Set(fs.readFileSync(NET, 'utf8').match(/(?:wss?|https?):\/\/[^"\\\s]+/g) || [])];
const tgUrls = urls.filter((u) => /telegram/.test(u));
console.log('pc net telegram urls:', tgUrls.join(' '));
const bad = urls.filter((u) => REAL.test(u));
check('no real server was asked', !bad.length, bad.join(' '));
check('the test servers were asked', urls.some((u) => /\/apiw(s|1)_test/.test(u)));
console.log(`== passed ${passed}, failed ${failed}`);
process.exit(failed ? 1 : 0);
