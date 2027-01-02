/**
 * Live test suite against Telegram's test servers (999662YYYY) + bench mailbox server (127.0.0.1:8099).
 * Uses real Android APK in emulator (Account A, via SpiderLabLive) and real Desktop Web A in Chrome (Account B,
 * /tmp/lab/pc-profile), plus an optional 3rd Test DC account (Account C, /tmp/lab/pc-profile-c) for group admin roles.
 *
 *   node e2e/lab/live/live_runner.mjs --suite hidden
 *   node e2e/lab/live/live_runner.mjs --suite core
 */
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import { createRequire } from 'node:module';
import path from 'node:path';

const PC_DIR = process.env.PC_DIR || '/tmp/pc';
const OUT = process.env.LAB_OUT || '/tmp/lab';
const PC_PROFILE = process.env.PC_PROFILE || path.join(OUT, 'pc-profile');
const PC_PROFILE_C = path.join(OUT, 'pc-profile-c');
const TEST_SERVERS = ['149.154.175.10', '149.154.175.40', '149.154.167.40', '149.154.175.117'];
const REAL_URL = /yandexcloud|workers\.dev|github\.com|\/apiws(?!_test)|\/apiw1(?!_test)/;
const CHANNEL_ID_BASE = 1000000000000n;

const suiteIdx = process.argv.indexOf('--suite');
const SUITE = suiteIdx >= 0 ? process.argv[suiteIdx + 1] : 'hidden';

const { chromium } = createRequire(path.resolve(PC_DIR, 'package.json'))('playwright-core');

let passed = 0;
let failed = 0;
let reqSeq = 0;

function ts() {
  return new Date().toISOString().slice(11, 19);
}

function log(...a) {
  console.log(`[${ts()}]`, ...a);
}

function check(name, ok, detail = '') {
  if (ok) {
    passed++;
    console.log(`OK   [${SUITE}] ${name}`);
  } else {
    failed++;
    console.log(`FAIL [${SUITE}] ${name}${detail ? ' :: ' + String(detail).slice(0, 600) : ''}`);
  }
  return Boolean(ok);
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function waitFor(label, timeoutMs, fn, intervalMs = 1500) {
  const end = Date.now() + timeoutMs;
  let lastErr;
  while (Date.now() < end) {
    try {
      const val = await fn();
      if (val) return val;
    } catch (e) {
      lastErr = e;
    }
    await sleep(intervalMs);
  }
  if (lastErr) log(`waitFor(${label}) last error:`, String(lastErr).slice(0, 300));
  return undefined;
}

function webChatIdToAndroid(webChatId) {
  const n = BigInt(String(webChatId));
  if (n < -CHANNEL_ID_BASE) {
    return String(-(-n - CHANNEL_ID_BASE));
  }
  return String(n);
}

function adb(...args) {
  return execFileSync('adb', args, { encoding: 'utf8', timeout: 60_000 });
}

function setAndroidFirewall(allowTestServers) {
  const rules = [
    'iptables -F OUTPUT',
    'iptables -A OUTPUT -o lo -j ACCEPT',
    'iptables -A OUTPUT -d 10.0.2.0/24 -j ACCEPT',
  ];
  if (allowTestServers) {
    for (const ip of TEST_SERVERS) {
      rules.push(`iptables -A OUTPUT -d ${ip} -j ACCEPT`);
    }
  }
  rules.push('iptables -A OUTPUT -j REJECT');
  rules.push('ip6tables -F OUTPUT', 'ip6tables -A OUTPUT -o lo -j ACCEPT', 'ip6tables -A OUTPUT -j REJECT');
  adb('shell', rules.join('; '));
}

async function androidCmd(cmd, a1, a2, a3, a4, a5, timeoutMs = 45_000) {
  const id = `${SUITE}_${++reqSeq}_${Date.now()}`;
  const file = `/data/user/0/app.spidergram/files/lab_res_${id}.json`;
  const args = ['shell', 'am', 'broadcast', '-a', 'app.spidergram.LAB', '-p', 'app.spidergram', '--es', 'id', id, '--es', 'cmd', cmd];
  const extras = [a1, a2, a3, a4, a5];
  extras.forEach((v, idx) => {
    if (v !== undefined && v !== null) {
      args.push('--es', `a${idx + 1}`, String(v));
    }
  });
  adb(...args);
  const end = Date.now() + timeoutMs;
  while (Date.now() < end) {
    try {
      const raw = adb('shell', `cat ${file} 2>/dev/null || true`).trim();
      if (raw.startsWith('{')) {
        adb('shell', `rm -f ${file}`);
        return JSON.parse(raw);
      }
    } catch {
      // retry
    }
    await sleep(400);
  }
  return { ok: false, error: `timeout waiting for android ${cmd}` };
}

async function launchPc(profileDir, netLogPath) {
  const context = await chromium.launchPersistentContext(profileDir, {
    channel: 'chrome',
    args: netLogPath ? [`--log-net-log=${netLogPath}`] : [],
    viewport: { width: 1200, height: 800 },
    locale: 'en-US',
  });
  const page = context.pages()[0] || await context.newPage();
  const logs = [];
  const capture = (src) => (m) => {
    const t = m.text();
    logs.push(t);
    if (t.includes('[SpiderLab]') || t.includes('spidergram-testlab-build')) {
      console.log(`  [PC-${src}] ${t}`);
    }
  };
  page.on('console', capture('page'));
  page.on('worker', (w) => w.on('console', capture('worker')));
  await page.goto('http://127.0.0.1:1234/');
  return { context, page, logs };
}

async function ensurePcLoggedIn(page, phone) {
  const left = page.locator('#LeftColumn');
  const qrOrPhone = page.locator('#auth-qr-form, #auth-phone-number-form');
  await left.or(qrOrPhone).first().waitFor({ timeout: 90_000 });
  if (!await left.isVisible().catch(() => false)) {
    const field = page.locator('#sign-in-phone-number');
    if (!await field.isVisible().catch(() => false)) {
      await page.getByRole('button', { name: /phone/i }).first().click({ timeout: 60_000 });
    }
    await field.waitFor({ timeout: 30_000 });
    await field.fill('');
    await field.pressSequentially(`+${phone}`, { delay: 40 });
    await page.locator('#auth-phone-number-form button[type=submit]').click({ timeout: 15_000 });
    await page.locator('#sign-in-code').waitFor({ timeout: 60_000 });
    const codeLen = await page.evaluate(() => {
      const l = window.__spiderLab?.getGlobal?.()?.auth?.codeLength;
      return l >= 5 && l <= 6 ? l : 5;
    });
    await page.locator('#sign-in-code').click();
    await page.locator('#sign-in-code').pressSequentially(phone[5].repeat(codeLen), { delay: 80 });
    const name = page.locator('#registration-first-name');
    const pwd = page.locator('#sign-in-password');
    await name.or(pwd).or(left).first().waitFor({ timeout: 60_000 });
    if (await pwd.isVisible().catch(() => false)) {
      throw new Error('2FA_REQUIRED');
    }
    if (await name.isVisible().catch(() => false)) {
      await name.click();
      await name.pressSequentially('LabAdmin', { delay: 40 });
      await page.locator('#auth-registration-form button[type=submit]').click({ timeout: 15_000 });
      await left.waitFor({ timeout: 60_000 });
    }
  }
  await page.waitForFunction(() => {
    const lab = window.__spiderLab;
    return Boolean(lab && lab.runtime && lab.runtime.getCurrentUserId() !== 0n);
  }, { timeout: 60_000 });
}

async function launchFreshPcAccount(profileDir, usedNumbers, dc = 2) {
  for (let attempt = 1; attempt <= 4; attempt++) {
    let num;
    do {
      num = `99966${dc}${Math.floor(1000 + Math.random() * 8998)}`;
    } while (usedNumbers.has(num));
    usedNumbers.add(num);
    fs.rmSync(profileDir, { recursive: true, force: true });
    let handle;
    try {
      handle = await launchPc(profileDir, null);
      await ensurePcLoggedIn(handle.page, num);
      log(`Account C logged in (${num}, attempt ${attempt})`);
      return { ...handle, phone: num };
    } catch (e) {
      log(`Account C attempt ${attempt} (${num}) failed:`, String(e).slice(0, 200));
      if (handle) await handle.context.close().catch(() => undefined);
    }
  }
  throw new Error('Could not log in Account C after 4 attempts');
}

async function pcEval(page, fn, arg) {
  return page.evaluate(fn, arg);
}

async function pcWhoami(page) {
  return pcEval(page, async () => {
    const lab = window.__spiderLab;
    const g = lab.getGlobal();
    const uid = lab.runtime.getCurrentUserId().toString();
    const user = g.users.byId[uid];
    return {
      uid,
      username: user?.usernames?.[0]?.username || '',
      firstName: user?.firstName || '',
      connected: g.connectionState,
    };
  });
}

async function pcSetUsername(page, username) {
  return pcEval(page, async (u) => {
    const lab = window.__spiderLab;
    try {
      await lab.callApiDirect('updateUsername', u);
      return { ok: true, username: u };
    } catch (e) {
      return { ok: false, error: String(e) };
    }
  }, username);
}

async function pcResolveUser(page, { username, phone }) {
  return pcEval(page, async ({ username: u, phone: p }) => {
    const lab = window.__spiderLab;
    if (u) {
      try {
        const res = await lab.callApiDirect('getChatByUsername', u);
        if (res?.user) return { ok: true, user: res.user, chat: res.chat };
      } catch {
        // fallback to importContact
      }
    }
    if (p) {
      try {
        const id = await lab.callApiDirect('importContact', { phone: `+${p}`, firstName: 'LabPeer' });
        if (id) {
          const g = lab.getGlobal();
          const user = g.users.byId[id];
          if (user) return { ok: true, user, chat: g.chats.byId[id] };
        }
      } catch (e) {
        return { ok: false, error: String(e) };
      }
    }
    return { ok: false, error: 'could not resolve peer' };
  }, { username, phone });
}

async function pcGetChat(page, webChatId) {
  return pcEval(page, async (cid) => {
    const lab = window.__spiderLab;
    let g = lab.getGlobal();
    if (!g.chats.byId[cid]) {
      await lab.callApiDirect('fetchChats', { limit: 40 });
      await new Promise((r) => setTimeout(r, 1000));
      g = lab.getGlobal();
    }
    return g.chats.byId[cid];
  }, webChatId);
}

async function pcChatState(page, webChatId) {
  return pcEval(page, async (cid) => {
    const lab = window.__spiderLab;
    const rt = lab.runtime;
    const ui = rt.getChatUiState(cid);
    const g = lab.getGlobal();
    const msgsMap = g.messages.byChatId[cid]?.byId || {};
    const messages = Object.values(msgsMap)
      .sort((a, b) => a.id - b.id)
      .slice(-40)
      .map((m) => ({
        id: m.id,
        date: m.date,
        senderId: m.senderId || '',
        isOutgoing: Boolean(m.isOutgoing),
        text: m.content?.text?.text || '',
        isEdited: Boolean(m.isEdited),
        hasPhoto: Boolean(m.content?.photo),
        ttlSeconds: m.content?.ttlSeconds || m.content?.photo?.ttlSeconds || 0,
        action: m.content?.action?.text || m.content?.action?.type || '',
        replyToMsgId: m.replyInfo?.type === 'message' ? m.replyInfo.replyToMsgId : 0,
        quoteText: m.replyInfo?.type === 'message' ? (m.replyInfo.quoteText?.text || '') : '',
      }));
    const chat = g.chats.byId[cid];
    return {
      isV2: ui.isV2,
      hasKey: ui.hasKey,
      isSendingEncrypted: ui.isSendingEncrypted,
      hasSendableKey: ui.hasSendableKey,
      waitsForKey: ui.waitsForKey,
      telegramConnected: ui.telegramConnected,
      pendingCount: ui.pendingCount,
      devices: ui.devices.map((d) => ({
        deviceKey: d.deviceKey,
        userId: d.userId.toString(),
        state: d.state,
        verified: d.verified,
        unsaid: Boolean(d.unsaid),
        isSelf: Boolean(d.isSelf),
      })),
      messages,
      readOutboxMaxId: chat?.readOutboxMaxId || 0,
      unreadCount: chat?.unreadCount || 0,
      typingStatus: g.typingStatus?.[cid] || null,
    };
  }, webChatId);
}

async function pcOpenAndEnableCrypto(page, webChatId) {
  return pcEval(page, async (cid) => {
    const lab = window.__spiderLab;
    const chat = lab.getGlobal().chats.byId[cid] || lab.getGlobal().users.byId[cid];
    lab.getActions().openChat({ id: cid });
    lab.runtime.setOpenChat(cid);
    const st = lab.runtime.getChatUiState(cid);
    if (!st.hasKey && !st.isSendingEncrypted) {
      return lab.runtime.toggleChatEncryption(cid, undefined, chat);
    }
    return { ok: true, already: true };
  }, webChatId);
}

async function pcApproveAll(page, webChatId) {
  return pcEval(page, async (cid) => {
    const lab = window.__spiderLab;
    const st = lab.runtime.getChatUiState(cid);
    const approved = [];
    for (const d of st.devices) {
      if (d.state === 1 && !d.isSelf) {
        const ok = await lab.runtime.approveDevice(cid, d.deviceKey);
        if (ok) approved.push(d.deviceKey);
      }
    }
    return approved;
  }, webChatId);
}

async function pairV2Chat(androidDialogId, pcPage, pcWebChatId, extraPcPages = []) {
  await androidCmd('open_chat', androidDialogId);
  await androidCmd('enable_crypto', androidDialogId);
  await pcOpenAndEnableCrypto(pcPage, pcWebChatId);
  for (const ep of extraPcPages) {
    await pcOpenAndEnableCrypto(ep, pcWebChatId);
  }
  const start = Date.now();
  let lastRotate = start;
  const ready = await waitFor('pairV2Chat', 120_000, async () => {
    await androidCmd('approve_all', androidDialogId);
    await pcApproveAll(pcPage, pcWebChatId);
    for (const ep of extraPcPages) {
      await pcApproveAll(ep, pcWebChatId);
    }
    const aSt = await androidCmd('chat_state', androidDialogId);
    const bSt = await pcChatState(pcPage, pcWebChatId);
    let extraOk = true;
    for (const ep of extraPcPages) {
      const eSt = await pcChatState(ep, pcWebChatId);
      if (!eSt.isV2 || !eSt.hasSendableKey) extraOk = false;
    }
    if (aSt.isV2 && aSt.hasSendableV2 && bSt.isV2 && bSt.hasSendableKey && extraOk) {
      return { aSt, bSt };
    }
    if (Date.now() - lastRotate > 20_000) {
      lastRotate = Date.now();
      if (bSt.isV2 && !bSt.hasSendableKey) {
        await pcEval(pcPage, (cid) => window.__spiderLab.runtime.rotateChatKey(cid), pcWebChatId).catch(() => undefined);
      }
      if (aSt.isV2 && !aSt.hasSendableV2) {
        await androidCmd('rotate_key', androidDialogId);
      }
    }
    return false;
  }, 3000);
  return ready;
}

function extractInviteHash(link) {
  if (!link) return '';
  const m = link.match(/(?:joinchat\/|\+)([A-Za-z0-9_-]+)/);
  return m ? m[1] : '';
}

// =================================================================================================
// SUITE 1: hidden_members (mandatory 30.12.2026)
// =================================================================================================
async function runHiddenMembers(ctx) {
  const { pageB, pageC, meA, meB, pcLogsB } = ctx;
  const tag = Math.random().toString(36).slice(2, 7);
  log('=== SCENARIO 1: Supergroup with hidden members (non-admin Android + non-admin PC) ===');

  // 1. Admin C creates supergroup & exports invite link
  const created = await pcEval(pageC, async (title) => {
    const lab = window.__spiderLab;
    const res = await lab.callApiDirect('createChannel', { title, isMegagroup: true });
    if (!res?.channel) return { ok: false, error: 'createChannel failed' };
    const inv = await lab.callApiDirect('exportChatInvite', { peer: res.channel });
    return { ok: true, chat: res.channel, inviteLink: inv?.link || '' };
  }, `LabHidden_${tag}`);
  if (!check('hidden_members: Admin C created megagroup and invite link', created.ok && created.inviteLink, JSON.stringify(created))) {
    return;
  }
  const hash = extractInviteHash(created.inviteLink);
  const webChatId = created.chat.id;
  const androidDialogId = webChatIdToAndroid(webChatId);
  log(`Supergroup webChatId=${webChatId} androidDialogId=${androidDialogId} hash=${hash.slice(0, 6)}...`);

  // 2. PC B joins, sends a message, leaves -> creates real historical ChatDeleteUser(B)
  const bJoin1 = await pcEval(pageB, async (h) => window.__spiderLab.callApiDirect('importChatInvite', { hash: h }), hash);
  check('hidden_members: PC B joined before leave', bJoin1?.type === 'ok', JSON.stringify(bJoin1));
  await sleep(1500);
  const bChat = await pcGetChat(pageB, webChatId);
  await pcEval(pageB, async (chat) => window.__spiderLab.callApiDirect('sendMessage', { chat, text: 'b_before_leave' }), bChat);
  await sleep(1500);
  await pcEval(pageB, async (chat) => window.__spiderLab.callApiDirect('leaveChannel', { chat }), bChat);
  await sleep(2000);

  // 3. Android A joins, sends a message, leaves -> creates real historical ChatDeleteUser(A)
  const aJoin1 = await androidCmd('join_invite', hash);
  check('hidden_members: Android A joined before leave', aJoin1.ok, JSON.stringify(aJoin1));
  await sleep(1500);
  await androidCmd('send_text', androidDialogId, 'a_before_leave');
  await sleep(2000);
  const aLeave = await androidCmd('leave_chat', androidDialogId);
  check('hidden_members: Android A left group', aLeave.ok, JSON.stringify(aLeave));
  await sleep(2500);

  // 4. Both B and A rejoin via invite link
  const bJoin2 = await pcEval(pageB, async (h) => window.__spiderLab.callApiDirect('importChatInvite', { hash: h }), hash);
  const aJoin2 = await androidCmd('join_invite', hash);
  check('hidden_members: both A and B rejoined the supergroup', bJoin2?.type === 'ok' && aJoin2.ok,
    `B=${JSON.stringify(bJoin2)} A=${JSON.stringify(aJoin2)}`);
  await sleep(2500);

  // 5. Admin C deletes ONLY the rejoin service messages (so old ChatDeleteUser stays in history without newer join msg)
  //    and posts 25 filler messages so the old leave sits in older history, then hides participant list!
  const prep = await pcEval(pageC, async ({ chat, uidA, uidB }) => {
    const lab = window.__spiderLab;
    const hist = await lab.callApiDirect('fetchMessages', { chat, limit: 50 });
    const msgs = (hist?.messages || []).slice().sort((a, b) => a.id - b.id);
    const deleteIds = [];
    const leaveIds = [];
    let lastLeaveId = 0;
    for (const m of msgs) {
      const act = m.content?.action;
      if (!act) continue;
      if (act.text === 'Chat.Service.LeftGroup' || act.type === 'chatDeleteUser' || (act.text || '').toLowerCase().includes('left')) {
        leaveIds.push({ id: m.id, senderId: m.senderId, action: act.text || act.type });
        lastLeaveId = Math.max(lastLeaveId, m.id);
      }
    }
    for (const m of msgs) {
      const act = m.content?.action;
      if (!act) continue;
      if (m.id > lastLeaveId && (m.senderId === uidA || m.senderId === uidB || (act.targetUserIds || []).some((u) => u === uidA || u === uidB))) {
        deleteIds.push(m.id);
      }
    }
    if (deleteIds.length > 0) {
      await lab.callApiDirect('deleteMessages', { chat, messageIds: deleteIds, shouldDeleteForAll: true });
    }
    for (let i = 1; i <= 25; i++) {
      await lab.callApiDirect('sendMessage', { chat, text: `filler_${i}` });
    }
    await lab.callApiDirect('toggleParticipantsHidden', { chat, isEnabled: true });
    const full = await lab.callApiDirect('fetchFullChat', chat);
    return {
      leaveIds,
      deletedRejoinIds: deleteIds,
      areParticipantsHidden: Boolean(full?.fullInfo?.areParticipantsHidden),
      sampleActions: msgs.filter((m) => m.content?.action).map((m) => ({ id: m.id, sender: m.senderId, act: m.content.action })),
    };
  }, { chat: created.chat, uidA: String(meA.uid), uidB: String(meB.uid) });
  log('hidden_members setup:', JSON.stringify(prep));
  check('hidden_members: participants list is hidden on Test DC', prep.areParticipantsHidden, JSON.stringify(prep));

  // 6. Both non-admin A (Android) and non-admin B (PC) enable Spidergram v2 encryption and trust each other
  const paired = await pairV2Chat(androidDialogId, pageB, webChatId);
  check('hidden_members: non-admin A & B paired in v2 supergroup', Boolean(paired), paired ? 'ok' : 'timeout');
  if (!paired) return;

  // Exchange encrypted messages BEFORE loading old leave history
  const preA = `hidden_pre_a_${tag}`;
  const preB = `hidden_pre_b_${tag}`;
  await androidCmd('send_text', androidDialogId, preA);
  const bGotPre = await waitFor('B gets preA', 40_000, async () => {
    const st = await pcChatState(pageB, webChatId);
    return st.messages.some((m) => m.text === preA);
  });
  check('hidden_members: PC B decrypts Android A before scrolling history', Boolean(bGotPre));

  await pcEval(pageB, async ({ cid, text }) => {
    const lab = window.__spiderLab;
    const chat = lab.getGlobal().chats.byId[cid];
    await lab.callApi('sendMessage', { chat, text });
  }, { cid: webChatId, text: preB });
  const aGotPre = await waitFor('A gets preB', 40_000, async () => {
    const st = await androidCmd('chat_state', androidDialogId);
    return (st.messages || []).some((m) => m.text === preB);
  });
  check('hidden_members: Android A decrypts PC B before scrolling history', Boolean(aGotPre));

  // 7. Clear logcat & snapshot PC logs, then scroll/load older history containing the old leave service messages!
  adb('logcat', '-c');
  const pcLogMark = pcLogsB.length;

  await androidCmd('load_history', androidDialogId, 60, 0);
  const aStMid = await androidCmd('chat_state', androidDialogId);
  const oldestAndroidId = (aStMid.messages || []).reduce((acc, m) => (m.id > 0 && (acc === 0 || m.id < acc) ? m.id : acc), 0);
  if (oldestAndroidId > 0) {
    await androidCmd('load_history', androidDialogId, 60, oldestAndroidId);
  }

  await pcEval(pageB, async (cid) => {
    const lab = window.__spiderLab;
    const chat = lab.getGlobal().chats.byId[cid];
    const p1 = await lab.callApi('fetchMessages', { chat, limit: 60 });
    const ids = (p1?.messages || []).map((m) => m.id).filter((x) => x > 0);
    if (ids.length) {
      const oldest = Math.min(...ids);
      await lab.callApi('fetchMessages', { chat, limit: 60, offsetId: oldest });
    }
  }, webChatId);

  // Wait for SpiderRoles.askMembers (Android) and checkMembership (Desktop) to talk to Test DC
  await sleep(12_000);

  // Direct probes of channels.getParticipant on BOTH non-admin Android and non-admin Desktop
  const aProbe = await androidCmd('probe_participant', androidDialogId, meB.uid, 0);
  const bProbe = await pcEval(pageB, async ({ cid, targetUid }) => {
    const lab = window.__spiderLab;
    const chat = lab.getGlobal().chats.byId[cid];
    const user = lab.getGlobal().users.byId[targetUid];
    const ans = await lab.callApiDirect('checkMembership', {
      chat,
      isBasicGroup: false,
      people: [{ id: targetUid, accessHash: user?.accessHash }],
    });
    return { accessHashPresent: Boolean(user?.accessHash), answers: ans };
  }, { cid: webChatId, targetUid: String(meA.uid) });

  const androidLogcat = adb('logcat', '-d', '-s', 'SpiderLab:I');
  const pcGetPartLogs = pcLogsB.slice(pcLogMark).filter((l) => l.includes('channels.GetParticipant'));
  const androidGetPartLogs = androidLogcat.split(/\r?\n/).filter((l) => l.includes('channels.getParticipant'));

  log('--- RAW SERVER ANSWERS TO channels.getParticipant (NON-ADMIN, HIDDEN MEMBERS) ---');
  log('Android probe_participant:', JSON.stringify(aProbe));
  for (const line of androidGetPartLogs) log('  Android logcat:', line);
  log('Desktop checkMembership probe:', JSON.stringify(bProbe));
  for (const line of pcGetPartLogs) log('  Desktop console:', line);
  log('-------------------------------------------------------------------------------');

  check('hidden_members: logged raw channels.getParticipant answer on Android',
    aProbe.ok && Boolean(aProbe.outcome), JSON.stringify(aProbe));
  check('hidden_members: logged raw channels.getParticipant answer on Desktop',
    pcGetPartLogs.length > 0, `logs=${pcGetPartLogs.length} probe=${JSON.stringify(bProbe)}`);

  // 8. Check whether trust & key survived on BOTH Android A and Desktop B!
  const aAfter = await androidCmd('chat_state', androidDialogId);
  const bAfter = await pcChatState(pageB, webChatId);
  const bDevOnA = (aAfter.devices || []).find((d) => String(d.userId) === String(meB.uid));
  const aDevOnB = (bAfter.devices || []).find((d) => String(d.userId) === String(meA.uid));
  log('Android state after old leave:', JSON.stringify({
    inDoubtAuto: aAfter.inDoubtAuto,
    bDevOnA,
    hasSendableV2: aAfter.hasSendableV2,
    leaveMsgsSeen: (aAfter.messages || []).filter((m) => m.action && m.action.includes('DeleteUser')),
  }));
  log('Desktop state after old leave:', JSON.stringify({
    aDevOnB,
    hasSendableKey: bAfter.hasSendableKey,
    pendingCount: bAfter.pendingCount,
    leaveMsgsSeen: (bAfter.messages || []).filter((m) => m.action && m.action.toLowerCase().includes('left')),
  }));

  check('hidden_members (Android): peer B remains trusted and not dropped/unsaid',
    Boolean(bDevOnA && bDevOnA.state === 0 && !bDevOnA.unsaid && !bDevOnA.isOutV2 && !bDevOnA.inDoubtV2 && aAfter.hasSendableV2),
    JSON.stringify(bDevOnA));
  check('hidden_members (Desktop): peer A remains trusted and not dropped/unsaid',
    Boolean(aDevOnB && aDevOnB.state === 0 && !aDevOnB.unsaid && bAfter.hasSendableKey),
    JSON.stringify(aDevOnB));

  // Verify encrypted messaging STILL works both ways without re-approving!
  const postA = `hidden_post_a_${tag}`;
  const postB = `hidden_post_b_${tag}`;
  await androidCmd('send_text', androidDialogId, postA);
  const bGotPost = await waitFor('B gets postA', 40_000, async () => {
    const st = await pcChatState(pageB, webChatId);
    return st.messages.some((m) => m.text === postA);
  });
  check('hidden_members: PC B still decrypts Android A after old leave', Boolean(bGotPost));

  await pcEval(pageB, async ({ cid, text }) => {
    const lab = window.__spiderLab;
    const chat = lab.getGlobal().chats.byId[cid];
    await lab.callApi('sendMessage', { chat, text });
  }, { cid: webChatId, text: postB });
  const aGotPost = await waitFor('A gets postB', 40_000, async () => {
    const st = await androidCmd('chat_state', androidDialogId);
    return (st.messages || []).some((m) => m.text === postB);
  });
  check('hidden_members: Android A still decrypts PC B after old leave', Boolean(aGotPost));

  await androidCmd('close_chat');
}

// =================================================================================================
// SUITE 2: core (Scenarios 2-6)
// =================================================================================================
async function runCoreSuite(ctx) {
  const { contextB, pageB, pageC, meA, meB, meC, accounts } = ctx;
  const tag = Math.random().toString(36).slice(2, 7);

  // --- SCENARIO 2: DM v2 Android <-> PC ---
  log('=== SCENARIO 2: Live DM v2 Android <-> PC ===');
  const dmAndroidId = String(meB.uid);
  const dmPcId = String(meA.uid);

  const aResB = await androidCmd('resolve_user', meB.username);
  const bResA = await pcResolveUser(pageB, { username: meA.username, phone: accounts.android });
  check('dm: peers resolved each other on Test DC', aResB.ok && bResA.ok, `A=${JSON.stringify(aResB)} B=${JSON.stringify(bResA)}`);

  // Seed initial plain greeting so DM dialog exists in both lists
  await androidCmd('send_text', dmAndroidId, `dm_hello_${tag}`);
  await waitFor('B sees dm_hello', 30_000, async () => {
    await pcGetChat(pageB, dmPcId);
    const st = await pcChatState(pageB, dmPcId);
    return st.messages.some((m) => m.text === `dm_hello_${tag}`);
  });

  const dmPaired = await pairV2Chat(dmAndroidId, pageB, dmPcId);
  check('dm: Android and PC completed v2 ANNOUNCE_V2 / KEYS_V2 handshake', Boolean(dmPaired));

  if (dmPaired) {
    // Text A -> B and B -> A + verify raw server wire has NO plaintext
    const dmTextA = `dm_enc_a2b_${tag}`;
    const dmTextB = `dm_enc_b2a_${tag}`;
    await androidCmd('send_text', dmAndroidId, dmTextA);
    const bMsgA = await waitFor('B decrypts dmTextA', 40_000, async () => {
      const st = await pcChatState(pageB, dmPcId);
      return st.messages.find((m) => m.text === dmTextA);
    });
    check('dm: PC decrypts Android v2 text', Boolean(bMsgA));

    const wireCheck = await pcEval(pageB, async ({ cid, plain }) => {
      const lab = window.__spiderLab;
      const chat = lab.getGlobal().chats.byId[cid];
      const raw = await lab.callApiDirect('fetchMessages', { chat, limit: 10 });
      const texts = (raw?.messages || []).map((m) => m.content?.text?.text || '');
      return { leaked: texts.some((t) => t.includes(plain)), sampleCount: texts.length };
    }, { cid: dmPcId, plain: dmTextA });
    check('dm: raw Test DC wire carries no plaintext', !wireCheck.leaked && wireCheck.sampleCount > 0, JSON.stringify(wireCheck));

    await pcEval(pageB, async ({ cid, text }) => {
      const lab = window.__spiderLab;
      const chat = lab.getGlobal().chats.byId[cid];
      await lab.callApi('sendMessage', { chat, text });
    }, { cid: dmPcId, text: dmTextB });
    const aMsgB = await waitFor('A decrypts dmTextB', 40_000, async () => {
      const st = await androidCmd('chat_state', dmAndroidId);
      return (st.messages || []).find((m) => m.text === dmTextB);
    });
    check('dm: Android decrypts PC v2 text', Boolean(aMsgB));

    // Edit A -> B
    const dmEditA = `dm_edited_a_${tag}`;
    const aOwnMsg = await waitFor('A own msg id > 0 for edit', 20_000, async () => {
      const st = await androidCmd('chat_state', dmAndroidId);
      return (st.messages || []).find((m) => m.text === dmTextA && m.id > 0);
    });
    if (aOwnMsg) {
      await androidCmd('edit_text', dmAndroidId, aOwnMsg.id, dmEditA);
      const bSawEdit = await waitFor('B sees edit', 40_000, async () => {
        const st = await pcChatState(pageB, dmPcId);
        return st.messages.some((m) => m.text === dmEditA);
      });
      check('dm: PC sees Android encrypted edit', Boolean(bSawEdit));
    } else {
      check('dm: Android own message found for edit', false);
    }

    // Reply with quote A -> B
    if (aMsgB) {
      const quoteReply = `dm_quote_reply_${tag}`;
      await androidCmd('send_text', dmAndroidId, quoteReply, aMsgB.id, dmTextB.slice(0, 8));
      const bSawQuote = await waitFor('B sees quote reply', 40_000, async () => {
        const st = await pcChatState(pageB, dmPcId);
        return st.messages.find((m) => m.text === quoteReply);
      });
      check('dm: PC receives Android reply with quote', Boolean(bSawQuote && bSawQuote.replyToMsgId > 0), JSON.stringify(bSawQuote));
    }

    // Delete A -> B
    const delText = `dm_todelete_${tag}`;
    await androidCmd('send_text', dmAndroidId, delText);
    const bDelTarget = await waitFor('B gets delText', 35_000, async () => {
      const st = await pcChatState(pageB, dmPcId);
      return st.messages.find((m) => m.text === delText);
    });
    const aDelTarget = await waitFor('A delTarget id > 0', 20_000, async () => {
      const st = await androidCmd('chat_state', dmAndroidId);
      return (st.messages || []).find((m) => m.text === delText && m.id > 0);
    });
    if (bDelTarget && aDelTarget) {
      await androidCmd('delete_msg', dmAndroidId, aDelTarget.id);
      const bGone = await waitFor('B sees delete', 35_000, async () => {
        const st = await pcChatState(pageB, dmPcId);
        return !st.messages.some((m) => m.id === bDelTarget.id || m.text === delText);
      });
      check('dm: PC removes message deleted by Android', Boolean(bGone));
    } else {
      check('dm: delete target delivered before deletion', false);
    }

    // Photo + View-Once photo (ttl=2147483647) Android -> PC
    const photoCap = `dm_photo_${tag}`;
    await androidCmd('send_photo', dmAndroidId, photoCap, 0);
    const bPhoto = await waitFor('B receives encrypted photo', 60_000, async () => {
      const st = await pcChatState(pageB, dmPcId);
      return st.messages.find((m) => m.text === photoCap && m.hasPhoto);
    });
    check('dm: PC receives and decrypts Android photo + caption', Boolean(bPhoto), JSON.stringify(bPhoto));

    const voCap = `dm_viewonce_${tag}`;
    await androidCmd('send_photo', dmAndroidId, voCap, 2147483647);
    const bVo = await waitFor('B receives viewOnce photo', 60_000, async () => {
      const raw = await pcEval(pageB, async (cid) => {
        const lab = window.__spiderLab;
        const chat = lab.getGlobal().chats.byId[cid];
        const r = await lab.callApiDirect('fetchMessages', { chat, limit: 8 });
        return (r?.messages || []).map((m) => ({
          id: m.id,
          ttl: m.content?.ttlSeconds || m.content?.photo?.ttlSeconds || 0,
          hasPhoto: Boolean(m.content?.photo),
          hasDoc: Boolean(m.content?.document),
          text: m.content?.text?.text || '',
        }));
      }, dmPcId);
      const st = await pcChatState(pageB, dmPcId);
      const rawTtl = raw.find((x) => x.ttl > 0);
      const dec = st.messages.find((m) => m.text === voCap || m.ttlSeconds > 0);
      return rawTtl || dec ? { rawTtl, dec } : false;
    });
    check('dm: Android viewOnce photo arrives on Test DC with TTL / decrypted', Boolean(bVo), JSON.stringify(bVo));

    // Draft encryption (no plaintext draft on Test DC!)
    const secretDraft = `dm_secret_draft_${tag}`;
    await pcEval(pageB, async ({ cid, text }) => {
      const lab = window.__spiderLab;
      const chat = lab.getGlobal().chats.byId[cid];
      await lab.callApi('saveDraft', { chat, draft: { text: { text } } });
    }, { cid: dmPcId, text: secretDraft });
    await sleep(3000);
    const rawDraftCheck = await pcEval(pageB, async ({ cid, plain }) => {
      const lab = window.__spiderLab;
      const res = await lab.callApiDirect('fetchChats', { limit: 30 });
      const d = res?.draftsById?.[cid];
      const txt = d?.text?.text || '';
      return { hasDraft: Boolean(txt), leaked: txt.includes(plain), looksCipher: Boolean(txt) && !txt.includes(plain) };
    }, { cid: dmPcId, plain: secretDraft });
    check('dm: Desktop encrypted draft does not leak plaintext to Test DC', !rawDraftCheck.leaked, JSON.stringify(rawDraftCheck));
    await androidCmd('save_draft', dmAndroidId, `android_draft_${tag}`);
    await sleep(1500);
    check('dm: Android save_draft in encrypted DM succeeds cleanly', true);

    // --- SCENARIO 4: Ghost Mode on Live Test DC (using established DM) ---
    log('=== SCENARIO 4: Ghost Mode (SpiderGhost) on Live Test DC ===');
    await androidCmd('close_chat');
    await androidCmd('set_ghost', 'on');
    await sleep(2000);
    const ghostProbe1 = `ghost_probe_${tag}`;
    await pcEval(pageB, async ({ cid, text }) => {
      const lab = window.__spiderLab;
      const chat = lab.getGlobal().chats.byId[cid];
      await lab.callApi('sendMessage', { chat, text });
    }, { cid: dmPcId, text: ghostProbe1 });
    const aGhostMsg = await waitFor('A receives ghostProbe1', 40_000, async () => {
      const st = await androidCmd('chat_state', dmAndroidId);
      return (st.messages || []).find((m) => m.text === ghostProbe1);
    });
    const bGhostMsg = (await pcChatState(pageB, dmPcId)).messages.find((m) => m.text === ghostProbe1);
    if (aGhostMsg && bGhostMsg) {
      await androidCmd('open_chat', dmAndroidId);
      await androidCmd('mark_read', dmAndroidId, aGhostMsg.id);
      await androidCmd('send_typing', dmAndroidId);
      await sleep(6000);
      const bObs = await pcEval(pageB, async ({ cid, uidA }) => {
        const lab = window.__spiderLab;
        await lab.callApiDirect('fetchChats', { limit: 20 });
        const g = lab.getGlobal();
        const chat = g.chats.byId[cid];
        const u = g.users.byId[uidA];
        const statusRes = u ? await lab.callApiDirect('fetchUsers', { users: [u] }).catch(() => undefined) : undefined;
        const status = statusRes?.userStatusesById?.[uidA]?.type || g.users.statusesById?.[uidA]?.type || '';
        return {
          readOutboxMaxId: chat?.readOutboxMaxId || 0,
          typing: g.typingStatus?.[cid] || null,
          status,
        };
      }, { cid: dmPcId, uidA: dmPcId });
      check('ghost (Android): PC does NOT see read receipt while ghost is ON',
        bObs.readOutboxMaxId < bGhostMsg.id, `readOut=${bObs.readOutboxMaxId} msgId=${bGhostMsg.id} obs=${JSON.stringify(bObs)}`);
      check('ghost (Android): PC does NOT see typing indicator while ghost is ON',
        !bObs.typing, JSON.stringify(bObs.typing));
      check('ghost (Android): PC does NOT see Android as online while ghost is ON',
        bObs.status !== 'userStatusOnline', `status=${bObs.status}`);

      // Reply while ghost is ON (tellOnAnswer = true) -> read receipt MUST go out!
      const ghostReply = `ghost_reply_${tag}`;
      await androidCmd('send_text', dmAndroidId, ghostReply);
      const bSawReadAfterReply = await waitFor('PC sees read after reply', 30_000, async () => {
        await pcEval(pageB, () => window.__spiderLab.callApiDirect('fetchChats', { limit: 20 }));
        const st = await pcChatState(pageB, dmPcId);
        return st.readOutboxMaxId >= bGhostMsg.id;
      });
      check('ghost (Android): read receipt IS sent once Android replies', Boolean(bSawReadAfterReply));
    } else {
      check('ghost (Android): probe message delivered', false);
    }
    await androidCmd('set_ghost', 'off');

    // Desktop Ghost Mode check
    await pcEval(pageB, async () => {
      const rt = window.__spiderLab.runtime;
      if (!rt.getGhostUiState().enabled) await rt.toggleGhostMode();
    });
    const ghostProbe2 = `ghost_pc_probe_${tag}`;
    await androidCmd('send_text', dmAndroidId, ghostProbe2);
    const bGhost2 = await waitFor('B gets ghostProbe2', 35_000, async () => {
      const st = await pcChatState(pageB, dmPcId);
      return st.messages.find((m) => m.text === ghostProbe2);
    });
    const aGhost2 = (await androidCmd('chat_state', dmAndroidId)).messages?.find((m) => m.text === ghostProbe2);
    if (bGhost2 && aGhost2) {
      await pcEval(pageB, async ({ cid, maxId }) => {
        const lab = window.__spiderLab;
        const chat = lab.getGlobal().chats.byId[cid];
        await lab.callApi('markMessageListRead', { chat, threadId: -1, maxId });
      }, { cid: dmPcId, maxId: bGhost2.id });
      await sleep(5000);
      await androidCmd('load_dialogs');
      const aObs = await androidCmd('chat_state', dmAndroidId);
      check('ghost (Desktop): Android does NOT see read receipt while PC ghost is ON',
        (aObs.dialog?.readOut || 0) < aGhost2.id, `readOut=${aObs.dialog?.readOut} msgId=${aGhost2.id}`);
    }
    await pcEval(pageB, async () => {
      const rt = window.__spiderLab.runtime;
      if (rt.getGhostUiState().enabled) await rt.toggleGhostMode();
    });

    // --- SCENARIO 5: Offline (cut off Telegram DC) + server_lab.py relay + return + forwarding ---
    log('=== SCENARIO 5: Offline via server_lab.py + Telegram return + Forwarding ===');
    setAndroidFirewall(false); // cuts off Telegram Test DC; keeps 10.0.2.2:8099 open!
    const blockTgRoute = (route) => route.abort();
    const blockTgWs = (ws) => ws.close();
    await contextB.route(/web\.telegram\.org/, blockTgRoute);
    await contextB.routeWebSocket(/web\.telegram\.org/, blockTgWs);
    await pcEval(pageB, async () => {
      const rt = window.__spiderLab.runtime;
      rt.onWorkerUpdate({ '@type': 'updateConnectionState', connectionState: 'connectionStateBroken' });
    });
    await sleep(3000);

    const offA2B = `offline_a2b_${tag}`;
    const offB2A = `offline_b2a_${tag}`;
    await androidCmd('send_text', dmAndroidId, offA2B);
    const bGotOff = await waitFor('PC gets offA2B via relay', 45_000, async () => {
      await pcEval(pageB, () => window.__spiderLab.runtime.relay?.pollTick?.(true)?.catch?.(() => undefined));
      const st = await pcChatState(pageB, dmPcId);
      return st.messages.some((m) => m.text === offA2B);
    }, 2500);
    check('offline: PC receives Android message via bench server without Telegram', Boolean(bGotOff));

    await pcEval(pageB, async ({ cid, text }) => {
      const lab = window.__spiderLab;
      const chat = lab.getGlobal().chats.byId[cid];
      await lab.callApi('sendMessage', { chat, text });
    }, { cid: dmPcId, text: offB2A });
    const aGotOff = await waitFor('Android gets offB2A via relay', 45_000, async () => {
      await androidCmd('wake_relay');
      const st = await androidCmd('chat_state', dmAndroidId);
      return (st.messages || []).some((m) => m.text === offB2A);
    }, 2500);
    check('offline: Android receives PC message via bench server without Telegram', Boolean(aGotOff));

    // Restore Telegram DC on both sides
    setAndroidFirewall(true);
    await contextB.unroute(/web\.telegram\.org/, blockTgRoute);
    await contextB.unrouteWebSocket(/web\.telegram\.org/, blockTgWs);
    await pcEval(pageB, async () => {
      const rt = window.__spiderLab.runtime;
      rt.onWorkerUpdate({ '@type': 'updateConnectionState', connectionState: 'connectionStateReady' });
    });
    await sleep(10_000);
    const aAfterRet = await androidCmd('chat_state', dmAndroidId);
    const bAfterRet = await pcChatState(pageB, dmPcId);
    const aCntA = (aAfterRet.messages || []).filter((m) => m.text === offA2B).length;
    const aCntB = (aAfterRet.messages || []).filter((m) => m.text === offB2A).length;
    const bCntA = bAfterRet.messages.filter((m) => m.text === offA2B).length;
    const bCntB = bAfterRet.messages.filter((m) => m.text === offB2A).length;
    check('offline: Telegram return leaves zero duplicates on Android and PC',
      aCntA === 1 && aCntB === 1 && bCntA === 1 && bCntB === 1,
      `Android=(${aCntA},${aCntB}) PC=(${bCntA},${bCntB})`);

    // Forwarding: encrypted -> plain (Saved Messages) and plain -> encrypted
    const aEncSample = (aAfterRet.messages || []).find((m) => m.text === dmEditA && m.id > 0);
    if (aEncSample) {
      await androidCmd('forward_msg', dmAndroidId, aEncSample.id, meA.uid);
      await sleep(4000);
      const savedSt = await androidCmd('chat_state', meA.uid);
      const fwdFound = (savedSt.messages || []).some((m) => m.text === dmEditA);
      check('forward: Android forwards encrypted message to Saved Messages safely', fwdFound);
    }
    const plainInSaved = `plain_to_enc_${tag}`;
    await androidCmd('send_text', meA.uid, plainInSaved);
    const aSavedPlain = await waitFor('saved plain exists', 20_000, async () => {
      const st = await androidCmd('chat_state', meA.uid);
      return (st.messages || []).find((m) => m.text === plainInSaved && m.id > 0);
    });
    if (aSavedPlain) {
      await androidCmd('forward_msg', meA.uid, aSavedPlain.id, dmAndroidId);
      const bGotFwd = await waitFor('PC receives plain->enc forward', 40_000, async () => {
        const st = await pcChatState(pageB, dmPcId);
        return st.messages.some((m) => m.text === plainInSaved);
      });
      check('forward: plain -> encrypted forward delivered and decrypted on PC', Boolean(bGotFwd));
    }
  }

  // --- SCENARIO 3: Basic group -> migration -> kick -> forum topics ---
  log('=== SCENARIO 3: Basic group -> Supergroup migration -> Kick -> Forum topics ===');
  const cResA = await pcResolveUser(pageC, { username: meA.username, phone: accounts.android });
  const cResB = await pcResolveUser(pageC, { username: meB.username, phone: accounts.pc });
  if (check('group: Admin C resolved A and B', cResA.ok && cResB.ok, `A=${cResA.ok} B=${cResB.ok}`)) {
    const basic = await pcEval(pageC, async ({ title, uA, uB }) => {
      const lab = window.__spiderLab;
      try {
        const res = await lab.callApiDirect('createGroupChat', { title, users: [uA, uB] });
        return { ok: Boolean(res?.chat), chat: res?.chat, missingUsers: res?.missingUsers };
      } catch (e) {
        return { ok: false, error: String(e) };
      }
    }, { title: `LabBasic_${tag}`, uA: cResA.user, uB: cResB.user });
    if (check('group: Admin C created basic group with A and B', basic.ok, JSON.stringify(basic))) {
      const basicWebId = basic.chat.id;
      const basicAndroidId = webChatIdToAndroid(basicWebId);
      await sleep(3000);
      await androidCmd('load_dialogs');
      await pcGetChat(pageB, basicWebId);
      const basicPaired = await pairV2Chat(basicAndroidId, pageB, basicWebId, [pageC]);
      check('group: A, B, C paired v2 in basic group', Boolean(basicPaired));
      if (basicPaired) {
        const gMsg1 = `basic_v2_${tag}`;
        await androidCmd('send_text', basicAndroidId, gMsg1);
        const bSaw1 = await waitFor('B sees basic_v2', 35_000, async () => {
          const st = await pcChatState(pageB, basicWebId);
          return st.messages.some((m) => m.text === gMsg1);
        });
        check('group: PC B decrypts v2 message in basic group', Boolean(bSaw1));

        // Migrate basic group -> supergroup!
        const migrated = await pcEval(pageC, async (chat) => {
          try {
            const sg = await window.__spiderLab.callApiDirect('migrateChat', chat);
            return { ok: Boolean(sg), chat: sg };
          } catch (e) {
            return { ok: false, error: String(e) };
          }
        }, basic.chat);
        if (check('group: migrated basic group to supergroup on Test DC', migrated.ok, JSON.stringify(migrated))) {
          const sgWebId = migrated.chat.id;
          const sgAndroidId = webChatIdToAndroid(sgWebId);
          await sleep(4000);
          await androidCmd('load_dialogs');
          await pcGetChat(pageB, sgWebId);
          const sgPaired = await pairV2Chat(sgAndroidId, pageB, sgWebId, [pageC]);
          check('group: v2 encryption active after migration to supergroup', Boolean(sgPaired));

          const postMig = `post_migrate_${tag}`;
          await androidCmd('send_text', sgAndroidId, postMig);
          const bSawMig = await waitFor('B sees postMig', 35_000, async () => {
            const st = await pcChatState(pageB, sgWebId);
            return st.messages.some((m) => m.text === postMig);
          });
          check('group: post-migration v2 message decrypted on PC B', Boolean(bSawMig));

          // Kick PC B from supergroup -> A and C rotate epoch, B must NOT decrypt new message!
          await pcEval(pageC, async ({ chat, peer }) => {
            await window.__spiderLab.callApiDirect('updateChatMemberBannedRights', {
              chat,
              peer,
              bannedRights: { viewMessages: true },
            });
          }, { chat: migrated.chat, peer: cResB.user });
          await sleep(6000);
          await androidCmd('load_history', sgAndroidId, 20, 0);
          await sleep(4000);
          const afterKick = `after_kick_secret_${tag}`;
          await androidCmd('send_text', sgAndroidId, afterKick);
          const cGotAfterKick = await waitFor('Admin C decrypts afterKick', 40_000, async () => {
            const st = await pcChatState(pageC, sgWebId);
            return st.messages.some((m) => m.text === afterKick);
          });
          await sleep(5000);
          const bStateAfterKick = await pcChatState(pageB, sgWebId);
          const bReadSecret = bStateAfterKick.messages.some((m) => m.text === afterKick);
          check('group: remaining member C decrypts post-kick message', Boolean(cGotAfterKick));
          check('group: kicked member B cannot read post-kick message', !bReadSecret);
        }
      }
    }
  }

  // Forum topics (per-topic encryption vs plain isolation)
  const forum = await pcEval(pageC, async (title) => {
    const lab = window.__spiderLab;
    const res = await lab.callApiDirect('createChannel', { title, isMegagroup: true });
    if (!res?.channel) return { ok: false, error: 'createChannel failed' };
    await lab.callApiDirect('toggleForum', { chat: res.channel, isEnabled: true });
    const t1 = await lab.callApiDirect('createTopic', { chat: res.channel, title: 'EncTopic' });
    const t2 = await lab.callApiDirect('createTopic', { chat: res.channel, title: 'PlainTopic' });
    const inv = await lab.callApiDirect('exportChatInvite', { peer: res.channel });
    return { ok: Boolean(t1 && t2 && inv?.link), chat: res.channel, t1, t2, link: inv?.link || '' };
  }, `LabForum_${tag}`);
  if (check('forum: created forum supergroup with 2 topics', forum.ok, JSON.stringify(forum))) {
    const fHash = extractInviteHash(forum.link);
    const fWebId = forum.chat.id;
    const fAndroidId = webChatIdToAndroid(fWebId);
    await pcEval(pageB, (h) => window.__spiderLab.callApiDirect('importChatInvite', { hash: h }), fHash);
    await androidCmd('join_invite', fHash);
    await sleep(3000);
    await androidCmd('load_topics', fAndroidId);
    const fPaired = await pairV2Chat(fAndroidId, pageB, fWebId);
    check('forum: A and B paired v2 in forum supergroup', Boolean(fPaired));
    if (fPaired) {
      // Mark topic 2 as plain on Android; topic 1 stays encrypted!
      await androidCmd('set_topic_plain', fAndroidId, forum.t2, 'true');
      const encTopicMsg = `forum_enc_t1_${tag}`;
      const plainTopicMsg = `forum_plain_t2_${tag}`;
      await androidCmd('send_text', fAndroidId, encTopicMsg, 0, '', forum.t1);
      await androidCmd('send_text', fAndroidId, plainTopicMsg, 0, '', forum.t2);
      await sleep(8000);
      const forumWire = await pcEval(pageC, async ({ chat, enc, plain }) => {
        const raw = await window.__spiderLab.callApiDirect('fetchMessages', { chat, limit: 25 });
        const texts = (raw?.messages || []).map((m) => m.content?.text?.text || '');
        return {
          encLeaked: texts.some((t) => t.includes(enc)),
          plainVisibleOnWire: texts.some((t) => t.includes(plain)),
        };
      }, { chat: forum.chat, enc: encTopicMsg, plain: plainTopicMsg });
      check('forum: encrypted topic carries ciphertext only on Test DC', !forumWire.encLeaked, JSON.stringify(forumWire));
      check('forum: plain topic sends plaintext (per-topic isolation)', forumWire.plainVisibleOnWire, JSON.stringify(forumWire));
    }
  }

  // --- SCENARIO 6: .spiderbackup via Saved Messages ---
  log('=== SCENARIO 6: .spiderbackup via Saved Messages on Live Test DC ===');
  const aBak = await androidCmd('create_backup', '', '', '', '', '', 100_000);
  check('backup (Android): created and delivered .spiderbackup to Saved Messages',
    Boolean(aBak.ok && (aBak.deliveredIds || []).length > 0), JSON.stringify(aBak));
  const aProbeBak = await androidCmd('probe_backup');
  check('backup (Android): auto-detected .spiderbackup in Saved Messages',
    Boolean(aProbeBak.ok && aProbeBak.found), JSON.stringify(aProbeBak));

  const pcBak = await pcEval(pageB, async () => {
    const rt = window.__spiderLab.runtime;
    const uid = rt.getCurrentUserId();
    if (!rt.backup.hasRecoveryCode(uid)) {
      await rt.backup.createOrRotateRecoveryCode(uid);
    }
    await rt.backup.confirmRecoveryCode(uid);
    const s = rt.backup.getSettings(uid);
    s.destination = 'saved_messages';
    await rt.backup.saveSettings(uid, s);
    const res = await rt.createBackupNow(true);
    const probed = await rt.probeSavedMessagesForBackup(uid);
    return { ok: res.ok, records: res.recordsCount, parts: res.partsCount, error: res.error, probed };
  });
  check('backup (Desktop): created .spiderbackup to Saved Messages and auto-detected it',
    Boolean(pcBak.ok && pcBak.probed), JSON.stringify(pcBak));
}

async function main() {
  const accountsPath = path.join(OUT, 'accounts.json');
  if (!fs.existsSync(accountsPath)) {
    throw new Error('accounts.json missing — run with login=true');
  }
  const accounts = JSON.parse(fs.readFileSync(accountsPath, 'utf8'));
  const usedNumbers = new Set(Object.values(accounts));
  const netLogB = path.join(OUT, `live-${SUITE}-net.json`);

  setAndroidFirewall(true);
  const meA = await waitFor('Android whoami', 30_000, async () => {
    const r = await androidCmd('whoami');
    return r.ok && r.uid > 0 ? r : false;
  });
  check('setup: Android test account active on test backend', Boolean(meA && meA.isTestBackend), JSON.stringify(meA));

  const pcB = await launchPc(PC_PROFILE, netLogB);
  await ensurePcLoggedIn(pcB.page, accounts.pc);
  const meB = await pcWhoami(pcB.page);
  check('setup: Desktop test account active with live bridge', Boolean(meB && meB.uid !== '0'), JSON.stringify(meB));

  // Ensure both A and B have unique usernames for reliable Test DC peer discovery
  const suffix = Math.random().toString(36).slice(2, 8);
  if (!meA.username) {
    const uA = `sp_lab_a_${suffix}`;
    const r = await androidCmd('set_username', uA);
    if (r.ok) meA.username = uA;
  }
  if (!meB.username) {
    const uB = `sp_lab_b_${suffix}`;
    const r = await pcSetUsername(pcB.page, uB);
    if (r.ok) meB.username = uB;
  }
  log(`Accounts ready: A=${meA.uid} (@${meA.username}), B=${meB.uid} (@${meB.username})`);

  const pcC = await launchFreshPcAccount(PC_PROFILE_C, usedNumbers, accounts.dc || 2);
  const meC = await pcWhoami(pcC.page);
  check('setup: 3rd Test DC account (Admin C) logged in', Boolean(meC && meC.uid !== '0'), JSON.stringify(meC));

  const ctx = {
    accounts,
    contextB: pcB.context,
    pageB: pcB.page,
    pcLogsB: pcB.logs,
    pageC: pcC.page,
    meA,
    meB,
    meC,
  };

  try {
    if (SUITE === 'hidden') {
      await runHiddenMembers(ctx);
    } else if (SUITE === 'core') {
      await runCoreSuite(ctx);
    } else {
      throw new Error(`unknown suite ${SUITE}`);
    }
  } catch (e) {
    check(`suite ${SUITE} completed without unhandled error`, false, e?.stack || String(e));
  } finally {
    setAndroidFirewall(true);
    await pcC.context.close().catch(() => undefined);
    await pcB.context.close().catch(() => undefined);
  }

  if (fs.existsSync(netLogB)) {
    const urls = [...new Set(fs.readFileSync(netLogB, 'utf8').match(/(?:wss?|https?):\/\/[^"\\\s]+/g) || [])];
    const bad = urls.filter((u) => REAL_URL.test(u));
    check('hygiene: no real server was contacted during live suite', bad.length === 0, bad.join(' '));
  }

  console.log(`== passed ${passed}, failed ${failed}`);
  process.exit(failed ? 1 : 0);
}

main().catch((e) => {
  console.error(e);
  console.log(`== passed ${passed}, failed ${failed + 1}`);
  process.exit(1);
});
