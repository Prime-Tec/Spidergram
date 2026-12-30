package org.telegram.messenger.spidergram;

import android.text.TextUtils;

import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_update;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Test branch only: sending on into an encrypted chat, the question about what cannot be encrypted, where a
 * forwarded message leads, the history for a new device, a chat with encryption switched off.
 */
final class SpiderE2EShare {

    private static final long ME = SpiderE2E.ME;
    private static final long FRIEND = 777_021L;
    private static final long CLUB_ID = 1999000031L;
    private static final long CLUB = -CLUB_ID;
    private static final long OPEN = 777_022L;
    private static final long NEWS_ID = 1999000041L;

    private static volatile boolean active;
    /** What this Telegram has got, in its order and as anybody would see it: «sealed ...» after it was opened here. */
    private static final CopyOnWriteArrayList<String> got = new CopyOnWriteArrayList<>();
    private static final AtomicInteger numbers = new AtomicInteger(41_000);
    /** Whom the public name belongs to now. */
    private static volatile long nameOf;

    private SpiderE2EShare() {
    }

    // ---- Telegram ---------------------------------------------------------------------------------------------

    /** SpiderE2E.serve: a request as it leaves the phone. */
    static byte[] serve(TLObject request) {
        if (!active) {
            return null;
        }
        try {
            TLObject a = answer(request);
            return a == null ? null : SpiderE2E.bytes(a);
        } catch (Throwable e) {
            SpiderE2E.check("this Telegram understands the request", false, request.getClass().getSimpleName() + " " + e);
            return null;
        }
    }

    private static boolean here(long dialogId) {
        return dialogId == FRIEND || dialogId == CLUB || dialogId == OPEN;
    }

    private static TLObject answer(TLObject request) throws Exception {
        if (request instanceof TLRPC.TL_contacts_resolveUsername) {
            got.add("name " + ((TLRPC.TL_contacts_resolveUsername) request).username);
            TLRPC.TL_contacts_resolvedPeer r = new TLRPC.TL_contacts_resolvedPeer();
            TLRPC.TL_channel c = SpiderE2E.group();
            c.id = nameOf;
            c.title = "Новости";
            c.username = ((TLRPC.TL_contacts_resolveUsername) request).username;
            c.flags |= 64;
            r.peer = new TLRPC.TL_peerChannel();
            r.peer.channel_id = c.id;
            r.chats.add(c);
            return r;
        }
        TLRPC.TL_updates u = new TLRPC.TL_updates();
        u.date = SpiderE2E.now();
        if (request instanceof TLRPC.TL_messages_sendMessage) {
            TLRPC.TL_messages_sendMessage r = (TLRPC.TL_messages_sendMessage) request;
            long to = SpiderE2E.peerIdOf(r.peer);
            if (!here(to)) {
                return null;
            }
            got.add(text(to, r.message));
            add(u, to, r.random_id, r.message, null);
            return u;
        } else if (request instanceof TLRPC.TL_messages_sendMedia) {
            TLRPC.TL_messages_sendMedia r = (TLRPC.TL_messages_sendMedia) request;
            long to = SpiderE2E.peerIdOf(r.peer);
            if (!here(to)) {
                return null;
            }
            TLRPC.MessageMedia media = null;
            if (r.media instanceof TLRPC.TL_inputMediaUploadedDocument) {
                TLRPC.TL_messageMediaDocument m = new TLRPC.TL_messageMediaDocument();
                m.flags |= 1;
                m.document = SpiderE2E.uploaded(r.media);
                media = m;
                got.add(TextUtils.isEmpty(r.message) ? "open file " + org.telegram.messenger.FileLoader.getDocumentFileName(m.document) : file(to, r.message));
            } else {
                media = new TLRPC.TL_messageMediaEmpty();
                got.add("open " + r.media.getClass().getSimpleName());
            }
            add(u, to, r.random_id, r.message, media);
            return u;
        } else if (request instanceof TLRPC.TL_messages_sendMultiMedia) {
            TLRPC.TL_messages_sendMultiMedia r = (TLRPC.TL_messages_sendMultiMedia) request;
            long to = SpiderE2E.peerIdOf(r.peer);
            if (!here(to)) {
                return null;
            }
            for (TLRPC.TL_inputSingleMedia s : r.multi_media) {
                got.add("album " + file(to, s.message));
                TLRPC.TL_messageMediaDocument m = new TLRPC.TL_messageMediaDocument();
                m.flags |= 1;
                m.document = SpiderE2E.kept(((TLRPC.TL_inputMediaDocument) s.media).id.id);
                add(u, to, s.random_id, s.message, m);
            }
            return u;
        } else if (request instanceof TLRPC.TL_messages_sendInlineBotResult) {
            TLRPC.TL_messages_sendInlineBotResult r = (TLRPC.TL_messages_sendInlineBotResult) request;
            got.add("open result " + r.id);
            add(u, SpiderE2E.peerIdOf(r.peer), r.random_id, "Ответ бота", null);
            return u;
        } else if (request instanceof TLRPC.TL_messages_forwardMessages) {
            TLRPC.TL_messages_forwardMessages r = (TLRPC.TL_messages_forwardMessages) request;
            long to = SpiderE2E.peerIdOf(r.to_peer);
            got.add("open forward " + r.id);
            for (long random : r.random_id) {
                TLRPC.TL_messageMediaDice dice = new TLRPC.TL_messageMediaDice();
                dice.emoticon = "🎲";
                dice.value = 4;
                add(u, to, random, "", dice);
            }
            return u;
        }
        return null;
    }

    private static void add(TLRPC.TL_updates u, long to, long random, String text, TLRPC.MessageMedia media) {
        TL_update.TL_updateMessageID id = new TL_update.TL_updateMessageID();
        id.id = numbers.incrementAndGet();
        id.random_id = random;
        TLRPC.TL_message m = SpiderE2E.onTheWire(to, ME, id.id, text, SpiderE2E.now());
        m.out = true;
        if (media != null) {
            m.media = media;
            m.flags |= 512;
        }
        u.updates.add(id);
        u.updates.add(SpiderE2ELater.news(to, m));
    }

    /** How a text looks outside, and who has written it if it was sent on. */
    private static String text(long to, String message) throws Exception {
        if (!SpiderCodec.looksEncrypted(message)) {
            return "open " + message;
        }
        if (SpiderCodec.unwrapBytes(message)[0] == SpiderCodec.CONTROL) {
            return "control";
        }
        SpiderKeys.Key k = SpiderKeys.keys(ME, to).get(0);
        Spidergram.Body b = Spidergram.Body.unpack(SpiderCodec.open(SpiderCodec.parse(message), k.aeadKey, SpiderCodec.CONTEXT_MESSAGE, Spidergram.wireChatId(ME, to), ME));
        last = b == null ? null : b.extras;
        lastEntities = b == null ? null : b.entities;
        return b == null ? "not readable" : "sealed " + b.text;
    }

    private static volatile SpiderExtras last;
    private static volatile List<TLRPC.MessageEntity> lastEntities;

    private static String file(long to, String message) {
        if (!SpiderCodec.looksEncrypted(message)) {
            return "open " + message;
        }
        SpiderMedia.Descriptor d = Spidergram.openRelayMedia(ME, to, ME, message, SpiderE2E.now());
        last = d == null ? null : d.extras;
        String name = "";
        for (TLRPC.DocumentAttribute a : d == null ? new ArrayList<TLRPC.DocumentAttribute>() : d.attributes) {
            name = a instanceof TLRPC.TL_documentAttributeFilename ? a.file_name : name;
        }
        return d == null ? "not readable" : "sealed file " + name + " " + d.caption;
    }

    // ---- the stage ------------------------------------------------------------------------------------------------

    private static MessageObject saved(int id, String text, TLRPC.MessageMedia media) {
        TLRPC.TL_message m = SpiderE2E.message(ME, ME, id, text, SpiderE2E.now() - 4000 + id % 100);
        if (media != null) {
            m.media = media;
            m.flags |= 512;
        }
        return new MessageObject(0, m, false, true);
    }

    private static MessageObject savedFile(int id, String name, String caption, byte[] body) throws Exception {
        TLRPC.TL_document doc = new TLRPC.TL_document();
        doc.id = 7_700_000 + id;
        doc.access_hash = 5;
        doc.file_reference = new byte[]{1};
        doc.dc_id = 2;
        doc.date = SpiderE2E.now();
        doc.mime_type = "application/pdf";
        doc.size = body.length;
        doc.attributes.add(SpiderE2E.fileName(name));
        TLRPC.TL_messageMediaDocument media = new TLRPC.TL_messageMediaDocument();
        media.document = doc;
        media.flags |= 1;
        MessageObject o = saved(id, caption, media);
        File at = org.telegram.messenger.FileLoader.getInstance(0).getPathToMessage(o.messageOwner);
        at.getParentFile().mkdirs();
        SpiderE2E.write(at, body);
        return o;
    }

    private static MessageObject savedDice(int id) {
        TLRPC.TL_messageMediaDice dice = new TLRPC.TL_messageMediaDice();
        dice.emoticon = "🎲";
        dice.value = 3;
        return saved(id, "", dice);
    }

    private static void forward(long to, MessageObject... messages) {
        SpiderE2E.ui(() -> SendMessagesHelper.getInstance(0).sendMessage(new ArrayList<>(Arrays.asList(messages)), to, false, false, true, 0, 0));
    }

    private static boolean asked() {
        return SpiderE2E.windowTexts().contains(SpiderStrings.OPENLY_TITLE);
    }

    private static List<String> sent() {
        return new ArrayList<>(got);
    }

    static void run() throws Exception {
        SpiderE2E.log("== sending on, the question, the history for a new device");
        final MessagesController controller = MessagesController.getInstance(0);
        ArrayList<TLRPC.User> users = new ArrayList<>(Arrays.asList(SpiderE2E.user(FRIEND, "Подруга", "Тестова", "friend_share"),
                SpiderE2E.user(OPEN, "Открытый", "Чат", "open_share"), SpiderE2E.user(777_023L, "Публичный", "Автор", "public_author")));
        TLRPC.TL_channel club = SpiderE2E.group();
        club.id = CLUB_ID;
        club.title = "Клуб";
        ArrayList<TLRPC.Chat> chats = new ArrayList<>(Collections.singletonList(club));
        MessagesStorage.getInstance(0).putUsersAndChats(users, chats, true, true);
        SpiderE2E.ui(() -> {
            controller.putUsers(users, false);
            controller.putChats(chats, false);
        });
        for (long d : new long[]{FRIEND, OPEN}) {
            SpiderRelay.apply(0, new ArrayList<>(Collections.singletonList(SpiderE2ELater.news(d, SpiderE2E.fromTelegram(d, d, numbers.incrementAndGet(), "Начало", SpiderE2E.now() - 900)))));
            SpiderE2E.await("a chat more", 15000, () -> controller.dialogs_dict.get(d) != null, null);
        }
        SpiderE2E.deliverChannelMessage(CLUB, SpiderE2E.fromTelegram(CLUB, FRIEND, numbers.incrementAndGet(), "Начало", SpiderE2E.now() - 900));
        SpiderE2E.await("and a group", 15000, () -> controller.dialogs_dict.get(CLUB) != null, null);
        SpiderE2E.Peer friend = new SpiderE2E.Peer(FRIEND);
        SpiderAuto.e2eJoin(FRIEND, ME, friend.id.bundle);
        SpiderAuto.e2eJoin(CLUB, ME, friend.id.bundle);
        Thread.sleep(1000);
        active = true;
        SpiderE2E.shareServer(true);
        try {
            forwards();
            question();
            sources(friend);
            history(friend);
            switchedOff();
            openLock(friend);
            backup();
        } finally {
            active = false;
            SpiderE2E.shareServer(false);
        }
    }

    /** From Saved Messages into an encrypted chat: every kind leaves the phone encrypted, in order. */
    private static void forwards() throws Exception {
        got.clear();
        MessageObject text = saved(3101, "Жирный зелёный кузнечик", null);
        TLRPC.TL_messageEntityBold bold = new TLRPC.TL_messageEntityBold();
        bold.offset = 0;
        bold.length = 6;
        text.messageOwner.entities.add(bold);
        TLRPC.TL_messageFwdHeader from = new TLRPC.TL_messageFwdHeader();
        from.from_id = new TLRPC.TL_peerUser();
        from.from_id.user_id = 777_023L;
        from.flags |= 1;
        from.date = SpiderE2E.now() - 7000;
        text.messageOwner.fwd_from = from;
        text.messageOwner.flags |= TLRPC.MESSAGE_FLAG_FWD;
        SpiderE2E.profileOf(777_023L, null);
        forward(FRIEND, text);
        SpiderE2E.await("an ordinary message goes on encrypted", 20000, () -> got.contains("sealed Жирный зелёный кузнечик"), SpiderE2EShare::sent);
        SpiderExtras x = last;
        SpiderE2E.check("with its formatting", lastEntities != null && lastEntities.size() == 1 && lastEntities.get(0) instanceof TLRPC.TL_messageEntityBold, lastEntities);
        SpiderE2E.check("and its author with the public name", x != null && x.forward != null && x.forward.fromId == 777_023L && "public_author".equals(x.forward.username),
                x == null || x.forward == null ? null : x.forward.fromId + " " + x.forward.username);

        got.clear();
        byte[] body = SpiderE2E.noise(90_000, 3);
        MessageObject one = savedFile(3111, "отчёт-1.pdf", "Первый", body), two = savedFile(3112, "отчёт-2.pdf", "Второй", body), three = savedFile(3113, "отчёт-3.pdf", "Сам по себе", body);
        for (MessageObject o : new MessageObject[]{one, two}) {
            o.messageOwner.grouped_id = 990_011L;
            o.messageOwner.flags |= 131072;
        }
        forward(FRIEND, one, two, three, saved(3114, "И слова после файлов", null));
        SpiderE2E.await("files and an album go on encrypted", 60000, () -> got.size() >= 4, SpiderE2EShare::sent);
        List<String> l = sent();
        SpiderE2E.check("with names and captions inside, everything once",
                l.size() == 4 && l.contains("album sealed file отчёт-1.pdf Первый") && l.contains("album sealed file отчёт-2.pdf Второй")
                        && l.contains("sealed file отчёт-3.pdf Сам по себе") && l.contains("sealed И слова после файлов"), l);
        SpiderE2E.check("nothing of it is asked about", !asked(), SpiderE2E.windowTexts());
    }

    /** What has no encrypted form: asked every time, good for exactly that. */
    private static void question() throws Exception {
        got.clear();
        final CopyOnWriteArrayList<String> answers = new CopyOnWriteArrayList<>();
        Runnable result = () -> {
            TLRPC.TL_messages_sendInlineBotResult r = new TLRPC.TL_messages_sendInlineBotResult();
            r.peer = MessagesController.getInstance(0).getInputPeer(FRIEND);
            r.random_id = 5_000_000_000L + answers.size() + got.size() * 100L;
            r.query_id = 11;
            r.id = "котик";
            ConnectionsManager.getInstance(0).sendRequest(r, (response, error) -> answers.add(error == null ? "ok" : error.text));
        };
        SpiderE2E.ui(result);
        SpiderE2E.await("a bot's answer is asked about", 15000, SpiderE2EShare::asked, SpiderE2E::windowTexts);
        SpiderE2E.shot("s1-openly");
        SpiderE2E.press(SpiderStrings.CANCEL);
        SpiderE2E.await("a no ends it", 10000, () -> answers.size() == 1, null);
        SpiderE2E.check("nothing has left the phone", got.isEmpty() && answers.get(0).startsWith("SPIDERGRAM_BLOCKED"), sent() + " " + answers);
        Thread.sleep(700);
        SpiderE2E.ui(result);
        SpiderE2E.await("the question comes again", 15000, SpiderE2EShare::asked, SpiderE2E::windowTexts);
        SpiderE2E.press(SpiderStrings.OPENLY_SEND);
        SpiderE2E.await("a yes sends it", 15000, () -> got.contains("open result котик") && answers.contains("ok"), () -> sent() + " " + answers);
        Thread.sleep(700);
        SpiderE2E.ui(result);
        SpiderE2E.await("the next one is asked about as well", 15000, SpiderE2EShare::asked, SpiderE2E::windowTexts);
        SpiderE2E.press(SpiderStrings.CANCEL);
        Thread.sleep(700);
        got.clear();
        SpiderE2E.ui(() -> SendMessagesHelper.getInstance(0).sendMessage(SendMessagesHelper.SendMessageParams.of("После вопроса", FRIEND)));
        SpiderE2E.await("texts are encrypted as before", 15000, () -> !got.isEmpty(), null);
        SpiderE2E.check("this one too", sent().equals(Collections.singletonList("sealed После вопроса")), sent());

        // Several messages, some of them without an encrypted form: one question, then all in their order.
        got.clear();
        MessageObject a = saved(3121, "Перед кубиком", null), dice = savedDice(3122), b = saved(3123, "После кубика", null);
        forward(FRIEND, a, dice, b);
        SpiderE2E.await("a forward with a dice is asked about", 15000, SpiderE2EShare::asked, SpiderE2E::windowTexts);
        SpiderE2E.check("with the numbers", SpiderE2E.windowTexts().contains(SpiderStrings.openlyForward(1, 3)), SpiderE2E.windowTexts());
        SpiderE2E.shot("s2-openly-forward");
        SpiderE2E.press(SpiderStrings.CANCEL);
        Thread.sleep(2500);
        SpiderE2E.check("on a no nothing goes at all", got.isEmpty(), sent());
        forward(FRIEND, a, dice, b);
        SpiderE2E.await("asked again", 15000, SpiderE2EShare::asked, SpiderE2E::windowTexts);
        SpiderE2E.press(SpiderStrings.OPENLY_SEND);
        SpiderE2E.await("on a yes all three go", 30000, () -> got.size() >= 3, SpiderE2EShare::sent);
        SpiderE2E.check("in their order, only the dice readable", sent().equals(Arrays.asList("sealed Перед кубиком", "open forward [3122]", "sealed После кубика")), sent());

        // The chat is not ready to encrypt: the key comes first, nothing is offered.
        got.clear();
        answers.clear();
        SpiderE2E.ui(() -> SpiderAuto.enable(0, OPEN));
        SpiderKeys.removeAll(ME, OPEN);
        SpiderE2E.check("a chat without its key", SpiderAuto.waitsForKey(ME, OPEN), null);
        forward(OPEN, dice);
        Thread.sleep(2500);
        SpiderE2E.check("there is no question there and nothing goes", !asked() && got.stream().allMatch("control"::equals), sent() + " " + SpiderE2E.windowTexts());
        SpiderAuto.disable(ME, OPEN);
        SpiderKeys.removeAll(ME, OPEN);
        SpiderMarks.forget(ME, OPEN);
    }

    /** A post of a channel comes, sent on by the friend; its header is tapped. What happens then. */
    private static List<String> tap(SpiderE2E.Peer friend, long channel, String name, String text) {
        SpiderExtras.Forward f = new SpiderExtras.Forward();
        f.fromId = -channel;
        f.fromName = "Новости";
        f.date = SpiderE2E.now() - 500;
        f.channelPost = 77;
        f.username = name;
        SpiderExtras x = new SpiderExtras();
        x.forward = f;
        TLRPC.Message m = SpiderE2E.fromTelegram(FRIEND, FRIEND, numbers.incrementAndGet(), friend.seal(FRIEND, text, null, x), SpiderE2E.now());
        SpiderE2E.check("a post of an unknown channel is shown", text.equals(m.message) && m.fwd_from != null, m.message + " " + m.fwd_from);
        SpiderRelay.apply(0, new ArrayList<>(Collections.singletonList(SpiderE2ELater.news(FRIEND, m))));
        SpiderE2E.await("and kept", 15000, () -> SpiderE2E.find(FRIEND, text) != null, null);
        SpiderE2E.check("its name is not looked up by itself", !got.contains("name " + name), sent());
        final MessageObject o = new MessageObject(0, m, false, true);
        final CopyOnWriteArrayList<String> way = new CopyOnWriteArrayList<>();
        SpiderE2E.ui(() -> way.add("known " + SpiderForward.openSource(o, (id, post) -> way.add(id + " " + post), () -> way.add("hint"))));
        SpiderE2E.await("a tap looks the name up", 15000, () -> way.size() == 2, () -> way);
        return way;
    }

    /** «Forwarded from» a channel that this phone has never met. */
    private static void sources(SpiderE2E.Peer friend) throws Exception {
        got.clear();
        nameOf = NEWS_ID + 1; // the name has gone to another channel
        List<String> way = tap(friend, NEWS_ID, "news_share", "Из далёкого канала");
        SpiderE2E.check("a name of somebody else leads nowhere", way.contains("hint") && got.contains("name news_share"), way + " " + sent());
        nameOf = NEWS_ID + 5;
        way = tap(friend, NEWS_ID + 5, "news_right", "Из другого канала");
        SpiderE2E.check("the right one leads to the post", way.contains(-(NEWS_ID + 5) + " 77"), way);
        SpiderExtras old = new SpiderExtras();
        old.forward = new SpiderExtras.Forward();
        old.forward.fromId = -NEWS_ID;
        old.forward.fromName = "Без имени";
        Spidergram.Body b = Spidergram.Body.unpack(Spidergram.Body.pack("Старый вид", new ArrayList<>(), null, old));
        SpiderE2E.check("a header without a public name is read as before", b != null && b.extras.forward.fromId == -NEWS_ID && b.extras.forward.username.isEmpty(), b);

        TLRPC.TL_user nameless = SpiderE2E.user(777_025L, "79991234567", null, null);
        nameless.phone = "79991234567";
        SpiderE2E.check("nobody is named by a phone number", !SpiderForward.nameOf(nameless).matches(".*\\d.*"), SpiderForward.nameOf(nameless));

        // An answer to a message of another chat says of its author what they allow.
        TLRPC.User shy = SpiderE2E.user(777_024L, "Скрытный", "Автор", "shy_author");
        SpiderE2E.ui(() -> MessagesController.getInstance(0).putUser(shy, false));
        SpiderE2E.profileOf(777_024L, "Скрытный");
        SpiderE2E.ui(() -> MessagesController.getInstance(0).processUserInfo(shy, SpiderE2E.profile(777_024L, "Скрытный"), false, false, 0, null, null, 0, true));
        Thread.sleep(500);
        TLRPC.TL_message theirs = SpiderE2E.message(CLUB, 777_024L, 3131, "Слова скрытного", SpiderE2E.now() - 100);
        TLRPC.TL_messageReplyHeader h = new TLRPC.TL_messageReplyHeader();
        h.reply_to_peer_id = new TLRPC.TL_peerChannel();
        h.reply_to_peer_id.channel_id = CLUB_ID;
        h.reply_to_msg_id = 3131;
        SpiderExtras.ReplyFrom r = SpiderForward.replyFrom(0, FRIEND, h, new MessageObject(0, theirs, false, true));
        SpiderE2E.check("an answer in another chat gives only the name of who hides", r != null && r.fromId == 0 && !TextUtils.isEmpty(r.fromName), r == null ? null : r.fromId + " " + r.fromName);
    }

    /** The history of 30 days: a file for one device, then a line everybody sees. */
    private static void history(SpiderE2E.Peer friend) throws Exception {
        long device = SpiderAuto.myDeviceId(ME);
        SpiderE2E.check("names of both apps are recognised",
                SpiderTransfers.isFor("spidergram-admin30d-1-" + ME + "_" + device + ".spiderhistory", ME, device)
                        && SpiderTransfers.isFor("history-" + ME + "_" + device + ".spiderhistory", ME, device)
                        && !SpiderTransfers.isFor("history-" + ME + "_" + (device + 1) + ".spiderhistory", ME, device)
                        && !SpiderTransfers.isFor("history-1" + ME + "_" + device + ".spiderhistory", ME, device), device);
        got.clear();
        File out = new File(ApplicationLoader.applicationContext.getCacheDir(), "проба-" + FRIEND + "_5.spiderhistory");
        SpiderE2E.write(out, SpiderE2E.noise(3000, 9));
        SpiderTransfers.send(0, CLUB, out, "Историю передали");
        SpiderE2E.await("the file goes, then the line", 30000, () -> got.size() >= 2, SpiderE2EShare::sent);
        SpiderE2E.check("in this order", sent().equals(Arrays.asList("open file проба-" + FRIEND + "_5.spiderhistory", "sealed Историю передали")), sent());
        SpiderE2E.check("nothing is asked, the file is gone from the phone", !asked() && !out.exists(), null);

        SpiderArchiveCodec.Record rec = new SpiderArchiveCodec.Record();
        rec.wireId = SpiderCrypto.randomBytes(16);
        rec.dialogId = CLUB;
        rec.msgId = 39_500;
        rec.senderId = FRIEND;
        rec.date = SpiderE2E.now() - 86400;
        rec.body = Spidergram.Body.pack("Письмо до моего прихода", new ArrayList<>(), null, null);
        byte[] packet = SpiderHistoryTransfer.sealForAdminGroup(friend.id, SpiderAuto.self(ME, CLUB).identity.bundle, CLUB, Collections.singletonList(rec), SpiderE2E.now());
        SpiderE2E.check("a packet for this phone", packet != null, null);

        SpiderRoles.setForTest(ME, CLUB, null); // it is not known yet who manages the group
        TLRPC.TL_message m = SpiderE2E.message(CLUB, FRIEND, numbers.incrementAndGet(), "", SpiderE2E.now());
        TLRPC.TL_messageMediaDocument media = new TLRPC.TL_messageMediaDocument();
        media.flags |= 1;
        media.document = SpiderE2E.document(packet, "application/octet-stream", new ArrayList<>(Collections.singletonList(SpiderE2E.fileName("spidergram-history-" + ME + "_" + device + ".spiderhistory"))));
        m.media = media;
        m.flags |= 512;
        SpiderE2E.deliverChannelMessage(CLUB, SpiderE2E.again(m));
        File waits = new File(ApplicationLoader.applicationContext.getFilesDir(), "spider_transfers_" + ME);
        SpiderE2E.await("it waits until the managers are known", 30000, () -> waits.isDirectory() && waits.list().length == 1, () -> waits.list() == null ? "no folder" : Arrays.toString(waits.list()));
        SpiderE2E.check("nothing is taken before", SpiderArchive.getByDialogMsg(ME, CLUB, 39_500) == null, null);
        SpiderRoles.setForTest(ME, CLUB, new HashSet<>(Collections.singletonList(FRIEND)));
        SpiderTransfers.retry(0, ME, CLUB);
        SpiderE2E.await("then the history is here, without a restart", 20000, () -> SpiderArchive.getByDialogMsg(ME, CLUB, 39_500) != null && waits.list().length == 0, () -> Arrays.toString(waits.list()));
        SpiderRoles.setForTest(ME, CLUB, new HashSet<>(Collections.singletonList(ME)));
        SpiderE2E.check("a message for later in an encrypted group has a note, in a private chat it has not",
                SpiderStrings.LATER_IN_GROUP.equals(SpiderLater.note(0, CLUB)) && SpiderLater.note(0, FRIEND) == null, SpiderLater.note(0, CLUB));
        SpiderE2E.check("only managers can give it", SpiderAuto.importAdminHistoryTransfer(0, CLUB, FRIEND, packet) == SpiderTransfers.REFUSED, null);
    }

    /** «Don't encrypt» is remembered, in a chat without a key and in a backup too. */
    private static void switchedOff() throws Exception {
        got.clear();
        SpiderKeys.setSendEnabled(ME, OPEN, false);
        SpiderE2E.check("switched off without a key", SpiderKeys.isSendExplicitlyDisabled(ME, OPEN) && !SpiderKeys.hasKeysForUid(ME, OPEN), null);
        SpiderE2E.ui(() -> SendMessagesHelper.getInstance(0).sendMessage(SendMessagesHelper.SendMessageParams.of("Обычные слова", OPEN)));
        SpiderE2E.await("texts go as they are", 15000, () -> got.contains("open Обычные слова"), SpiderE2EShare::sent);
        SpiderKeys.generate(ME, OPEN);
        SpiderE2E.check("a key that comes later does not switch it on", SpiderKeys.isSendExplicitlyDisabled(ME, OPEN), null);
        SpiderKeys.removeAll(ME, OPEN);
        SpiderKeys.setSendEnabled(ME, OPEN, true);
        SpiderE2E.check("switched on again", !SpiderKeys.isSendExplicitlyDisabled(ME, OPEN), null);

        SpiderKeys.Key k = SpiderKeys.keys(ME, FRIEND).get(0);
        String before = k.stored();
        SpiderKeys.generate(ME, CLUB);
        SpiderE2E.check("a new key leaves the stored ones alone", before != null && before.equals(k.stored()) && before.equals(SpiderKeys.keys(ME, FRIEND).get(0).stored()), null);
    }

    /** The lock is about what is sent from here; what has come encrypted stays so. */
    private static void openLock(SpiderE2E.Peer friend) throws Exception {
        final String text = "Прочти и забудь";
        TLRPC.Message m = SpiderE2E.fromTelegram(FRIEND, FRIEND, numbers.incrementAndGet(), friend.seal(FRIEND, text, null, null), SpiderE2E.now());
        SpiderRelay.apply(0, new ArrayList<>(Collections.singletonList(SpiderE2ELater.news(FRIEND, m))));
        SpiderE2E.await("one more from the friend", 15000, () -> SpiderE2E.find(FRIEND, text) != null, null);
        final MessageObject o = new MessageObject(0, m, false, true);
        SpiderSecurityPrefs.GlobalConfig c = SpiderSecurityPrefs.getGlobal(ME);
        int before = c.notifyMode;
        c.notifyMode = SpiderSecurityPrefs.NOTIFY_NAME_ONLY;
        SpiderSecurityPrefs.setGlobal(ME, c);
        SpiderKeys.setSendEnabled(ME, FRIEND, false);
        try {
            SpiderE2E.check("the lock is open", !Spidergram.isEncrypted(0, FRIEND, 0), null);
            SpiderE2E.check("only the name in its notification", SpiderStrings.NOTIFY_TEXT.equals(SpiderPush.textOf(o)), SpiderPush.textOf(o));
            SpiderE2E.check("it counts as encrypted", SpiderPremium.isSealed(o), null);
            final CopyOnWriteArrayList<String> answers = new CopyOnWriteArrayList<>();
            SpiderE2E.open(FRIEND);
            SpiderE2E.check("it is on the screen", SpiderE2E.shown(text) != null, SpiderE2E.dump(FRIEND));
            SpiderE2E.ui(() -> {
                TLRPC.TL_messages_translateText r = new TLRPC.TL_messages_translateText();
                TLRPC.TL_textWithEntities t = new TLRPC.TL_textWithEntities();
                t.text = text;
                r.text.add(t);
                r.flags |= 2;
                r.to_lang = "en";
                ConnectionsManager.getInstance(0).sendRequest(r, (response, error) -> answers.add(error == null ? "ok" : error.text));
            });
            SpiderE2E.await("it is not given to be translated", 10000, () -> answers.size() == 1 && answers.get(0).startsWith("SPIDERGRAM_BLOCKED"), () -> answers);
            SpiderE2E.back();
        } finally {
            SpiderKeys.setSendEnabled(ME, FRIEND, true);
            c.notifyMode = before;
            SpiderSecurityPrefs.setGlobal(ME, c);
        }
    }

    /** A copy put onto a phone that knows nothing: what was switched off is off, what was compared is compared. */
    private static void backup() throws Exception {
        final long uid = 999_888_771L, off = 70_011L, on = 70_012L;
        final byte[] key = SpiderCrypto.randomBytes(32), other = SpiderCrypto.randomBytes(32);
        File dir = new File(ApplicationLoader.applicationContext.getCacheDir(), "share_backup");
        dir.mkdirs();
        try {
            SpiderKeys.setSendEnabled(uid, off, false);
            SpiderKeys.generate(uid, on);
            String code = SpiderBackup.createOrRotateRecoveryCode(uid);
            SpiderBackup.markRecoveryCodeConfirmed(uid);
            SpiderBackup.BackupResult made = SpiderBackup.createBackupSync(0, uid, false, new SpiderBackupCodec.KdfParams(1024, 1, 1), dir);
            SpiderE2E.check("a copy is made", made.ok, made.error);
            SpiderKeys.setSendEnabled(uid, off, true);
            SpiderAuto.forgetAccount(uid);
            SpiderBackup.forgetAccount(uid);
            SpiderE2E.check("the phone has forgotten", !SpiderKeys.isSendExplicitlyDisabled(uid, off), null);
            SpiderBackup.RestoreResult back = SpiderBackup.restoreFromFileListSync(0, uid, made.writtenFiles, code);
            SpiderE2E.check("the copy is put back", back.ok, back.errorMessage);
            SpiderE2E.check("switched off stays switched off without a key", SpiderKeys.isSendExplicitlyDisabled(uid, off) && !SpiderKeys.hasKeysForUid(uid, off), null);
            SpiderE2E.check("the other chat is on", !SpiderKeys.isSendExplicitlyDisabled(uid, on), null);
            SpiderAuto.restoreVerifiedDevice(uid, on, on, 5L, key);
            SpiderE2E.check("a compared device is compared, by its key", SpiderAuto.isVerified(uid, on, on, 5L, key) && !SpiderAuto.isVerified(uid, on, on, 5L, other), null);
        } finally {
            SpiderKeys.setSendEnabled(uid, off, true);
            SpiderKeys.removeAll(uid, on);
            SpiderArchive.wipeForTest(uid);
            SpiderAuto.forgetAccount(uid);
            SpiderBackup.forgetAccount(uid);
            SpiderSecurityPrefs.forgetAccount(uid);
            File[] all = dir.listFiles();
            for (File f : all == null ? new File[0] : all) {
                f.delete();
            }
            dir.delete();
        }
    }
}
