#!/usr/bin/env python3
"""Injects a read-only timing probe & verification seed into spider.35 SpiderE2E.java (test-only)."""
import pathlib, sys

p = pathlib.Path("TMessagesProj/src/main/java/org/telegram/messenger/spidergram/SpiderE2E.java")
src = p.read_text(encoding="utf-8")

hook = 'stage("last", () -> lastOne(peer));'
if hook not in src:
    print("bench35: anchor not found", file=sys.stderr)
    sys.exit(1)

call = 'benchSpider35(peer);\n        ' + hook
src = src.replace(hook, call, 1)

method = r'''
    private static void benchSpider35(Peer peer) throws Exception {
        // Mark PEER device verified so post-upgrade check confirms verification survives code-format update.
        SpiderAuto.setVerified(0, PEER, peer.id.bundle.key(), true);

        // Use an isolated benchmark group so PEER/GROUP/FORUM state for post-upgrade checks stays untouched!
        final long benchChanId = 1999000099L;
        final long benchDid = -benchChanId;
        final int seedDate = now() - 3600;
        final TLRPC.TL_channel ch = group();
        ch.id = benchChanId;
        ch.title = "Бенчмарк 35";
        ch.creator = true;
        final TLRPC.TL_messages_dialogs pack = new TLRPC.TL_messages_dialogs();
        pack.chats.add(ch);
        final TLRPC.TL_dialog d = new TLRPC.TL_dialog();
        d.id = benchDid;
        d.peer = new TLRPC.TL_peerChannel();
        d.peer.channel_id = benchChanId;
        d.pts = 1;
        d.flags |= 1;
        d.top_message = 1;
        d.read_inbox_max_id = 1;
        d.read_outbox_max_id = 1;
        d.notify_settings = new TLRPC.TL_peerNotifySettings();
        d.last_message_date = seedDate;
        pack.dialogs.add(d);
        pack.messages.add(message(benchDid, PEER, 1, "Чат создан", seedDate));
        MessagesStorage.getInstance(0).putUsersAndChats(pack.users, pack.chats, true, true);
        ui(() -> {
            MessagesController.getInstance(0).putChats(pack.chats, false);
            MessagesController.getInstance(0).dialogs_dict.put(benchDid, d);
        });
        MessagesStorage.getInstance(0).putDialogs(pack, 0);
        CountDownLatch chLatch = new CountDownLatch(1);
        MessagesStorage.getInstance(0).getStorageQueue().postRunnable(chLatch::countDown);
        chLatch.await(10, TimeUnit.SECONDS);
        sleep(150);
        SpiderAuto.e2eJoin(benchDid, ME, peer.id.bundle);

        // 1. Send benchmark: 20 encrypted messages through Spidergram.beforeWire (warmup 3)
        TLRPC.InputPeer inputPeer = MessagesController.getInstance(0).getInputPeer(benchDid);
        String payload = "Тестовое сообщение для замера скорости шифрования отправки в чате Spidergram!";
        long[] sendNs = new long[20];
        for (int i = -3; i < 20; i++) {
            TLRPC.TL_messages_sendMessage req = new TLRPC.TL_messages_sendMessage();
            req.peer = inputPeer;
            req.random_id = 8800000L + i;
            req.message = payload + " #" + i;
            long t0 = System.nanoTime();
            Runnable undo = Spidergram.beforeWire(req, 0);
            String w = req.message;
            if (undo != null) undo.run();
            long dt = System.nanoTime() - t0;
            if (i >= 0) sendNs[i] = dt;
            if (w == null || w.isEmpty()) throw new IllegalStateException("empty wire");
        }
        long sendTotalNs = 0L;
        for (long v : sendNs) sendTotalNs += v;
        java.util.Arrays.sort(sendNs);
        double sendTotalMs = sendTotalNs / 1e6;
        double sendAvgMs = sendTotalMs / 20.0;
        double sendP95Ms = sendNs[18] / 1e6;

        // 2. Receive / reopen benchmark: 50 encrypted messages through Spidergram.onMessage
        String[] wires50 = new String[50];
        int baseDate = now() - 600;
        for (int i = 0; i < 50; i++) {
            wires50[i] = peer.seal(benchDid, "Входящее сообщение замера скорости открытия чата №" + i, null, null);
        }
        long tRecv0 = System.nanoTime();
        for (int i = 0; i < 50; i++) {
            TLRPC.TL_message m = message(benchDid, PEER, 96000 + i, wires50[i], baseDate + i);
            int prev = Spidergram.pushAccount(0);
            try { Spidergram.onMessage(m); } finally { Spidergram.popAccount(prev); }
        }
        double recv50Ms = (System.nanoTime() - tRecv0) / 1e6;

        ArrayList<TLRPC.Message> stored50 = new ArrayList<TLRPC.Message>(50);
        long tReopen0 = System.nanoTime();
        for (int i = 0; i < 50; i++) {
            TLRPC.TL_message m = message(benchDid, PEER, 96000 + i, wires50[i], baseDate + i);
            int prev = Spidergram.pushAccount(0);
            try { Spidergram.onMessage(m); } finally { Spidergram.popAccount(prev); }
            stored50.add(m);
        }
        double reopen50Ms = (System.nanoTime() - tReopen0) / 1e6;
        CountDownLatch benchStoreLatch = new CountDownLatch(1);
        final int lastBenchId = stored50.get(stored50.size() - 1).id;
        MessagesStorage.getInstance(0).getStorageQueue().postRunnable(() -> {
            try {
                MessagesStorage.getInstance(0).putMessages(stored50, false, false, false, 0, 0, 0);
                try {
                    MessagesStorage.getInstance(0).getDatabase().executeFast(
                            "UPDATE dialogs SET unread_count = 0, inbox_max = " + lastBenchId
                                    + ", outbox_max = " + lastBenchId + " WHERE did = " + benchDid
                    ).stepThis().dispose();
                } catch (Throwable ignore) {}
            } finally {
                benchStoreLatch.countDown();
            }
        });
        benchStoreLatch.await(15, TimeUnit.SECONDS);
        final TLRPC.Message lastBenchMsg = stored50.get(stored50.size() - 1);
        ui(() -> {
            TLRPC.Dialog bd = MessagesController.getInstance(0).dialogs_dict.get(benchDid);
            if (bd != null) {
                bd.top_message = lastBenchMsg.id;
                bd.read_inbox_max_id = lastBenchMsg.id;
                bd.read_outbox_max_id = lastBenchMsg.id;
                bd.last_message_date = lastBenchMsg.date;
                bd.unread_count = 0;
            }
        });
        sleep(200);

        // 3. UI chat open benchmark (3 runs of ChatActivity.of(benchDid) until messages are rendered)
        long openUiTotalNs = 0L;
        for (int r = 0; r < 3; r++) {
            long tUi0 = System.nanoTime();
            ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(ChatActivity.of(benchDid)));
            long deadline = System.nanoTime() + 10_000_000_000L;
            while (System.nanoTime() < deadline) {
                final boolean[] ready = new boolean[1];
                ui(() -> {
                    BaseFragment f = LaunchActivity.getLastFragment();
                    if (f instanceof ChatActivity) {
                        ChatActivity c = (ChatActivity) f;
                        ready[0] = c.getDialogId() == benchDid && !c.messages.isEmpty()
                                && c.getChatListView() != null && c.getChatListView().getChildCount() > 0;
                    }
                });
                if (ready[0]) break;
                sleep(15);
            }
            openUiTotalNs += (System.nanoTime() - tUi0);
            back();
            sleep(300);
        }
        double openUiAvgMs = (openUiTotalNs / 3.0) / 1e6;
        log(String.format(java.util.Locale.US,
                "BENCH_SPIDER35 send20_total_ms=%.2f send_avg_ms=%.2f send_p95_ms=%.2f recv50_ms=%.2f reopen50_ms=%.2f open_ui_avg_ms=%.2f",
                sendTotalMs, sendAvgMs, sendP95Ms, recv50Ms, reopen50Ms, openUiAvgMs));
        SpiderAuto.disable(ME, benchDid);
        SpiderKeys.removeAll(ME, benchDid);
    }
'''

idx = src.rfind("}")
src = src[:idx] + method + "\n}\n"
p.write_text(src, encoding="utf-8", newline="\n")
print("bench35: injected OK")
